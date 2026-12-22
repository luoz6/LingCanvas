<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError } from '@/api/http'
import { cancelBatch, downloadBatch, getBatch } from '@/api/templates'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import { useUiStore } from '@/stores/ui'
import type { BatchDetail } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { triggerBlobDownload } from '@/utils/format'
import { useMediaStore } from '@/stores/media'
import { cropPng, ratios, type CropRatio } from '@/utils/crop'

const route = useRoute()
const auth = useAuthStore()
const credits = useCreditsStore()
const ui = useUiStore()
const batch = ref<BatchDetail>()
const loading = ref(false)
const message = ref('')
const actionMessage = ref('')
const media = useMediaStore()
const ratio = ref<CropRatio>('1:1')
const cropRatio = computed(() => ratio.value.replace(':',' / '))
const exporting = ref('')
const selected = ref<string[]>([])
const confirmCancel = ref(false)
const cancelling = ref(false)
const downloading = ref(false)
const retryAfter = ref(0)
const comparison = computed(() => selected.value.flatMap(id =>
  batch.value?.items.filter(item => item.assetId === id) ?? []
))
const status: Record<string, string> = {
  QUEUED: '排队中', SUBMITTING: '提交中', RUNNING: '生成中', DELIVERING: '交付中',
  UNKNOWN: '核对中', VERIFYING: '核对中', SUCCEEDED: '已完成', PARTIAL: '部分成功', FAILED: '失败', CANCELLED: '已取消'
}
const reasons: Record<string, string> = {
  QUEUE_TIMEOUT: '排队超时', PROVIDER_REJECTED: '渠道拒绝受理', PROVIDER_FAILED: '渠道生成失败',
  PROVIDER_CANCELLED: '渠道取消了任务', GENERATION_FAILED: '本地生成失败', DELIVERY_FAILED: '图片交付失败',
  VERIFICATION_TIMEOUT: '结果核对超时', UNKNOWN_FAILURE: '生成失败，原因待确认'
}
const styleLabels: Record<string, string> = {
  warm: '暖调木桌', daylight: '自然侧光', minimal: '纯色极简',
  studio: '柔光棚拍', editorial: '杂志构图', contrast: '明暗对比',
  watercolor: '透明水彩', ink: '墨线速写', gouache: '哑光水粉',
  collage: '剪纸拼贴', pastel: '柔和粉彩', poster: '复古海报'
}
const pollBackoff = [2000, 3000, 5000]
let request: AbortController | undefined
let timer: number | undefined
let interval = 0
let cancelRequest: AbortController | undefined
let archiveRequest: AbortController | undefined
let retryTimer: number | undefined

function applyBatch(result: BatchDetail, cancelled = false): void {
  const previous = batch.value
  batch.value = result
  if (cancelled || !previous || result.frozenCredits !== previous.frozenCredits
      || result.consumedCredits !== previous.consumedCredits || result.releasedCredits !== previous.releasedCredits) {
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
      message.value = error instanceof ApiError && error.status === 404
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
  const current = new AbortController()
  cancelRequest = current
  confirmCancel.value = false
  cancelling.value = true
  actionMessage.value = ''
  try {
    const result = await cancelBatch(batch.value.batchId, current.signal)
    if (current.signal.aborted) return
    applyBatch(result, true)
  } catch (error) {
    if (!current.signal.aborted) actionMessage.value = formatApiErrorMessage(error, '暂时无法确认取消结果。')
  } finally {
    if (!current.signal.aborted) {
      cancelling.value = false
      if (batch.value?.pending) void load()
    }
  }
}

async function downloadArchive(): Promise<void> {
  if (!batch.value || downloading.value || retryAfter.value) return
  const id = batch.value.batchId
  const current = new AbortController()
  archiveRequest = current
  downloading.value = true
  actionMessage.value = ''
  try {
    const blob = await downloadBatch(id, current.signal)
    if (!current.signal.aborted) triggerBlobDownload(blob, `lingcanvas-${id}.zip`)
  } catch (error) {
    if (current.signal.aborted) return
    if (error instanceof ApiError && error.status === 429) {
      const seconds = Number(error.retryAfter)
      const duration = Number.isFinite(seconds) && seconds > 0 ? seconds : 5
      retryAfter.value = duration
      retryTimer = window.setTimeout(() => { retryAfter.value = 0 }, duration * 1000)
      actionMessage.value = `下载繁忙。请在 ${duration} 秒后重试下载。`
    } else {
      actionMessage.value = error instanceof ApiError && error.status === 401
        ? '登录已失效。请重新登录后下载。'
        : formatApiErrorMessage(error, 'ZIP 下载未完成，请重试下载。')
    }
  } finally {
    if (!current.signal.aborted) downloading.value = false
  }
}

function toggleComparison(assetId: string): void {
  if (selected.value.includes(assetId)) selected.value = selected.value.filter(id => id !== assetId)
  else if (selected.value.length < 2) selected.value = [...selected.value, assetId]
}

async function exportImage(assetId: string) {
  const current = batch.value
  const format = ratio.value
  if (!current || exporting.value) return
  exporting.value = assetId
  try {
    const source = await media.ensureLoaded(assetId)
    if (!source) throw new Error()
    const file = await cropPng(source, format)
    if (exporting.value === assetId && batch.value?.batchId === current.batchId) {
      triggerBlobDownload(file, `lingcanvas-${assetId}-${format.replace(':','x')}.png`)
    }
  } catch {
    if (exporting.value === assetId) ui.pushToast('裁切导出失败，请重试或下载原图。', 'warning')
  } finally {
    if (exporting.value === assetId) exporting.value = ''
  }
}

watch([() => route.params.batchId, () => auth.session], () => {
  exporting.value = ''
  ratio.value = '1:1'
  stopActions()
  batch.value = undefined
  message.value = ''
  interval = 0
  void load()
}, { flush: 'sync' })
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
  <main class="page-container">
    <RouterLink :to="{ path: '/library', query: { tab: 'batches' } }">返回创作批次</RouterLink>
    <h1 class="page-title batch-title">批次进度</h1>
    <div v-if="!auth.isLoggedIn" class="panel batch-panel">
      <button class="btn btn-primary" @click="ui.openLoginModal('登录后查看批次进度。')">登录后查看</button>
    </div>
    <p v-else-if="loading && !batch" role="status">正在加载批次…</p>
    <div v-if="message" class="notice-banner danger batch-panel" role="alert">
      <span>{{ message }}</span>
      <button class="btn btn-secondary btn-sm" @click="load">重新查询</button>
    </div>
    <template v-if="batch">
      <section class="panel batch-panel" aria-label="算力结算">
        <h2>{{ status[batch.status] }} · {{ batch.total - batch.pending }} / {{ batch.total }} 张</h2>
        <progress :value="batch.total - batch.pending" :max="batch.total" aria-label="已完成图片数量"></progress>
        <p class="batch-counts">{{ batch.succeeded }} 成功 · {{ batch.failed }} 失败 · {{ batch.cancelled }} 取消 · {{ batch.pending }} 待完成</p>
        <dl class="credits-summary">
          <div><dt>初始冻结</dt><dd>{{ batch.totalCredits }} 点</dd></div>
          <div><dt>仍冻结</dt><dd>{{ batch.frozenCredits }} 点</dd></div>
          <div><dt>已消费</dt><dd>{{ batch.consumedCredits }} 点</dd></div>
          <div><dt>已返还</dt><dd>{{ batch.releasedCredits }} 点</dd></div>
        </dl>
        <div class="batch-actions">
          <button v-if="batch.items.some(item => item.status === 'QUEUED')" class="btn btn-secondary"
            :disabled="cancelling" @click="confirmCancel = true">{{ cancelling ? '取消中…' : '取消排队项' }}</button>
          <button v-if="batch.pending === 0 && batch.succeeded > 0" class="btn btn-primary"
            :disabled="downloading || retryAfter > 0" @click="downloadArchive">{{ downloading ? '下载中…' : '下载 ZIP' }}</button>
        </div>
        <p v-if="actionMessage" class="notice-banner warning" role="alert">{{ actionMessage }}</p>
      </section>
      <div v-if="batch.succeeded" class="crop-tools" role="group" aria-label="导出比例">
        <strong>导出比例</strong>
        <button v-for="size in ratios" :key="size" class="btn btn-sm" type="button"
          :class="size === ratio ? 'btn-primary' : 'btn-secondary'" :aria-pressed="size === ratio"
          @click="ratio = size">{{ size }}</button>
        <small>居中裁切，仅影响预览和单张导出。ZIP 保留原图。</small>
      </div>
      <section v-if="comparison.length" class="batch-panel panel" aria-label="作品对比">
        <h2>作品对比（{{ comparison.length }}/2）</h2>
        <div class="compare-grid">
          <figure v-for="item in comparison" :key="item.taskId">
            <div class="compare-preview">
              <PrivateImage :asset-id="item.assetId!" :alt="`第 ${item.index + 1} 张`" fit="cover" />
            </div>
            <figcaption>第 {{ item.index + 1 }} 张 · {{ item.styleLabel ?? styleLabels[item.style] ?? item.style }}</figcaption>
          </figure>
        </div>
      </section>
      <p v-if="batch.succeeded > 1" class="compare-hint">选择最多两张作品进行对比。</p>
      <p v-if="batch.failed" class="compare-hint">可单独重试失败的图片。确认最新报价后会创建新任务，已成功的作品不受影响。</p>
      <ol class="batch-items" aria-label="逐图进度">
        <li v-for="item in batch.items" :key="item.taskId" class="panel">
          <RouterLink v-if="item.assetId" :to="{ name: 'work-detail', params: { assetId: item.assetId } }" class="batch-preview">
            <PrivateImage :asset-id="item.assetId" :alt="`第 ${item.index + 1} 张作品`" fit="cover" compact />
          </RouterLink>
          <strong>第 {{ item.index + 1 }} 张</strong>
          <span>{{ item.styleLabel ?? styleLabels[item.style] ?? item.style }}</span>
          <span>{{ status[item.status] }} · {{ item.costCredits }} 点</span>
          <span v-if="item.reason">{{ reasons[item.reason] }}</span>
          <button v-if="item.assetId && batch.succeeded > 1" class="btn btn-secondary btn-sm"
            :aria-pressed="selected.includes(item.assetId)"
            :disabled="selected.length >= 2 && !selected.includes(item.assetId)"
            @click="toggleComparison(item.assetId)">对比</button>
          <button v-if="item.assetId" type="button" class="btn btn-secondary btn-sm"
            :disabled="!!exporting" @click="exportImage(item.assetId)">
            {{ exporting === item.assetId ? '正在导出…' : '导出 ' + ratio + ' PNG' }}
          </button>
          <RouterLink v-if="item.assetId || item.status === 'FAILED'" :to="{ path: '/create', query: { sourceTaskId: item.taskId } }">{{ item.status === 'FAILED' ? '重新报价并重试' : '使用参数' }}</RouterLink>
          <RouterLink :to="{ path:'/credits', query:{ tab:'ledger', task:item.taskId } }">查看流水</RouterLink>
        </li>
      </ol>
      <ConfirmModal :open="confirmCancel" title="取消批次中的排队项？" message="取消成功的图片会返还算力。已领取的任务会继续处理。"
        confirm-label="取消排队项" @confirm="cancelQueued" @cancel="confirmCancel = false" />
    </template>
  </main>
</template>

<style scoped>
.batch-title { margin-block: 14px; }
.batch-panel { padding: clamp(14px, 3vw, 24px); margin-block: 12px; }
.batch-panel h2 { margin: 0 0 10px; font-size: 1.125rem; }
progress { display: block; width: 100%; accent-color: var(--color-primary, #5141c7); }
.credits-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(100px, 1fr)); gap: 12px; margin: 18px 0 0; }
.credits-summary dt { color: var(--text-muted); }
.credits-summary dd { margin: 4px 0 0; font-size: 1.2rem; font-weight: 650; font-variant-numeric: tabular-nums; }
.batch-actions { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 14px; }
.batch-counts { color: var(--text-secondary); font-variant-numeric: tabular-nums; }
.batch-items { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: 12px; list-style: none; padding: 0; }
.batch-items li { display: grid; align-content: start; justify-items: start; gap: 8px; padding: 12px; }
.crop-tools { display:flex; flex-wrap:wrap; align-items:center; gap:8px; margin-block:16px; }
.crop-tools small { color:var(--text-secondary); }
.batch-preview,.compare-preview { width:100%; aspect-ratio:v-bind(cropRatio); overflow:hidden; border-radius:var(--radius-md); }
.batch-preview { max-width:440px; justify-self:center; }
.compare-hint { color: var(--text-secondary); }
.compare-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.batch-items a:not(.batch-preview) { font-size:14px; font-weight:600; color:var(--brand-primary); }
.batch-items button[aria-pressed="true"] { border-color: var(--brand-primary); color: var(--brand-primary); }
figure { margin: 0; min-width: 0; }
figcaption { margin-top: 8px; color: var(--text-secondary); }
@media (max-width: 640px) { .compare-grid { grid-template-columns: 1fr; } }
</style>
