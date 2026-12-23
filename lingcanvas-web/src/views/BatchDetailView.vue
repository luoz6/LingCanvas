<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhArrowLeft,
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
import { cancelBatch, downloadBatch, getBatch } from '@/api/templates'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import { useMediaStore } from '@/stores/media'
import { useUiStore } from '@/stores/ui'
import type { BatchDetail } from '@/types/templates'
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
const cropRatio = computed(() => ratio.value.replace(':', ' / '))
const exporting = ref('')
const selected = ref<string[]>([])
const compareMode = ref<'side' | 'slider'>('side')
const sliderPercent = ref(50)
const lightboxAsset = ref<{ assetId: string; label: string } | null>(null)
const confirmCancel = ref(false)
const cancelling = ref(false)
const downloading = ref(false)
const retryAfter = ref(0)

const succeededItems = computed(() =>
  (batch.value?.items ?? []).filter((item) => item.status === 'SUCCEEDED' && Boolean(item.assetId))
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
  [() => route.params.batchId, () => auth.session],
  () => {
    exporting.value = ''
    ratio.value = '1:1'
    compareMode.value = 'side'
    sliderPercent.value = 50
    lightboxAsset.value = null
    stopActions()
    batch.value = undefined
    message.value = ''
    interval = 0
    void load()
  },
  { flush: 'sync' }
)

onMounted(() => {
  auth.init()
  document.addEventListener('visibilitychange', onVisibility)
  void load()
})

onScopeDispose(() => {
  exporting.value = ''
  stop()
  stopActions()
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

    <div v-else-if="batch" class="proof-shell">
      <!-- Pure White Top Action Bar (matches Proposal 1 Screen 05) -->
      <header class="proof-topbar">
        <div class="topbar-left">
          <RouterLink :to="{ path: '/library', query: { tab: 'batches' } }" class="back-link">
            <PhArrowLeft :size="15" />
            <span>任务中心</span>
          </RouterLink>
          <span class="crumb-sep" aria-hidden="true">/</span>
          <h1 class="topbar-title">{{ batchHeading }}</h1>
          <span class="mono batch-id-chip">{{ batch.batchId }}</span>
        </div>

        <div v-if="canUseSlider" class="mode-tabs" role="group" aria-label="对比显示方式">
          <button
            type="button"
            :aria-pressed="compareMode === 'side'"
            @click="compareMode = 'side'"
          >
            并排对比
          </button>
          <button
            type="button"
            :aria-pressed="compareMode === 'slider'"
            @click="compareMode = 'slider'"
          >
            滑动对比
          </button>
        </div>

        <div class="topbar-actions">
          <button
            v-if="succeededItems.length > 1"
            type="button"
            class="btn btn-secondary btn-sm"
            @click="swapSides"
          >
            <PhArrowsLeftRight :size="14" />
            <span>交换 A/B</span>
          </button>
          <button
            v-if="batch.pending === 0 && batch.succeeded > 0"
            type="button"
            class="btn btn-primary btn-sm"
            :disabled="downloading || retryAfter > 0"
            @click="downloadArchive"
          >
            <PhDownloadSimple :size="15" weight="bold" />
            <span>{{ downloading ? '下载中…' : '下载 ZIP' }}</span>
          </button>
        </div>
      </header>

      <div class="proof-layout">
        <!-- Left: Light Micro-Dot Proofing Stage & Bottom Filmstrip -->
        <section class="proof-stage studio-dot-canvas" aria-label="选片对比区">
          <div v-if="message" class="notice-banner danger stage-alert" role="alert">
            <span>{{ message }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="load">重新查询</button>
          </div>

          <!-- Explicit User-Selected Comparison Section (keeps test contract [aria-label="作品对比"] exact) -->
          <section v-if="comparison.length" class="compare-stage" aria-label="作品对比">
            <div v-if="compareMode === 'slider' && comparison.length === 2" class="slider-compare">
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
                <span class="frame-stamp left"><i class="stamp-dot" aria-hidden="true" />A · {{ itemLabel(comparison[0]) }}</span>
                <span class="frame-stamp right"><i class="stamp-dot" aria-hidden="true" />B · {{ itemLabel(comparison[1]) }}</span>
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

            <div v-else class="compare-grid" :class="{ single: comparison.length === 1 }">
              <figure v-for="(item, idx) in comparison" :key="item.taskId" class="compare-figure">
                <div class="compare-preview">
                  <PrivateImage :asset-id="item.assetId!" :alt="`第 ${item.index + 1} 张`" fit="cover" />
                  <span class="frame-stamp left">
                    <i class="stamp-dot" aria-hidden="true" />{{ idx === 0 ? 'A' : 'B' }} · {{ itemLabel(item) }}
                  </span>
                  <button
                    type="button"
                    class="expand-btn"
                    :aria-label="`放大查看 ${itemLabel(item)}`"
                    @click="lightboxAsset = { assetId: item.assetId!, label: itemLabel(item) }"
                  >
                    <PhArrowsOutSimple :size="15" />
                  </button>
                </div>
                <figcaption>第 {{ item.index + 1 }} 张 · {{ itemLabel(item) }}</figcaption>
              </figure>
            </div>
          </section>

          <!-- Default Proof Stage when no explicit compare subset toggled yet -->
          <section v-else class="compare-stage" aria-label="成图预览">
            <!-- Constraint #4: All failed -> lead with failure reasons, refund assurance, and requote -->
            <div v-if="batch.succeeded === 0 && batch.pending === 0" class="stage-empty-state">
              <PhWarningCircle :size="36" weight="duotone" class="empty-tone danger" />
              <h2>本批次暂未交付作品</h2>
              <p class="empty-desc">
                {{ batch.failed }} 张失败、{{ batch.cancelled }} 张取消，已返还 {{ batch.releasedCredits }} 点至你的可用余额。
                你可以针对单张失败画风重新确认报价并重试。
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

            <!-- Still generating with 0 delivered so far -->
            <div v-else-if="batch.succeeded === 0" class="stage-empty-state">
              <PhSparkle :size="36" weight="duotone" class="empty-tone info" />
              <h2>作品正在排队与绘制中</h2>
              <p class="empty-desc">
                当前 {{ batch.pending }} 张处理中（仍冻结 {{ batch.frozenCredits }} 点）。首张交付后将自动呈现在此画布上。
              </p>
            </div>

            <!-- Single succeeded image -> show large directly -->
            <div v-else-if="stagePair.length === 1" class="single-hero-preview">
              <figure class="compare-figure">
                <div class="compare-preview">
                  <PrivateImage :asset-id="stagePair[0].assetId!" :alt="itemLabel(stagePair[0])" fit="cover" />
                  <span class="frame-stamp left"><i class="stamp-dot" aria-hidden="true" />{{ itemLabel(stagePair[0]) }}</span>
                  <button
                    type="button"
                    class="expand-btn"
                    :aria-label="`放大查看 ${itemLabel(stagePair[0])}`"
                    @click="lightboxAsset = { assetId: stagePair[0].assetId!, label: itemLabel(stagePair[0]) }"
                  >
                    <PhArrowsOutSimple :size="15" />
                  </button>
                </div>
                <figcaption>第 {{ stagePair[0].index + 1 }} 张 · {{ itemLabel(stagePair[0]) }}</figcaption>
              </figure>
            </div>

            <!-- Two or more succeeded images -> side-by-side or slider -->
            <div v-else-if="compareMode === 'slider'" class="slider-compare">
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
                <span class="frame-stamp left"><i class="stamp-dot" aria-hidden="true" />A · {{ itemLabel(stagePair[0]) }}</span>
                <span class="frame-stamp right"><i class="stamp-dot" aria-hidden="true" />B · {{ itemLabel(stagePair[1]) }}</span>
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

            <div v-else class="compare-grid">
              <figure v-for="(item, idx) in stagePair" :key="item.taskId" class="compare-figure">
                <div class="compare-preview">
                  <PrivateImage :asset-id="item.assetId!" :alt="`第 ${item.index + 1} 张`" fit="cover" />
                  <span class="frame-stamp left">
                    <i class="stamp-dot" aria-hidden="true" />{{ idx === 0 ? 'A' : 'B' }} · {{ itemLabel(item) }}
                  </span>
                  <button
                    type="button"
                    class="expand-btn"
                    :aria-label="`放大查看 ${itemLabel(item)}`"
                    @click="lightboxAsset = { assetId: item.assetId!, label: itemLabel(item) }"
                  >
                    <PhArrowsOutSimple :size="15" />
                  </button>
                </div>
                <figcaption>第 {{ item.index + 1 }} 张 · {{ itemLabel(item) }}</figcaption>
              </figure>
            </div>
          </section>

          <!-- Docked White Bottom Strip: All Batch Items + Crop Ratio Pills -->
          <div v-if="batch.succeeded > 0" class="proof-bottom">
            <div class="filmstrip-list" role="group" aria-label="挑选批次画作对比">
              <template v-for="item in batch.items" :key="item.taskId">
                <button
                  v-if="item.status === 'SUCCEEDED' && item.assetId"
                  type="button"
                  class="proof-thumb"
                  :aria-pressed="stagePair.some((p) => p.assetId === item.assetId)"
                  :aria-label="`切换对比 ${itemLabel(item)}`"
                  @click="pickFromFilmstrip(item.assetId)"
                >
                  <PrivateImage :asset-id="item.assetId" :alt="itemLabel(item)" fit="cover" compact />
                  <span
                    v-if="stagePair.findIndex((p) => p.assetId === item.assetId) >= 0"
                    class="thumb-slot-badge"
                  >
                    {{ stagePair.findIndex((p) => p.assetId === item.assetId) === 0 ? 'A' : 'B' }}
                  </span>
                </button>
                <div v-else class="proof-thumb-state" :class="itemTone(item.status)" :title="`${itemLabel(item)} · ${status[item.status] || item.status}`">
                  <span class="thumb-state-dot" :class="itemTone(item.status)" aria-hidden="true" />
                  <span>{{ item.status === 'FAILED' ? '已返还' : status[item.status] || item.status }}</span>
                </div>
              </template>
            </div>

            <div class="crop-tools" role="group" aria-label="导出比例">
              <div class="ratio-group">
                <button
                  v-for="size in ratios"
                  :key="size"
                  type="button"
                  class="ratio-btn"
                  :aria-pressed="size === ratio"
                  @click="ratio = size"
                >
                  {{ size === '1:1' ? '原图 1:1' : size }}
                </button>
              </div>
            </div>
          </div>
        </section>

        <!-- Right: Pure White Settlement Rail -->
        <aside class="settlement-rail" aria-label="算力结算">
          <div class="settlement-scroll">
            <div class="settlement-head">
              <div class="head-row">
                <h2>批次结算</h2>
                <span class="status-badge" :class="batch.status === 'SUCCEEDED' ? 'success' : batch.pending > 0 ? 'info' : 'warning'">
                  {{ status[batch.status] || batch.status }}
                </span>
              </div>

              <div class="progress-summary">
                <div class="progress-numbers tabular-nums">
                  <strong>{{ finishedCount }} / {{ batch.total }} 已结束</strong>
                  <span>{{ batch.succeeded }} 张已交付</span>
                </div>
                <div class="segmented-meter" aria-hidden="true">
                  <span
                    v-for="item in batch.items"
                    :key="item.taskId"
                    class="meter-seg"
                    :class="itemTone(item.status)"
                  />
                </div>
              </div>
            </div>

            <!-- 3-Column Light Conservation Card (matches Proposal 1 Screen 05) -->
            <div class="conservation-card">
              <dl class="conservation-grid tabular-nums">
                <div class="con-cell">
                  <dt>已消费</dt>
                  <dd>{{ batch.consumedCredits }} 点</dd>
                </div>
                <div class="con-cell">
                  <dt>已返还</dt>
                  <dd :class="{ danger: batch.releasedCredits > 0 }">{{ batch.releasedCredits }} 点</dd>
                </div>
                <div class="con-cell">
                  <dt>仍冻结</dt>
                  <dd :class="{ info: batch.frozenCredits > 0 }">{{ batch.frozenCredits }} 点</dd>
                </div>
              </dl>
            </div>

            <p v-if="actionMessage" class="notice-banner warning" role="alert">{{ actionMessage }}</p>

            <!-- Per-Item List (.batch-items kept for test compatibility) -->
            <ol class="batch-items" aria-label="逐图进度">
              <li v-for="item in batch.items" :key="item.taskId" class="batch-item-row">
                <div class="item-top">
                  <RouterLink
                    v-if="item.assetId"
                    :to="{ name: 'work-detail', params: { assetId: item.assetId } }"
                    class="item-thumb"
                  >
                    <PrivateImage :asset-id="item.assetId" :alt="`第 ${item.index + 1} 张作品`" fit="cover" compact />
                  </RouterLink>
                  <span v-else class="item-swatch" :class="itemTone(item.status)" aria-hidden="true">
                    <PhSparkle v-if="item.status === 'RUNNING' || item.status === 'SUBMITTING' || item.status === 'DELIVERING'" :size="16" />
                    <PhClockCountdown v-else-if="item.status === 'QUEUED'" :size="16" />
                    <PhWarningCircle v-else-if="item.status === 'UNKNOWN'" :size="16" />
                    <PhXCircle v-else :size="16" />
                  </span>

                  <div class="item-meta">
                    <div class="item-title-row">
                      <span class="row-dot" :class="itemTone(item.status)" aria-hidden="true" />
                      <strong>第 {{ item.index + 1 }} 张 · {{ itemLabel(item) }}</strong>
                    </div>
                    <span class="item-status-line tabular-nums" :class="itemTone(item.status)">
                      {{ status[item.status] || item.status }} · {{ itemCostVerb(item.status) }} {{ item.costCredits }} 点
                    </span>
                    <span v-if="item.reason" class="item-reason">
                      {{ reasons[item.reason] || formatTaskFailureReason(item.reason) }}
                    </span>
                  </div>
                </div>

                <div class="item-actions">
                  <button
                    v-if="item.assetId && batch.succeeded > 1"
                    type="button"
                    class="btn btn-secondary btn-sm"
                    :aria-pressed="selected.includes(item.assetId)"
                    :disabled="selected.length >= 2 && !selected.includes(item.assetId)"
                    @click="toggleComparison(item.assetId)"
                  >
                    {{ selected.includes(item.assetId) ? '已选对比' : '对比' }}
                  </button>
                  <button
                    v-if="item.assetId"
                    type="button"
                    class="btn btn-secondary btn-sm"
                    :disabled="!!exporting"
                    @click="exportImage(item.assetId)"
                  >
                    {{ exporting === item.assetId ? '导出中…' : `导出 ${ratio} PNG` }}
                  </button>
                  <RouterLink
                    v-if="item.assetId || item.status === 'FAILED'"
                    :to="{ path: '/create', query: { sourceTaskId: item.taskId } }"
                    :class="item.status === 'FAILED' ? 'btn btn-secondary btn-sm' : 'item-link'"
                  >
                    {{ item.status === 'FAILED' ? '重新报价并重试' : '使用参数' }}
                  </RouterLink>
                  <RouterLink
                    :to="{ path: '/credits', query: { tab: 'ledger', task: item.taskId } }"
                    class="item-link muted"
                  >
                    流水
                  </RouterLink>
                </div>
              </li>
            </ol>
          </div>

          <div class="settlement-foot">
            <button
              v-if="batch.items.some((item) => item.status === 'QUEUED')"
              type="button"
              class="btn btn-secondary btn-block"
              :disabled="cancelling"
              @click="confirmCancel = true"
            >
              {{ cancelling ? '取消中…' : '取消排队项' }}
            </button>
            <RouterLink to="/library" class="board-link">
              <span>返回任务看板</span>
              <PhArrowRight :size="14" />
            </RouterLink>
          </div>
        </aside>
      </div>
    </div>

    <ConfirmModal
      :open="confirmCancel"
      title="取消批次中的排队项？"
      message="取消成功的图片会返还算力。已被模型领取的任务会继续处理。"
      confirm-label="取消排队项"
      @confirm="cancelQueued"
      @cancel="confirmCancel = false"
    />

    <Teleport to="body">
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
  padding: 28px;
  display: grid;
  gap: 14px;
  justify-items: start;
}

.proof-shell {
  display: flex;
  flex-direction: column;
  min-height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
}

/* Pure White Top Action Bar */
.proof-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 24px;
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.back-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 13.5px;
  font-weight: 550;
  color: var(--text-secondary);
  white-space: nowrap;
}

.back-link:hover {
  color: var(--text-primary);
}

.crumb-sep {
  color: var(--border-strong);
  font-size: 14px;
}

.topbar-title {
  margin: 0;
  font-size: 15.5px;
  font-weight: 700;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.batch-id-chip {
  color: var(--text-muted);
  font-size: 11.5px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  padding: 2px 7px;
  border-radius: 6px;
  white-space: nowrap;
}

.mode-tabs {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  border-radius: 10px;
  background: var(--bg-subtle);
}

.mode-tabs button {
  min-height: 32px;
  padding: 0 14px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-muted);
  font-size: 13px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.mode-tabs button:hover {
  color: var(--text-primary);
}

.mode-tabs button[aria-pressed='true'] {
  background: var(--bg-surface);
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.07);
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

/* Main Split */
.proof-layout {
  flex: 1;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 360px;
  min-height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px) - 58px);
}

/* Left Light Micro-Dot Proofing Stage */
.proof-stage {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.stage-alert {
  margin: 16px 24px 0;
}

.compare-stage {
  flex: 1;
  display: grid;
  align-content: center;
  padding: 24px clamp(16px, 2.8vw, 36px);
}

.compare-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 20px;
  max-width: 960px;
  width: 100%;
  margin: 0 auto;
}

.compare-grid.single,
.single-hero-preview {
  max-width: 520px;
  width: 100%;
  margin: 0 auto;
  grid-template-columns: 1fr;
}

.compare-figure {
  margin: 0;
  min-width: 0;
}

.compare-preview {
  position: relative;
  width: 100%;
  aspect-ratio: v-bind(cropRatio);
  border-radius: 14px;
  overflow: hidden;
  background: var(--bg-surface);
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 16px 38px rgba(24, 24, 27, 0.11), 0 2px 6px rgba(24, 24, 27, 0.05);
}

.compare-figure figcaption {
  margin-top: 9px;
  font-size: 12.5px;
  font-weight: 550;
  color: var(--text-secondary);
}

/* Crisp White Frosted A/B Stamp matching Proposal 1 Screen 05 */
.frame-stamp {
  position: absolute;
  top: 12px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border-radius: var(--radius-pill);
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(8px);
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.1);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 650;
  pointer-events: none;
}

.stamp-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #10b981;
  display: inline-block;
}

.frame-stamp.left { left: 12px; }
.frame-stamp.right { right: 12px; }

.expand-btn {
  position: absolute;
  top: 12px;
  right: 12px;
  width: 32px;
  height: 32px;
  border-radius: 9px;
  border: 1px solid rgba(24, 24, 27, 0.1);
  background: rgba(255, 255, 255, 0.92);
  color: var(--text-primary);
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.08);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color var(--transition-fast);
}

.expand-btn:hover {
  background: #ffffff;
}

/* Split Slider Compare */
.slider-compare {
  display: grid;
  place-items: center;
}

.split-frame {
  position: relative;
  width: min(100%, max(320px, calc(100dvh - 300px)));
  aspect-ratio: v-bind(cropRatio);
  border-radius: 14px;
  overflow: hidden;
  background: var(--bg-surface);
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 18px 42px rgba(24, 24, 27, 0.12);
  --at: 50%;
}

.split-frame:focus-within {
  outline: 2.5px solid var(--brand-primary);
  outline-offset: 2px;
}

.split-layer {
  position: absolute;
  inset: 0;
}

.split-layer.overlay {
  clip-path: inset(0 calc(100% - var(--at)) 0 0);
}

.split-grip {
  position: absolute;
  top: 0;
  bottom: 0;
  left: var(--at);
  width: 2px;
  background: #ffffff;
  box-shadow: 0 0 8px rgba(24, 24, 27, 0.35);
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
  box-shadow: 0 4px 16px rgba(24, 24, 27, 0.25);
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
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
}

.stage-empty-state {
  max-width: 500px;
  margin: 0 auto;
  padding: 36px 28px;
  border-radius: 16px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-sm);
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 12px;
}

.stage-empty-state h2 {
  margin: 0;
  font-size: 19px;
  font-weight: 700;
}

.empty-desc {
  margin: 0;
  font-size: 14px;
  color: var(--text-secondary);
  line-height: 1.7;
}

.empty-tone.danger { color: var(--tone-danger-text); }
.empty-tone.info { color: var(--tone-info-text); }

.failed-shortcuts {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-top: 6px;
}

/* Docked White Bottom Strip (Filmstrip + Crop Ratio Pills) */
.proof-bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  padding: 14px 24px;
  background: var(--bg-surface);
  border-top: 1px solid var(--border-subtle);
}

.filmstrip-list {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.proof-thumb {
  position: relative;
  width: 56px;
  height: 56px;
  padding: 2px;
  border-radius: 11px;
  border: 1.5px solid var(--border-default);
  background: var(--bg-surface);
  overflow: hidden;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.proof-thumb:hover {
  border-color: var(--border-strong);
}

.proof-thumb[aria-pressed='true'] {
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 1px var(--brand-primary);
}

.thumb-slot-badge {
  position: absolute;
  left: 4px;
  bottom: 4px;
  padding: 1px 5px;
  border-radius: 4px;
  background: rgba(24, 24, 27, 0.85);
  color: #ffffff;
  font-size: 10.5px;
  font-weight: 700;
}

.proof-thumb-state {
  width: 56px;
  height: 56px;
  border-radius: 11px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-sidebar);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 550;
  color: var(--text-muted);
}

.thumb-state-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-muted);
}

.thumb-state-dot.danger { background: #ef4444; }
.thumb-state-dot.info { background: #2563eb; }
.thumb-state-dot.warning { background: #d97706; }

.crop-tools {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ratio-group {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.ratio-btn {
  min-height: 32px;
  padding: 0 12px;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 600;
  transition: background-color var(--transition-fast), color var(--transition-fast), border-color var(--transition-fast);
}

.ratio-btn:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}

.ratio-btn[aria-pressed='true'] {
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  border-color: var(--brand-primary);
}

/* Right Pure White Settlement Rail */
.settlement-rail {
  background: var(--bg-surface);
  box-shadow: inset 1px 0 0 var(--border-default);
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.settlement-scroll {
  flex: 1;
  padding: 20px 22px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.settlement-head {
  display: grid;
  gap: 10px;
}

.head-row,
.progress-numbers {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.head-row h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: var(--text-primary);
}

.progress-numbers {
  font-size: 13px;
  color: var(--text-secondary);
}

.progress-numbers span {
  color: var(--tone-success-text);
  font-weight: 600;
}

.segmented-meter {
  display: flex;
  gap: 4px;
  margin: 8px 0 6px;
}

.meter-seg {
  flex: 1;
  height: 6px;
  border-radius: 999px;
  background: var(--border-default);
}

.meter-seg.success { background: #10b981; }
.meter-seg.info { background: #2563eb; }
.meter-seg.warning { background: #f59e0b; }
.meter-seg.danger { background: #ef4444; }

.batch-counts {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
}

/* Light 3-Column Conservation Card */
.conservation-card {
  border-radius: 12px;
  background: var(--bg-sidebar);
  border: 1px solid var(--border-subtle);
  padding: 14px 12px 10px;
  display: grid;
  gap: 10px;
}

.conservation-grid {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  text-align: center;
}

.con-cell {
  display: grid;
  gap: 3px;
  padding: 0 4px;
}

.con-cell + .con-cell {
  box-shadow: inset 1px 0 0 var(--border-default);
}

.con-cell dt {
  font-size: 11.5px;
  color: var(--text-muted);
}

.con-cell dd {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: var(--text-primary);
}

.con-cell dd.danger { color: var(--tone-danger-text); }
.con-cell dd.info { color: var(--tone-info-text); }

.conservation-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
  font-size: 11.5px;
  color: var(--text-muted);
}

.retry-note {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.55;
}

.batch-items {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
}

.batch-item-row {
  border-top: 1px solid var(--border-subtle);
  padding: 12px 0;
  display: grid;
  gap: 8px;
}

.item-top {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.item-thumb,
.item-swatch {
  width: 40px;
  height: 40px;
  border-radius: 9px;
  overflow: hidden;
  flex-shrink: 0;
  border: 1px solid var(--border-subtle);
}

.item-swatch {
  display: grid;
  place-items: center;
}

.item-swatch.info { background: var(--tone-info-bg); color: var(--tone-info-text); border-color: var(--tone-info-border); }
.item-swatch.warning { background: var(--tone-warning-bg); color: var(--tone-warning-text); border-color: var(--tone-warning-border); }
.item-swatch.danger { background: var(--tone-danger-bg); color: var(--tone-danger-text); border-color: var(--tone-danger-border); }
.item-swatch.neutral { background: var(--bg-subtle); color: var(--text-muted); }

.item-meta {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 2px;
}

.item-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.row-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--text-muted);
}

.row-dot.success { background: #10b981; }
.row-dot.info { background: #2563eb; }
.row-dot.warning { background: #f59e0b; }
.row-dot.danger { background: #ef4444; }

.item-meta strong {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.item-status-line {
  font-size: 12px;
  color: var(--text-secondary);
}

.item-status-line.success { color: var(--tone-success-text); }
.item-status-line.info { color: var(--tone-info-text); }
.item-status-line.warning { color: var(--tone-warning-text); }
.item-status-line.danger { color: var(--tone-danger-text); }

.item-reason {
  font-size: 12px;
  color: var(--tone-danger-text);
  line-height: 1.45;
}

.item-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
}

.item-actions .btn-sm {
  min-height: 28px;
  padding: 0 10px;
  font-size: 12px;
}

.item-actions button[aria-pressed='true'] {
  border-color: var(--brand-primary);
  background: var(--brand-primary);
  color: var(--brand-on-primary);
}

.item-link {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.item-link.muted {
  color: var(--text-muted);
  font-weight: 500;
}

.item-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

.settlement-foot {
  padding: 14px 22px 18px;
  border-top: 1px solid var(--border-subtle);
  display: grid;
  gap: 10px;
}

.board-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
}

.board-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

/* Lightbox */
.lightbox-card {
  max-width: min(820px, 92vw);
}

.lightbox-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 15px 20px;
  border-bottom: 1px solid var(--border-subtle);
}

.lightbox-head h3 {
  margin: 0;
  font-size: 16px;
}

.close-ico {
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.lightbox-body {
  padding: 18px 20px 20px;
}

@media (max-width: 980px) {
  .proof-layout {
    grid-template-columns: 1fr;
    min-height: auto;
  }

  .settlement-rail {
    box-shadow: none;
    border-top: 1px solid var(--border-default);
    padding-bottom: calc(var(--mobile-tab-height) + 12px);
  }
}

@media (max-width: 640px) {
  .proof-topbar {
    padding: 10px 14px;
  }

  .batch-id-chip {
    display: none;
  }

  .compare-grid {
    grid-template-columns: 1fr;
  }

  .proof-bottom {
    padding: 12px 14px;
  }
}
</style>
