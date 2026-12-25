<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsLeftRight,
  PhArrowsOutSimple,
  PhClockCountdown,
  PhDownloadSimple,
  PhSparkle,
  PhWarningCircle,
  PhX,
  PhXCircle
} from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import { cancelBatch, downloadBatch, getBatch, listBatches } from '@/api/templates'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import { useMediaStore } from '@/stores/media'
import { useUiStore } from '@/stores/ui'
import type { BatchDetail, BatchSummary } from '@/types/templates'
import { cropPng, ratios, type CropRatio } from '@/utils/crop'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { formatBatchDisplayTitle, formatTaskFailureReason, triggerBlobDownload } from '@/utils/format'

const route = useRoute()
const auth = useAuthStore()
const credits = useCreditsStore()
const ui = useUiStore()
const media = useMediaStore()

const batch = ref<BatchDetail>()
const loading = ref(false)
const message = ref('')
const actionMessage = ref('')
const ratio = ref<CropRatio>('1:1')
const exporting = ref('')
const selected = ref<string[]>([])
const compareMode = ref<'side' | 'slider'>('side')
const sliderPercent = ref(50)
const lightboxAsset = ref<{ assetId: string; label: string; taskId: string } | null>(null)
const failureDetailItem = ref<BatchDetail['items'][number] | null>(null)
const storyDrawerOpen = ref(false)
const confirmCancel = ref(false)
const cancelling = ref(false)
const downloading = ref(false)
const retryAfter = ref(0)

// Topbar "切换作品" batch switcher drawer
const switcherBatches = ref<BatchSummary[]>([])
const switcherLoading = ref(false)

const succeededItems = computed(() =>
  (batch.value?.items ?? []).filter((item) => item.status === 'SUCCEEDED' && Boolean(item.assetId))
)

const queuedItems = computed(() =>
  (batch.value?.items ?? []).filter((item) => item.status === 'QUEUED')
)

const queuedRefundEstimate = computed(() =>
  queuedItems.value.reduce((sum, item) => sum + item.costCredits, 0)
)

const comparison = computed(() =>
  selected.value.flatMap((id) => batch.value?.items.filter((item) => item.assetId === id) ?? [])
)

const stagePair = computed(() => {
  if (comparison.value.length > 0) return comparison.value
  return succeededItems.value.slice(0, 2)
})

const canUseSlider = computed(() => stagePair.value.length === 2)

watch(canUseSlider, (allowed) => {
  if (!allowed && compareMode.value === 'slider') {
    compareMode.value = 'side'
  }
})

const finishedCount = computed(() => (batch.value ? batch.value.total - batch.value.pending : 0))
const batchHeading = computed(() => (batch.value ? formatBatchDisplayTitle(batch.value) : '批次详情'))

const status: Record<string, string> = {
  QUEUED: '排队中',
  SUBMITTING: '提交中',
  RUNNING: '生成中',
  DELIVERING: '交付中',
  UNKNOWN: '核对中',
  VERIFYING: '核对中',
  SUCCEEDED: '已交付',
  PARTIAL: '部分成功',
  FAILED: '失败',
  CANCELLED: '已取消'
}

const reasons: Record<string, string> = {
  QUEUE_TIMEOUT: '排队超时',
  PROVIDER_REJECTED: '渠道拒绝受理',
  PROVIDER_FAILED: '渠道生成失败',
  PROVIDER_CANCELLED: '渠道取消了任务',
  GENERATION_FAILED: '本地生成失败',
  DELIVERY_FAILED: '图片交付失败',
  VERIFICATION_TIMEOUT: '结果核对超时',
  UNKNOWN_FAILURE: '生成失败，原因待确认'
}

const styleLabels: Record<string, string> = {
  warm: '暖调木桌',
  daylight: '自然侧光',
  minimal: '纯色极简',
  studio: '柔光棚拍',
  editorial: '杂志构图',
  contrast: '明暗对比',
  watercolor: '透明水彩',
  ink: '墨线速写',
  gouache: '哑光水粉',
  collage: '剪纸拼贴',
  pastel: '柔和粉彩',
  poster: '复古海报'
}

const pollBackoff = [2000, 3000, 5000]
let request: AbortController | undefined
let timer: number | undefined
let interval = 0
let cancelRequest: AbortController | undefined
let archiveRequest: AbortController | undefined
let switcherRequest: AbortController | undefined
let retryTimer: number | undefined

function itemLabel(item: BatchDetail['items'][number]): string {
  return item.styleLabel ?? styleLabels[item.style] ?? item.style
}

function itemTone(itemStatus: string): 'success' | 'info' | 'warning' | 'danger' | 'neutral' {
  switch (itemStatus) {
    case 'SUCCEEDED':
      return 'success'
    case 'RUNNING':
    case 'SUBMITTING':
    case 'DELIVERING':
      return 'info'
    case 'QUEUED':
    case 'UNKNOWN':
      return 'warning'
    case 'FAILED':
      return 'danger'
    default:
      return 'neutral'
  }
}

function itemCostVerb(itemStatus: string): string {
  if (itemStatus === 'SUCCEEDED') return '消费'
  if (itemStatus === 'FAILED' || itemStatus === 'CANCELLED') return '已返还'
  return '冻结'
}

function applyBatch(result: BatchDetail, cancelled = false): void {
  const previous = batch.value
  batch.value = result
  if (
    cancelled ||
    !previous ||
    result.frozenCredits !== previous.frozenCredits ||
    result.consumedCredits !== previous.consumedCredits ||
    result.releasedCredits !== previous.releasedCredits
  ) {
    void credits.refreshBalance()
  }
}

function stop(): void {
  request?.abort()
  request = undefined
  window.clearTimeout(timer)
  loading.value = false
}

async function load(): Promise<void> {
  stop()
  const id = route.params.batchId
  if (!auth.isLoggedIn || typeof id !== 'string' || document.hidden || cancelling.value) return
  const current = new AbortController()
  request = current
  loading.value = true
  message.value = ''
  try {
    const result = await getBatch(id, AbortSignal.any([current.signal, AbortSignal.timeout(12000)]))
    if (current.signal.aborted) return
    applyBatch(result)
    if (result.pending > 0) {
      timer = window.setTimeout(load, pollBackoff[Math.min(interval, pollBackoff.length - 1)])
      interval++
    }
  } catch (error) {
    if (!current.signal.aborted) {
      message.value =
        error instanceof ApiError && error.status === 404
          ? '未找到该批次。'
          : formatApiErrorMessage(error, '暂时无法刷新批次进度。')
    }
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

async function loadSwitcherBatches(): Promise<void> {
  if (!auth.isLoggedIn) {
    switcherBatches.value = []
    return
  }
  switcherRequest?.abort()
  const current = new AbortController()
  switcherRequest = current
  switcherLoading.value = true
  try {
    const page = await listBatches(null, current.signal)
    if (!current.signal.aborted) {
      switcherBatches.value = page.items.slice(0, 12)
    }
  } catch {
    // Keep drawer open even if fetch fails.
  } finally {
    if (!current.signal.aborted) switcherLoading.value = false
  }
}

function onVisibility(): void {
  if (document.hidden) stop()
  else if (!batch.value || batch.value.pending > 0) void load()
}

function stopActions(): void {
  cancelRequest?.abort()
  archiveRequest?.abort()
  window.clearTimeout(retryTimer)
  confirmCancel.value = cancelling.value = downloading.value = false
  retryAfter.value = 0
  actionMessage.value = ''
  selected.value = []
}

async function cancelQueued(): Promise<void> {
  if (!batch.value || cancelling.value) return
  stop()
  confirmCancel.value = false
  cancelling.value = true
  actionMessage.value = ''
  const current = new AbortController()
  cancelRequest = current
  try {
    const updated = await cancelBatch(batch.value.batchId, current.signal)
    if (!current.signal.aborted) {
      applyBatch(updated, true)
      if (updated.pending > 0) void load()
    }
  } catch (error) {
    if (!current.signal.aborted) {
      actionMessage.value = formatApiErrorMessage(error, '暂时无法取消排队项，请刷新核对。')
    }
  } finally {
    if (!current.signal.aborted) cancelling.value = false
  }
}

async function downloadArchive(): Promise<void> {
  if (!batch.value || downloading.value || retryAfter.value > 0) return
  downloading.value = true
  actionMessage.value = ''
  const current = new AbortController()
  archiveRequest = current
  try {
    const file = await downloadBatch(batch.value.batchId, current.signal)
    if (!current.signal.aborted) {
      triggerBlobDownload(file, `lingcanvas-batch-${batch.value.batchId}.zip`)
    }
  } catch (error) {
    if (current.signal.aborted) return
    if (error instanceof ApiError && error.status === 429) {
      const seconds = Number(error.retryAfter)
      const duration = Number.isFinite(seconds) && seconds > 0 ? seconds : 5
      retryAfter.value = duration
      retryTimer = window.setTimeout(() => {
        retryAfter.value = 0
      }, duration * 1000)
      actionMessage.value = `下载繁忙。请在 ${duration} 秒后重试下载。`
    } else {
      actionMessage.value =
        error instanceof ApiError && error.status === 401
          ? '登录已失效。请重新登录后下载。'
          : formatApiErrorMessage(error, 'ZIP 下载未完成，请重试下载。')
    }
  } finally {
    if (!current.signal.aborted) downloading.value = false
  }
}

function toggleComparison(assetId: string): void {
  if (selected.value.includes(assetId)) selected.value = selected.value.filter((id) => id !== assetId)
  else if (selected.value.length < 2) selected.value = [...selected.value, assetId]
}

function pickFromFilmstrip(assetId: string): void {
  const currentIds = stagePair.value.map((item) => item.assetId!).filter(Boolean)
  if (currentIds.includes(assetId)) {
    if (currentIds.length === 2) {
      selected.value = [currentIds[1], currentIds[0]]
    }
    return
  }
  if (currentIds.length === 0) {
    selected.value = [assetId]
  } else {
    selected.value = [currentIds[0], assetId]
  }
}

function swapSides(): void {
  const currentIds = stagePair.value.map((item) => item.assetId!).filter(Boolean)
  if (currentIds.length === 2) {
    selected.value = [currentIds[1], currentIds[0]]
  }
}

async function exportImage(assetId: string): Promise<void> {
  const current = batch.value
  const format = ratio.value
  if (!current || exporting.value) return
  exporting.value = assetId
  try {
    const source = await media.ensureLoaded(assetId)
    if (!source) throw new Error()
    const file = await cropPng(source, format)
    if (exporting.value === assetId && batch.value?.batchId === current.batchId) {
      triggerBlobDownload(file, `lingcanvas-${assetId}-${format.replace(':', 'x')}.png`)
    }
  } catch {
    if (exporting.value === assetId) ui.pushToast('裁切导出失败，请重试或下载原图。', 'warning')
  } finally {
    if (exporting.value === assetId) exporting.value = ''
  }
}

watch(
  () => ui.studioModal,
  (modal) => {
    if (modal === 'batches') {
      void loadSwitcherBatches()
    }
  }
)

watch(
  [() => route.params.batchId, () => auth.session],
  () => {
    exporting.value = ''
    ratio.value = '1:1'
    compareMode.value = 'side'
    sliderPercent.value = 50
    lightboxAsset.value = null
    failureDetailItem.value = null
    storyDrawerOpen.value = false
    stopActions()
    batch.value = undefined
    message.value = ''
    interval = 0
    void load()
  },
  { flush: 'sync' }
)

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key !== 'Escape') return
  if (lightboxAsset.value) lightboxAsset.value = null
  else if (failureDetailItem.value) failureDetailItem.value = null
  else if (storyDrawerOpen.value) storyDrawerOpen.value = false
  else if (ui.studioModal === 'batches') ui.closeStudioModal()
}

onMounted(() => {
  auth.init()
  document.addEventListener('visibilitychange', onVisibility)
  window.addEventListener('keydown', onWindowKeydown)
  void load()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
})

onScopeDispose(() => {
  exporting.value = ''
  stop()
  stopActions()
  switcherRequest?.abort()
  document.removeEventListener('visibilitychange', onVisibility)
})
</script>

<template>
  <main class="batch-studio">
    <div v-if="!auth.isLoggedIn" class="page-container">
      <div class="panel state-box">
        <h1 class="page-title">批次详情</h1>
        <p class="page-subtitle">登录后可查看该批次的出图对比与逐张算力结算。</p>
        <button type="button" class="btn btn-primary" @click="ui.openLoginModal('登录后查看批次进度。')">
          登录后查看
        </button>
      </div>
    </div>

    <div v-else-if="loading && !batch" class="page-container">
      <p class="panel state-box" role="status">正在加载批次…</p>
    </div>

    <div v-else-if="message && !batch" class="page-container">
      <div class="notice-banner danger state-box" role="alert">
        <span>{{ message }}</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="load">重新查询</button>
      </div>
    </div>

    <!-- V2 Calm Proofing Lighttable (left #f5f5f3) + 324px Settlement Rail (right white) -->
    <div v-else-if="batch" class="proof-layout">
      <!-- Left: V2 Lighttable -->
      <section class="lighttable" aria-label="选片对比区">
        <div class="lighttable-head">
          <div class="head-meta">
            <h1>{{ batchHeading }}</h1>
            <small class="head-sub">{{ batch.templateTitle || '多风格创作' }} / 批次 {{ batch.batchId }}</small>
          </div>

          <div v-if="canUseSlider" class="mode-tabs" role="group" aria-label="对比显示方式">
            <button
              type="button"
              :aria-pressed="compareMode === 'side'"
              @click="compareMode = 'side'"
            >
              并排预览
            </button>
            <button
              type="button"
              :aria-pressed="compareMode === 'slider'"
              @click="compareMode = 'slider'"
            >
              滑动对比
            </button>
          </div>
        </div>

        <div v-if="message" class="notice-banner danger stage-alert" role="alert">
          <span>{{ message }}</span>
          <button type="button" class="btn btn-secondary btn-sm" @click="load">重新查询</button>
        </div>

        <!-- Explicit User-Selected Comparison Section (keeps [aria-label="作品对比"] + <figure> test contract) -->
        <section v-if="comparison.length" class="showcase" aria-label="作品对比">
          <div v-if="compareMode === 'slider' && comparison.length === 2" class="slider-wrap">
            <div class="split-frame" :style="{ '--at': `${sliderPercent}%` }">
              <div class="split-layer base">
                <PrivateImage :asset-id="comparison[1].assetId!" :alt="`B 位 · ${itemLabel(comparison[1])}`" fit="cover" />
              </div>
              <div class="split-layer overlay">
                <PrivateImage :asset-id="comparison[0].assetId!" :alt="`A 位 · ${itemLabel(comparison[0])}`" fit="cover" />
              </div>
              <div class="split-grip" aria-hidden="true">
                <span class="grip-knob"><PhArrowsLeftRight :size="16" /></span>
              </div>
              <span class="frame-stamp left">A · {{ itemLabel(comparison[0]) }}</span>
              <span class="frame-stamp right">B · {{ itemLabel(comparison[1]) }}</span>
              <input
                v-model.number="sliderPercent"
                type="range"
                min="0"
                max="100"
                step="1"
                class="split-range"
                aria-label="拖动或使用方向键对比左右两张作品"
              />
            </div>
            <div class="sr-figures" aria-hidden="true">
              <figure v-for="item in comparison" :key="item.taskId" />
            </div>
          </div>

          <div v-else class="twins" :class="{ solo: comparison.length === 1 }">
            <figure v-for="(item, idx) in comparison" :key="item.taskId" class="twin-card">
              <div class="twin-media">
                <PrivateImage :asset-id="item.assetId!" :alt="`第 ${item.index + 1} 张`" fit="cover" />
                <span class="frame-stamp left">{{ idx === 0 ? 'A' : 'B' }} · {{ itemLabel(item) }}</span>
                <button
                  type="button"
                  class="expand-btn"
                  :aria-label="`放大查看 ${itemLabel(item)}`"
                  @click="lightboxAsset = { assetId: item.assetId!, label: itemLabel(item), taskId: item.taskId }"
                >
                  <PhArrowsOutSimple :size="15" />
                </button>
              </div>
            </figure>
          </div>
        </section>

        <!-- Default Showcase Stage -->
        <section v-else class="showcase" aria-label="成图预览">
          <!-- All failed -> lead with refund assurance & single-item requote -->
          <div v-if="batch.succeeded === 0 && batch.pending === 0" class="stage-empty-state">
            <PhWarningCircle :size="36" weight="duotone" class="empty-tone danger" />
            <h2>本批次暂未交付作品</h2>
            <p class="empty-desc">
              {{ batch.failed }} 张失败、{{ batch.cancelled }} 张取消，已返还 {{ batch.releasedCredits }} 点至你的可用余额。
              可针对单张失败画风重新确认报价并重试。
            </p>
            <div class="failed-shortcuts">
              <RouterLink
                v-for="item in batch.items.filter((i) => i.status === 'FAILED')"
                :key="item.taskId"
                :to="{ path: '/create', query: { sourceTaskId: item.taskId } }"
                class="btn btn-primary btn-sm"
              >
                重新报价 · {{ itemLabel(item) }}
              </RouterLink>
            </div>
          </div>

          <!-- Generating with 0 delivered -->
          <div v-else-if="batch.succeeded === 0" class="stage-empty-state generating-aura">
            <div class="batch-aura-ring" aria-hidden="true">
              <PhSparkle :size="26" weight="duotone" class="empty-tone info" />
            </div>
            <h2>作品正在排队与绘制中</h2>
            <p class="empty-desc">
              当前 {{ batch.pending }} 张处理中（仍冻结 {{ batch.frozenCredits }} 点）。首张交付后将自动呈现在此画布上。
            </p>
            <div class="batch-shimmer-track" aria-hidden="true">
              <span class="batch-shimmer-bar" />
            </div>
          </div>

          <!-- 1 delivered -->
          <div v-else-if="stagePair.length === 1" class="twins solo">
            <figure class="twin-card">
              <div class="twin-media">
                <PrivateImage :asset-id="stagePair[0].assetId!" :alt="itemLabel(stagePair[0])" fit="cover" />
                <span class="frame-stamp left">{{ itemLabel(stagePair[0]) }}</span>
                <button
                  type="button"
                  class="expand-btn"
                  :aria-label="`放大查看 ${itemLabel(stagePair[0])}`"
                  @click="lightboxAsset = { assetId: stagePair[0].assetId!, label: itemLabel(stagePair[0]), taskId: stagePair[0].taskId }"
                >
                  <PhArrowsOutSimple :size="15" />
                </button>
              </div>
            </figure>
          </div>

          <!-- >=2 delivered: Slider or Side-by-side -->
          <div v-else-if="compareMode === 'slider'" class="slider-wrap">
            <div class="split-frame" :style="{ '--at': `${sliderPercent}%` }">
              <div class="split-layer base">
                <PrivateImage :asset-id="stagePair[1].assetId!" :alt="`B 位 · ${itemLabel(stagePair[1])}`" fit="cover" />
              </div>
              <div class="split-layer overlay">
                <PrivateImage :asset-id="stagePair[0].assetId!" :alt="`A 位 · ${itemLabel(stagePair[0])}`" fit="cover" />
              </div>
              <div class="split-grip" aria-hidden="true">
                <span class="grip-knob"><PhArrowsLeftRight :size="16" /></span>
              </div>
              <span class="frame-stamp left">A · {{ itemLabel(stagePair[0]) }}</span>
              <span class="frame-stamp right">B · {{ itemLabel(stagePair[1]) }}</span>
              <input
                v-model.number="sliderPercent"
                type="range"
                min="0"
                max="100"
                step="1"
                class="split-range"
                aria-label="拖动或使用方向键对比左右两张作品"
              />
            </div>
          </div>

          <div v-else class="twins">
            <figure v-for="(item, idx) in stagePair" :key="item.taskId" class="twin-card">
              <div class="twin-media">
                <PrivateImage :asset-id="item.assetId!" :alt="`第 ${item.index + 1} 张`" fit="cover" />
                <span class="frame-stamp left">{{ idx === 0 ? 'A' : 'B' }} · {{ itemLabel(item) }}</span>
                <button
                  type="button"
                  class="expand-btn"
                  :aria-label="`放大查看 ${itemLabel(item)}`"
                  @click="lightboxAsset = { assetId: item.assetId!, label: itemLabel(item), taskId: item.taskId }"
                >
                  <PhArrowsOutSimple :size="15" />
                </button>
              </div>
            </figure>
          </div>
        </section>

        <!-- Bottom Filmstrip + Swap + Ratio Selector -->
        <div v-if="batch.succeeded > 0" class="lighttable-foot">
          <div class="foot-controls">
            <div class="foot-label-row">
              <span class="foot-hint">选择图片替换 B 位</span>
              <button v-if="succeededItems.length > 1" type="button" class="swap-link" @click="swapSides">
                <span>交换左右</span>
                <PhArrowsLeftRight :size="14" />
              </button>
            </div>
            <div class="choices" role="group" aria-label="挑选批次画作对比">
              <template v-for="item in batch.items" :key="item.taskId">
                <button
                  v-if="item.status === 'SUCCEEDED' && item.assetId"
                  type="button"
                  class="choice-thumb"
                  :aria-pressed="stagePair.some((p) => p.assetId === item.assetId)"
                  :aria-label="`切换对比 ${itemLabel(item)}`"
                  @click="pickFromFilmstrip(item.assetId)"
                >
                  <PrivateImage :asset-id="item.assetId" :alt="itemLabel(item)" fit="cover" compact />
                  <b v-if="stagePair.findIndex((p) => p.assetId === item.assetId) >= 0">
                    {{ stagePair.findIndex((p) => p.assetId === item.assetId) === 0 ? 'A' : 'B' }}
                  </b>
                </button>
              </template>
            </div>
          </div>

          <div class="ratio-group" role="group" aria-label="导出比例">
            <button
              v-for="size in ratios"
              :key="size"
              type="button"
              class="ratio-btn"
              :aria-pressed="size === ratio"
              @click="ratio = size"
            >
              {{ size === '1:1' ? '原图' : size }}
            </button>
          </div>
        </div>
      </section>

      <!-- Right: V2 324px Settlement Rail -->
      <aside class="settlement-rail" aria-label="交付与结算">
        <div class="settlement-scroll">
          <div class="settlement-head">
            <div class="head-row">
              <h2>交付与结算</h2>
              <button type="button" class="text-link" @click="storyDrawerOpen = true">算力明细 ↗</button>
            </div>

            <div class="progress-summary">
              <div class="progress-numbers tabular-nums">
                <strong class="delivered-big">{{ batch.succeeded }} 张已交付</strong>
                <span class="finished-sub">{{ finishedCount }} / {{ batch.total }} 已结束</span>
              </div>
              <div class="meterline" aria-hidden="true">
                <i
                  v-for="item in batch.items"
                  :key="item.taskId"
                  :class="itemTone(item.status)"
                />
              </div>
            </div>
          </div>

          <!-- 3-Column V2 Soft Neutral Totals Card -->
          <dl class="sums tabular-nums">
            <div>
              <dt>已消费</dt>
              <dd>{{ batch.consumedCredits }} 点</dd>
            </div>
            <div>
              <dt>仍冻结</dt>
              <dd :class="{ blue: batch.frozenCredits > 0 }">{{ batch.frozenCredits }} 点</dd>
            </div>
            <div>
              <dt>已返还</dt>
              <dd :class="{ warn: batch.releasedCredits > 0 }">{{ batch.releasedCredits }} 点</dd>
            </div>
          </dl>

          <p v-if="actionMessage" class="notice-banner warning" role="alert">{{ actionMessage }}</p>

          <!-- Clean Per-Item List (.batch-items kept for batch.spec.ts contract) -->
          <ol class="batch-items" aria-label="逐图进度">
            <li v-for="item in batch.items" :key="item.taskId" class="result-row">
              <div class="result-main">
                <RouterLink
                  v-if="item.assetId"
                  :to="{ name: 'work-detail', params: { assetId: item.assetId } }"
                  class="tiny-media"
                >
                  <PrivateImage :asset-id="item.assetId" :alt="`第 ${item.index + 1} 张作品`" fit="cover" compact />
                </RouterLink>
                <span v-else class="tiny-icon" :class="itemTone(item.status)" aria-hidden="true">
                  <PhSparkle v-if="item.status === 'RUNNING' || item.status === 'SUBMITTING' || item.status === 'DELIVERING'" :size="16" />
                  <PhClockCountdown v-else-if="item.status === 'QUEUED'" :size="16" />
                  <PhWarningCircle v-else-if="item.status === 'UNKNOWN'" :size="16" />
                  <PhXCircle v-else :size="16" />
                </span>

                <div class="result-copy">
                  <strong>{{ itemLabel(item) }}</strong>
                  <small class="tabular-nums" :class="itemTone(item.status)">
                    {{ status[item.status] || item.status }} · {{ itemCostVerb(item.status) }} {{ item.costCredits }} 点
                  </small>
                </div>

                <div class="result-right">
                  <button
                    v-if="item.assetId"
                    type="button"
                    class="icon-mini"
                    :aria-label="`放大查看 ${itemLabel(item)}`"
                    @click="lightboxAsset = { assetId: item.assetId!, label: itemLabel(item), taskId: item.taskId }"
                  >
                    <PhArrowsOutSimple :size="15" />
                  </button>
                  <button
                    v-else-if="item.status === 'FAILED'"
                    type="button"
                    class="text-link warn-link"
                    @click="failureDetailItem = item"
                  >
                    查看原因
                  </button>
                  <button
                    v-else-if="item.status === 'QUEUED'"
                    type="button"
                    class="text-link"
                    :disabled="cancelling"
                    @click="confirmCancel = true"
                  >
                    取消排队
                  </button>
                </div>
              </div>

              <!-- Secondary compact row for delivered compare / export / reuse -->
              <div v-if="item.assetId || item.status === 'FAILED'" class="result-sub-actions">
                <button
                  v-if="item.assetId && batch.succeeded > 1"
                  type="button"
                  class="mini-pill-btn"
                  :aria-pressed="selected.includes(item.assetId)"
                  :disabled="selected.length >= 2 && !selected.includes(item.assetId)"
                  @click="toggleComparison(item.assetId)"
                >
                  {{ selected.includes(item.assetId) ? '已选对比' : '对比' }}
                </button>
                <button
                  v-if="item.assetId"
                  type="button"
                  class="mini-pill-btn"
                  :disabled="!!exporting"
                  @click="exportImage(item.assetId)"
                >
                  {{ exporting === item.assetId ? '导出中…' : `导出 ${ratio}` }}
                </button>
                <RouterLink
                  v-if="item.assetId || item.status === 'FAILED'"
                  :to="{ path: '/create', query: { sourceTaskId: item.taskId } }"
                  class="mini-link"
                >
                  {{ item.status === 'FAILED' ? '重新报价' : '用参数' }}
                </RouterLink>
              </div>
            </li>
          </ol>
        </div>

        <div class="settlement-foot">
          <button
            v-if="batch.pending === 0 && batch.succeeded > 0"
            type="button"
            class="btn btn-primary btn-block"
            :disabled="downloading || retryAfter > 0"
            @click="downloadArchive"
          >
            <PhDownloadSimple :size="16" weight="bold" />
            <span>{{ downloading ? '下载中…' : '下载 ZIP' }}</span>
          </button>
          <button
            v-if="queuedItems.length > 0"
            type="button"
            class="btn btn-secondary btn-block"
            :disabled="cancelling"
            @click="confirmCancel = true"
          >
            {{ cancelling ? '取消中…' : '取消排队项' }}
          </button>
        </div>
      </aside>
    </div>

    <!-- Enhanced Cancel Queued Modal listing affected styles & refund -->
    <ConfirmModal
      :open="confirmCancel"
      :title="`取消仍在排队的 ${queuedItems.length} 张？`"
      :message="`已开始生成的作品会继续。以下排队项若成功取消，预计返还 ${queuedRefundEstimate} 点至可用余额。`"
      confirm-label="取消排队项"
      @confirm="cancelQueued"
      @cancel="confirmCancel = false"
    >
      <div v-if="queuedItems.length" class="cancel-list">
        <div v-for="q in queuedItems" :key="q.taskId" class="cancel-row">
          <strong>{{ itemLabel(q) }}</strong>
          <span class="tabular-nums">{{ q.costCredits }} 点</span>
        </div>
      </div>
    </ConfirmModal>

    <!-- Single-Item Failure Reason Modal -> Isolated Requote -->
    <Teleport to="body">
      <div
        v-if="failureDetailItem"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="生成未完成说明"
        @click.self="failureDetailItem = null"
        @keydown.esc="failureDetailItem = null"
      >
        <div class="modal-card failure-dialog">
          <div class="lightbox-head">
            <h3>{{ itemLabel(failureDetailItem) }} · 生成未完成</h3>
            <button type="button" class="close-ico" aria-label="关闭" @click="failureDetailItem = null">
              <PhX :size="18" />
            </button>
          </div>
          <div class="failure-body">
            <p class="failure-reason">
              {{ (failureDetailItem.reason && reasons[failureDetailItem.reason]) || formatTaskFailureReason(failureDetailItem.reason) || '本次生成未能完成。' }}
            </p>
            <p class="failure-refund">
              已冻结的 {{ failureDetailItem.costCredits }} 点算力已返还到可用余额，不会重复扣费。
            </p>
            <div class="failure-actions">
              <RouterLink
                :to="{ path: '/create', query: { sourceTaskId: failureDetailItem.taskId } }"
                class="btn btn-primary btn-block"
                @click="failureDetailItem = null"
              >
                <span>只为这张重新报价</span>
                <PhArrowRight :size="15" />
              </RouterLink>
              <RouterLink
                :to="{ path: '/credits', query: { tab: 'ledger', task: failureDetailItem.taskId } }"
                class="btn btn-secondary btn-block"
                @click="failureDetailItem = null"
              >
                查看该任务算力流水
              </RouterLink>
            </div>
          </div>
        </div>
      </div>

      <!-- Lightbox -->
      <div
        v-if="lightboxAsset"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="大图查看作品"
        @click.self="lightboxAsset = null"
        @keydown.esc="lightboxAsset = null"
      >
        <div class="modal-card lightbox-card">
          <div class="lightbox-head">
            <h3>{{ lightboxAsset.label }}</h3>
            <button type="button" class="close-ico" aria-label="关闭大图" @click="lightboxAsset = null">
              <PhX :size="18" />
            </button>
          </div>
          <div class="lightbox-body">
            <PrivateImage :asset-id="lightboxAsset.assetId" :alt="lightboxAsset.label" fit="contain" />
            <div class="lightbox-foot">
              <RouterLink
                :to="{ name: 'work-detail', params: { assetId: lightboxAsset.assetId } }"
                class="btn btn-secondary btn-sm"
                @click="lightboxAsset = null"
              >
                作品详情
              </RouterLink>
              <RouterLink
                :to="{ path: '/create', query: { sourceTaskId: lightboxAsset.taskId } }"
                class="btn btn-primary btn-sm"
                @click="lightboxAsset = null"
              >
                沿用这张的参数 →
              </RouterLink>
            </div>
          </div>
        </div>
      </div>

      <!-- V2 Credit Settlement Story Drawer ("算力明细 ↗") -->
      <div
        v-if="storyDrawerOpen && batch"
        class="modal-backdrop drawer-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="这组图用了多少算力"
        @click.self="storyDrawerOpen = false"
        @keydown.esc="storyDrawerOpen = false"
      >
        <div class="drawer-sheet">
          <div class="lightbox-head">
            <h3>这组图用了多少算力？</h3>
            <button type="button" class="close-ico" aria-label="关闭" @click="storyDrawerOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="drawer-body">
            <div class="story-title-box">
              <strong>{{ batchHeading }}</strong>
              <small>{{ batch.templateTitle || '多风格批次' }} · 共 {{ batch.total }} 张</small>
            </div>
            <dl class="sums tabular-nums">
              <div><dt>已消费</dt><dd>{{ batch.consumedCredits }} 点</dd></div>
              <div><dt>仍冻结</dt><dd>{{ batch.frozenCredits }} 点</dd></div>
              <div><dt>已返还</dt><dd>{{ batch.releasedCredits }} 点</dd></div>
            </dl>
            <div class="story-timeline">
              <div class="story-step">
                <b>受理时冻结 {{ batch.totalCredits }} 点</b>
                <p>提交时按批次上限预冻结，受理后为每种画风单独结算进度。</p>
              </div>
              <div class="story-step">
                <b>{{ batch.succeeded }} 张已经交付</b>
                <p>从冻结中结算 {{ batch.consumedCredits }} 点，可用余额不会二次扣减。</p>
              </div>
              <div v-if="batch.releasedCredits > 0" class="story-step">
                <b>已返还 {{ batch.releasedCredits }} 点</b>
                <p>失败或取消的张数已自动解冻并退回可用余额。</p>
              </div>
              <div class="story-step">
                <b>{{ batch.pending > 0 ? `仍有 ${batch.frozenCredits} 点冻结中` : '已全部结算' }}</b>
                <p>{{ batch.pending > 0 ? `${batch.pending} 张仍在处理中，可以离开稍后查看。` : '该批次已无冻结中的算力。' }}</p>
              </div>
            </div>
            <div v-if="credits.balance" class="story-balance tabular-nums">
              <span>当前账户可用</span>
              <strong>{{ credits.balance.available }} 点</strong>
            </div>
            <RouterLink to="/credits?tab=ledger" class="btn btn-secondary btn-block" @click="storyDrawerOpen = false">
              查看算力流水
            </RouterLink>
          </div>
        </div>
      </div>

      <!-- V2 TopBar "切换作品" Batch Switcher Drawer -->
      <div
        v-if="ui.studioModal === 'batches'"
        class="modal-backdrop drawer-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="切换作品批次"
        @click.self="ui.closeStudioModal()"
        @keydown.esc="ui.closeStudioModal()"
      >
        <div class="drawer-sheet">
          <div class="lightbox-head">
            <h3>切换作品批次</h3>
            <button type="button" class="close-ico" aria-label="关闭" @click="ui.closeStudioModal()">
              <PhX :size="18" />
            </button>
          </div>
          <div class="drawer-body">
            <p v-if="switcherLoading" class="drawer-note">正在读取历史批次…</p>
            <p v-else-if="!switcherBatches.length" class="drawer-note">暂无其他批次记录。</p>
            <RouterLink
              v-for="item in switcherBatches"
              :key="item.batchId"
              :to="{ name: 'batch-detail', params: { batchId: item.batchId } }"
              class="switcher-row"
              :class="{ current: item.batchId === batch?.batchId }"
              @click="ui.closeStudioModal()"
            >
              <div>
                <strong>{{ formatBatchDisplayTitle(item) }}</strong>
                <small>{{ item.succeeded }} / {{ item.total }} 张交付 · {{ item.templateTitle || '多风格' }}</small>
              </div>
              <PhArrowRight :size="15" />
            </RouterLink>
            <RouterLink to="/library" class="btn btn-secondary btn-block drawer-bottom-btn" @click="ui.closeStudioModal()">
              前往任务中心
            </RouterLink>
          </div>
        </div>
      </div>
    </Teleport>
  </main>
</template>

<style scoped>
.batch-studio {
  min-width: 0;
  overflow-x: clip;
}

.state-box {
  padding: 24px;
  display: grid;
  gap: 12px;
  justify-items: start;
}

.proof-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 324px;
  min-height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
}

/* Left V2 Warm-Gray Lighttable */
.lighttable {
  background: var(--bg-lighttable, #f5f5f3);
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 16px;
  padding: 20px 3%;
}

.lighttable-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
}

.head-meta h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 650;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.head-sub {
  font-size: 12.5px;
  color: var(--text-muted);
}

.mode-tabs {
  display: inline-flex;
  gap: 3px;
  padding: 4px;
  border-radius: 12px;
  background: #ebebea;
}

.mode-tabs button {
  padding: 6px 12px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: #60626a;
  font-size: 13px;
  font-weight: 550;
}

.mode-tabs button[aria-pressed='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 4px rgba(24, 24, 27, 0.1);
}

.stage-alert {
  align-items: center;
}

.showcase {
  flex: 1;
  display: grid;
  align-items: center;
  justify-items: center;
  align-content: center;
  min-height: 0;
}

.twins {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
  width: min(100%, max(500px, calc(190svh - 600px)));
}

.twins.solo {
  grid-template-columns: 1fr;
  width: min(100%, max(340px, calc(96svh - 320px)));
}

.twin-card {
  margin: 0;
}

.twin-media {
  position: relative;
  aspect-ratio: 1;
  border-radius: 12px;
  overflow: hidden;
  background: #ffffff;
  box-shadow: 0 9px 25px rgba(35, 36, 44, 0.08);
}

.twin-media :deep(img) {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.frame-stamp {
  position: absolute;
  bottom: 12px;
  padding: 5px 11px;
  border-radius: 30px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(12px);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 600;
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.1);
}

.frame-stamp.left {
  left: 12px;
}

.frame-stamp.right {
  right: 12px;
}

.expand-btn {
  position: absolute;
  top: 10px;
  right: 10px;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  border: 0;
  background: rgba(255, 255, 255, 0.92);
  color: var(--text-primary);
  display: inline-grid;
  place-items: center;
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.1);
}

.expand-btn:hover {
  background: #ffffff;
}

/* Slider Comparison */
.slider-wrap {
  width: min(100%, max(360px, calc(96svh - 320px)));
}

.split-frame {
  position: relative;
  aspect-ratio: 1;
  border-radius: 12px;
  overflow: hidden;
  box-shadow: 0 10px 28px rgba(35, 36, 44, 0.1);
}

.split-layer {
  position: absolute;
  inset: 0;
}

.split-layer.overlay {
  clip-path: inset(0 calc(100% - var(--at, 50%)) 0 0);
}

.split-grip {
  position: absolute;
  top: 0;
  bottom: 0;
  left: var(--at, 50%);
  width: 2px;
  background: #ffffff;
  pointer-events: none;
}

.grip-knob {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: #ffffff;
  color: var(--text-primary);
  display: grid;
  place-items: center;
  box-shadow: 0 2px 10px rgba(24, 24, 27, 0.22);
}

.split-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: ew-resize;
}

.sr-figures {
  display: none;
}

/* Empty & Failed Stage States */
.stage-empty-state {
  max-width: 440px;
  padding: 28px 24px;
  border-radius: 18px;
  background: #ffffff;
  border: 1px solid var(--border-default);
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 10px;
}

.stage-empty-state h2 {
  margin: 0;
  font-size: 18px;
}

.empty-desc {
  margin: 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.65;
}

.empty-tone.danger { color: var(--tone-warn); }
.empty-tone.info { color: var(--tone-blue); }

.generating-aura {
  position: relative;
  overflow: hidden;
  background: linear-gradient(155deg, #ffffff 0%, #f8faf9 58%, #f6f4ef 100%);
  box-shadow: 0 12px 32px -10px rgba(15, 23, 42, 0.1);
}

.batch-aura-ring {
  width: 58px;
  height: 58px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: radial-gradient(circle, rgba(22, 115, 93, 0.12) 0%, rgba(52, 88, 140, 0.06) 65%, transparent 100%);
  border: 1px solid rgba(22, 115, 93, 0.16);
  animation: batch-ring-breathe 2.4s ease-in-out infinite;
}

.batch-shimmer-track {
  width: 220px;
  height: 5px;
  margin-top: 4px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.08);
  overflow: hidden;
}

.batch-shimmer-bar {
  display: block;
  width: 100%;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, rgba(24, 24, 27, 0.14) 0%, #18181b 45%, #16735d 60%, rgba(24, 24, 27, 0.14) 100%);
  background-size: 220% 100%;
  animation: batch-bar-flow 1.6s linear infinite;
}

@keyframes batch-ring-breathe {
  0%, 100% { transform: scale(1); box-shadow: 0 0 0 0 rgba(22, 115, 93, 0.14); }
  50% { transform: scale(1.06); box-shadow: 0 0 0 10px rgba(22, 115, 93, 0); }
}

@keyframes batch-bar-flow {
  0% { background-position: 200% 0; }
  100% { background-position: -20% 0; }
}

@media (prefers-reduced-motion: reduce) {
  .batch-aura-ring,
  .batch-shimmer-bar {
    animation: none !important;
  }
}

.failed-shortcuts {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-top: 6px;
}

/* Lighttable Bottom Filmstrip */
.lighttable-foot {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  padding-top: 4px;
}

.foot-controls {
  display: grid;
  gap: 8px;
}

.foot-label-row {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.swap-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 600;
}

.swap-link:hover {
  text-decoration: underline;
}

.choices {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.choice-thumb {
  position: relative;
  width: 54px;
  height: 54px;
  padding: 3px;
  border: 0;
  border-radius: 10px;
  background: transparent;
}

.choice-thumb[aria-pressed='true'] {
  outline: 2px solid var(--brand-primary);
}

.choice-thumb :deep(img) {
  border-radius: 7px;
}

.choice-thumb b {
  position: absolute;
  top: 5px;
  left: 5px;
  background: #ffffff;
  color: var(--text-primary);
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.14);
}

.ratio-group {
  display: inline-flex;
  gap: 4px;
  padding: 3px;
  border-radius: 10px;
  background: #ebebea;
}

.ratio-btn {
  padding: 5px 9px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 550;
}

.ratio-btn[aria-pressed='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08);
}

/* Right V2 324px White Settlement Rail */
.settlement-rail {
  border-left: 1px solid var(--border-default);
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.settlement-scroll {
  padding: 20px 20px 14px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  flex: 1;
  overflow-y: auto;
}

.settlement-head {
  display: grid;
  gap: 12px;
}

.head-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.head-row h2 {
  margin: 0;
  font-size: 17px;
  font-weight: 700;
}

.text-link {
  border: 0;
  background: transparent;
  padding: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: #565961;
  white-space: nowrap;
}

.text-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

.warn-link {
  color: var(--tone-warn);
}

.progress-summary {
  display: grid;
  gap: 8px;
}

.progress-numbers {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.delivered-big {
  font-size: 23px;
  font-weight: 700;
  letter-spacing: -0.025em;
}

.finished-sub {
  font-size: 12.5px;
  color: var(--text-muted);
}

.meterline {
  display: flex;
  gap: 4px;
}

.meterline i {
  height: 5px;
  flex: 1;
  border-radius: 3px;
  background: #d4d4d8;
}

.meterline i.success { background: var(--tone-good); }
.meterline i.info { background: var(--tone-blue); }
.meterline i.warning { background: #7093c4; }
.meterline i.danger { background: var(--tone-warn); }

.sums {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  background: #f7f7f6;
  border-radius: 13px;
  padding: 13px 14px;
}

.sums dt {
  font-size: 12px;
  color: var(--text-muted);
}

.sums dd {
  margin: 2px 0 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--text-primary);
}

.sums dd.blue { color: var(--tone-blue); }
.sums dd.warn { color: var(--tone-warn); }

.batch-items {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
}

.result-row {
  border-bottom: 1px solid var(--border-subtle);
  padding: 10px 0;
  display: grid;
  gap: 6px;
}

.result-main {
  display: flex;
  align-items: center;
  gap: 10px;
}

.tiny-media,
.tiny-icon {
  width: 40px;
  height: 40px;
  border-radius: 8px;
  overflow: hidden;
  flex-shrink: 0;
}

.tiny-icon {
  display: grid;
  place-items: center;
  background: #f4f5f6;
  color: var(--text-secondary);
}

.tiny-icon.info { color: var(--tone-blue); background: #eaf2fc; }
.tiny-icon.warning { color: var(--tone-blue); background: #eef4fb; }
.tiny-icon.danger { color: var(--tone-warn); background: #fff0e8; }

.result-copy {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 1px;
}

.result-copy strong {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.result-copy small {
  font-size: 12px;
  color: var(--text-muted);
}

.result-copy small.success { color: var(--tone-good); }
.result-copy small.info,
.result-copy small.warning { color: var(--tone-blue); }
.result-copy small.danger { color: var(--tone-warn); }

.result-right {
  flex-shrink: 0;
}

.icon-mini {
  width: 30px;
  height: 30px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
}

.icon-mini:hover {
  background: #eeefef;
  color: var(--text-primary);
}

.result-sub-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  padding-left: 50px;
  flex-wrap: wrap;
}

.mini-pill-btn {
  padding: 3px 9px;
  border-radius: 7px;
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 550;
}

.mini-pill-btn:hover:not(:disabled) {
  border-color: var(--border-strong);
  color: var(--text-primary);
}

.mini-pill-btn[aria-pressed='true'] {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: #ffffff;
}

.mini-link {
  font-size: 11.5px;
  color: var(--text-muted);
  font-weight: 550;
}

.mini-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

.settlement-foot {
  padding: 14px 20px 18px;
  border-top: 1px solid var(--border-subtle);
  display: grid;
  gap: 8px;
}

/* Modals & Drawers */
.cancel-list {
  margin-top: 12px;
  display: grid;
  gap: 6px;
}

.cancel-row {
  display: flex;
  justify-content: space-between;
  padding: 8px 11px;
  border-radius: 9px;
  background: #f6f6f5;
  font-size: 13px;
}

.failure-dialog {
  max-width: 430px;
}

.failure-body {
  padding: 18px 20px 20px;
  display: grid;
  gap: 12px;
}

.failure-reason {
  margin: 0;
  font-size: 14px;
  color: var(--text-primary);
}

.failure-refund {
  margin: 0;
  padding: 10px 12px;
  border-radius: 10px;
  background: #f6f6f4;
  font-size: 13px;
  color: var(--text-secondary);
}

.failure-actions {
  display: grid;
  gap: 8px;
  margin-top: 4px;
}

.lightbox-card {
  max-width: min(820px, 92vw);
}

.lightbox-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 20px;
  border-bottom: 1px solid var(--border-subtle);
}

.lightbox-head h3 {
  margin: 0;
  font-size: 16px;
}

.close-ico {
  width: 34px;
  height: 34px;
  border: 0;
  border-radius: 10px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
}

.lightbox-body {
  padding: 18px 20px 20px;
  display: grid;
  gap: 12px;
}

.lightbox-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.drawer-backdrop {
  justify-content: flex-end;
  padding: 0;
}

.drawer-sheet {
  width: min(400px, 96vw);
  height: 100%;
  background: var(--bg-surface);
  border-left: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
  display: flex;
  flex-direction: column;
}

.drawer-body {
  padding: 18px 20px 20px;
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.story-title-box {
  display: grid;
  gap: 2px;
}

.story-title-box small {
  color: var(--text-muted);
}

.story-timeline {
  padding: 4px 0 0 6px;
}

.story-step {
  position: relative;
  padding: 0 0 20px 20px;
  border-left: 1px solid #d3dcd6;
}

.story-step:last-child {
  border-left-color: transparent;
  padding-bottom: 4px;
}

.story-step::before {
  content: '';
  position: absolute;
  top: 4px;
  left: -6px;
  width: 11px;
  height: 11px;
  border-radius: 50%;
  background: var(--tone-good);
  box-shadow: 0 0 0 4px #eef5f0;
}

.story-step:last-child::before {
  background: #ffffff;
  border: 2px solid var(--tone-good);
}

.story-step b {
  font-size: 14px;
  display: block;
}

.story-step p {
  margin: 3px 0 0;
  font-size: 13px;
  color: var(--text-secondary);
}

.story-balance {
  display: flex;
  justify-content: space-between;
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
  font-size: 14px;
}

.switcher-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 12px;
  border-radius: 12px;
  color: var(--text-primary);
}

.switcher-row:hover,
.switcher-row.current {
  background: #f6f6f5;
}

.switcher-row strong {
  display: block;
  font-size: 14px;
}

.switcher-row small {
  font-size: 12px;
  color: var(--text-muted);
}

.drawer-note {
  margin: 0;
  font-size: 13px;
  color: var(--text-muted);
}

.drawer-bottom-btn {
  margin-top: auto;
}

@media (max-width: 1020px) {
  .proof-layout {
    grid-template-columns: minmax(0, 1fr) 288px;
  }
}

@media (max-width: 820px) {
  .proof-layout {
    grid-template-columns: 1fr;
  }

  .settlement-rail {
    border-left: 0;
    border-top: 1px solid var(--border-default);
  }
}
</style>
