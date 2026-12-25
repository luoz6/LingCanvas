<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PhArrowsClockwise } from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import {
  fetchReview, fetchReviewImage, fetchReviewQueue, submitReview,
  type ReviewAction, type ReviewDetail, type ReviewInput, type ReviewItem, type ReviewKind
} from '@/api/ops'
import ConfirmModal from '@/components/ConfirmModal.vue'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { createIdempotencyKey, formatLocalDateTime } from '@/utils/format'
import { formatApiErrorMessage } from '@/utils/errorMap'

const auth = useAuthStore()
const ui = useUiStore()
const kind = ref<ReviewKind>('ASSET')
const status = ref('PENDING')
const items = ref<ReviewItem[]>([])
const cursor = ref<string | null>(null)
const selected = ref('')
const detail = ref<ReviewDetail | null>(null)
const imageUrl = ref('')
const queueLoading = ref(false)
const detailLoading = ref(false)
const forbidden = ref(false)
const queueError = ref('')
const detailError = ref('')
const pictureError = ref('')
const notice = ref('')
const actionError = ref('')
const dialog = ref<ReviewAction | null>(null)
const reason = ref('')
const publicReason = ref('')
const sending = ref(false)
const pending = ref<{ kind: ReviewKind; id: string; key: string; input: ReviewInput } | null>(null)
let queueRequest: AbortController | undefined
let detailRequest: AbortController | undefined
let actionRequest: AbortController | undefined

const labels: Record<string, string> = {
  PENDING: '待审核', APPROVED: '已通过', LIVE: '已上架', REJECTED: '已驳回',
  BLOCKED: '已封禁', HIDDEN: '已隐藏', UNBLOCKED: '已解除封禁', RESUBMITTED: '已申请复核'
}
const actionLabels: Record<ReviewAction, string> = {
  APPROVE: '批准', REJECT: '驳回', BLOCK: '封禁下架', UNBLOCK: '解除封禁'
}
const statuses = computed(() => kind.value === 'ASSET'
  ? ['PENDING', 'APPROVED', 'REJECTED', 'BLOCKED']
  : ['PENDING', 'LIVE', 'REJECTED', 'BLOCKED', 'HIDDEN'])
const actions = computed<ReviewAction[]>(() => {
  const item = detail.value?.item
  if (!item || !detail.value?.writesEnabled || pending.value) return []
  if (item.status === 'BLOCKED') return ['UNBLOCK']
  return item.status === 'PENDING' ? ['APPROVE', 'REJECT', 'BLOCK'] : ['BLOCK']
})
const needsPublicReason = computed(() => dialog.value === 'REJECT' || dialog.value === 'BLOCK')
const dialogMessage = computed(() => {
  if (pending.value) return '上次提交的结果尚待核对，可按原请求重试。'
  if (dialog.value === 'BLOCK') return kind.value === 'ASSET'
    ? '封禁会立即撤回原图分享，并下架关联的社区帖子。'
    : '封禁会下架该帖子并关闭同款授权。'
  if (dialog.value === 'UNBLOCK') return kind.value === 'ASSET'
    ? '解除封禁后，图片保持私有并回到待审核。'
    : '解除封禁后，帖子回到待审核，同款授权保持关闭。'
  return `确认处理修订 ${detail.value?.item.version ?? ''}？`
})

function releaseImage(): void {
  if (imageUrl.value) URL.revokeObjectURL(imageUrl.value)
  imageUrl.value = ''
}

function clearDetail(): void {
  detailRequest?.abort()
  detailRequest = undefined
  selected.value = ''
  detail.value = null
  detailLoading.value = false
  detailError.value = ''
  pictureError.value = ''
  releaseImage()
}

function clearQueue(): void {
  queueRequest?.abort()
  queueRequest = undefined
  items.value = []
  cursor.value = null
  queueLoading.value = false
  queueError.value = ''
  clearDetail()
}

function denied(error: unknown): boolean {
  if (!(error instanceof ApiError) || error.status !== 403) return false
  clearQueue()
  pending.value = null
  dialog.value = null
  forbidden.value = true
  return true
}

async function loadQueue(append = false): Promise<void> {
  if (!auth.session || queueLoading.value || (append && !cursor.value)) return
  const current = new AbortController()
  queueRequest = current
  queueLoading.value = true
  queueError.value = ''
  try {
    const result = await fetchReviewQueue(kind.value, status.value, append ? cursor.value : null, current.signal)
    if (queueRequest !== current) return
    const known = new Set(append ? items.value.map(item => item.id) : [])
    items.value = [...(append ? items.value : []), ...result.items.filter(item => !known.has(item.id))]
    cursor.value = result.nextCursor
    forbidden.value = false
  } catch (error) {
    if (queueRequest === current && !denied(error)) queueError.value = formatApiErrorMessage(error, '无法读取审核列表。')
  } finally {
    if (queueRequest === current) {
      queueRequest = undefined
      queueLoading.value = false
    }
  }
}

async function openReview(id: string): Promise<void> {
  if (!auth.session || sending.value) return
  const currentKind = kind.value
  clearDetail()
  selected.value = id
  const current = new AbortController()
  detailRequest = current
  detailLoading.value = true
  try {
    const loaded = await fetchReview(currentKind, id, current.signal)
    if (detailRequest !== current) return
    detail.value = loaded
    detailLoading.value = false
    if (!loaded.canPreview) return
    try {
      const blob = await fetchReviewImage(currentKind, id, loaded.item.version, current.signal)
      if (detailRequest === current) imageUrl.value = URL.createObjectURL(blob)
    } catch (error) {
      if (detailRequest !== current || denied(error)) return
      if (error instanceof ApiError && error.status === 409) {
        detail.value = null
        detailError.value = '审核版本已更新，请重新读取。'
      } else {
        pictureError.value = formatApiErrorMessage(error, '图片暂时无法加载。')
      }
    }
  } catch (error) {
    if (detailRequest === current && !denied(error)) detailError.value = formatApiErrorMessage(error, '无法读取审核详情。')
  } finally {
    if (detailRequest === current) {
      detailRequest = undefined
      detailLoading.value = false
    }
  }
}

function selectKind(value: ReviewKind): void {
  if (kind.value === value || sending.value) return
  status.value = 'PENDING'
  kind.value = value
}

function refreshSelection(): void {
  void loadQueue()
  if (selected.value) void openReview(selected.value)
}

function startAction(action: ReviewAction): void {
  reason.value = ''
  publicReason.value = ''
  actionError.value = ''
  notice.value = ''
  dialog.value = action
}

function closeAction(): void {
  if (!sending.value) dialog.value = null
}

async function confirmAction(): Promise<void> {
  if (sending.value || !auth.session) return
  if (!pending.value) {
    const item = detail.value?.item
    if (!item || !dialog.value || !actions.value.includes(dialog.value)) return
    const note = reason.value.trim(), publicNote = publicReason.value.trim()
    if (note.length < 2 || note.length > 200 || (needsPublicReason.value && !publicNote) || publicNote.length > 500) {
      actionError.value = '内部理由须为 2 至 200 字，驳回和封禁须填写公开理由。'
      return
    }
    pending.value = {
      kind: kind.value, id: item.id, key: createIdempotencyKey('REVIEW'),
      input: { version: item.version, action: dialog.value, reason: note, publicReason: publicNote }
    }
  }
  const snapshot = pending.value
  const current = new AbortController()
  actionRequest = current
  sending.value = true
  actionError.value = ''
  notice.value = ''
  let refresh = false
  try {
    const result = await submitReview(snapshot.kind, snapshot.id, snapshot.key, snapshot.input, current.signal)
    if (actionRequest !== current) return
    pending.value = null
    dialog.value = null
    notice.value = `${labels[result.status] || result.status}，修订 ${result.version}。`
    refresh = true
  } catch (error) {
    if (actionRequest !== current || denied(error)) return
    if (error instanceof ApiError && [400, 404, 409].includes(error.status)) {
      pending.value = null
      dialog.value = null
      notice.value = formatApiErrorMessage(error, '请核对最新修订。')
      refresh = true
    } else {
      actionError.value = formatApiErrorMessage(error, '暂时无法确认结果，可按原请求重试。')
    }
  } finally {
    if (actionRequest === current) {
      actionRequest = undefined
      sending.value = false
      if (refresh) {
        void loadQueue()
        if (kind.value === snapshot.kind && selected.value === snapshot.id) void openReview(snapshot.id)
      }
    }
  }
}

function resetSession(): void {
  clearQueue()
  actionRequest?.abort()
  actionRequest = undefined
  pending.value = null
  dialog.value = null
  sending.value = false
  forbidden.value = false
  notice.value = ''
  actionError.value = ''
  reason.value = ''
  publicReason.value = ''
}

onMounted(() => {
  watch(() => auth.session, () => {
    resetSession()
    void loadQueue()
  }, { immediate: true, flush: 'sync' })
  watch([kind, status], () => {
    clearQueue()
    void loadQueue()
  })
})
onBeforeUnmount(resetSession)
</script>

<template>
  <main class="page-container reviews-page">
    <header class="page-header">
      <h1 class="page-title">内容审核</h1>
    </header>
    <section v-if="!auth.isLoggedIn || forbidden" class="panel review-state">
      <h2>{{ forbidden ? '当前账号没有审核权限' : '登录后查看审核队列' }}</h2>
      <button v-if="!auth.isLoggedIn" class="btn btn-primary" @click="ui.openLoginModal('登录后查看审核队列。')">登录</button>
      <button v-else class="btn btn-secondary" @click="loadQueue()">重新检查权限</button>
    </section>
    <template v-else>
      <div v-if="pending && !dialog" class="notice-banner warning review-notice">
        <span>有一笔审核操作待核对</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="dialog = pending.input.action">按原请求重试</button>
      </div>
      <p v-if="notice" role="status" class="notice-banner info review-notice">{{ notice }}</p>
      <div class="review-layout">
        <section aria-label="审核队列" class="panel queue">
          <div class="queue-tabs" aria-label="审核类型">
            <button v-for="choice in (['ASSET', 'POST'] as const)" :key="choice" type="button" class="btn btn-sm"
              :class="kind === choice ? 'btn-primary' : 'btn-secondary'" :aria-pressed="kind === choice"
              :disabled="sending" @click="selectKind(choice)">{{ choice === 'ASSET' ? '图片' : '社区帖子' }}</button>
          </div>
          <div class="queue-filter">
            <label for="review-status">状态</label>
            <StudioSelect
              id="review-status"
              v-model="status"
              :options="statuses.map((option): StudioSelectOption => ({ value: option, label: labels[option] ?? option }))"
              :disabled="sending"
              size="sm"
              aria-label="审核状态"
            />
            <button type="button" class="btn btn-secondary btn-sm" :disabled="queueLoading || sending" aria-label="刷新队列"
              @click="refreshSelection"><PhArrowsClockwise :size="16" aria-hidden="true" /></button>
          </div>
          <p v-if="queueError" role="alert" class="queue-message">{{ queueError }}</p>
          <p v-else-if="queueLoading && !items.length" role="status" class="queue-message">正在读取审核队列…</p>
          <p v-else-if="!items.length" class="queue-message">当前没有{{ labels[status] }}记录</p>
          <ul v-if="items.length" class="queue-list">
            <li v-for="item in items" :key="item.id">
              <button type="button" :aria-pressed="selected === item.id" :disabled="sending"
                class="queue-item" @click="openReview(item.id)">
                <strong>{{ item.title || `作品 ${item.id}` }}</strong>
                <span>{{ formatLocalDateTime(item.submittedAt) }} · 修订 {{ item.version }}</span>
              </button>
            </li>
          </ul>
          <button v-if="cursor" type="button" class="btn btn-secondary btn-sm load-more"
            :disabled="queueLoading || sending" @click="loadQueue(true)">加载更多</button>
        </section>
        <section class="panel detail-panel" aria-label="审核详情">
          <div v-if="detailLoading" role="status" class="review-state">正在读取审核详情…</div>
          <div v-else-if="detailError" class="review-state" role="alert">
            <p>{{ detailError }}</p><button class="btn btn-secondary" @click="openReview(selected)">重新读取</button>
          </div>
          <p v-else-if="!detail" class="review-state">选择一条记录查看审核资料</p>
          <template v-else>
            <div class="detail-head">
              <div><h2>{{ detail.item.title || `作品 ${detail.item.id}` }}</h2>
                <span class="detail-version">修订 {{ detail.item.version }}</span></div>
              <span class="status-badge neutral">{{ labels[detail.item.status] }}</span>
            </div>
            <div v-if="detail.canPreview" class="review-preview">
              <img v-if="imageUrl" :src="imageUrl" alt="受限审核预览" />
              <div v-else-if="pictureError" class="review-state">
                <p>{{ pictureError }}</p><button class="btn btn-secondary btn-sm" @click="openReview(selected)">重新读取</button>
              </div>
              <p v-else role="status">正在读取预览…</p>
            </div>
            <p v-else class="detail-version">当前修订的图片不可预览</p>
            <p v-if="detail.publicReason" class="notice-banner info review-notice">{{ detail.publicReason }}</p>
            <dl v-if="kind === 'POST'" class="proposed">
              <div><dt>分类</dt><dd>{{ detail.category === 'PRODUCT' ? '商品场景' : '灵感插画' }}</dd></div>
              <div v-if="detail.tags.length"><dt>标签</dt><dd>{{ detail.tags.join('、') }}</dd></div>
              <div v-if="detail.recipe"><dt>拟公开的创作描述</dt><dd>{{ detail.recipe.prompt }}</dd></div>
            </dl>
            <p v-if="!detail.writesEnabled" class="detail-version">当前为只读审核模式</p>
            <div v-if="actions.length" class="decision-actions">
              <button v-for="action in actions" :key="action" type="button"
                class="btn btn-sm" :class="action === 'APPROVE' ? 'btn-primary' : 'btn-secondary'"
                :disabled="(action === 'APPROVE' || action === 'REJECT') && !imageUrl"
                @click="startAction(action)">{{ actionLabels[action] }}</button>
            </div>
            <div v-if="detail.history.length" class="review-history">
              <h3>审核历史</h3>
              <ol>
                <li v-for="entry in detail.history" :key="entry.version">
                  <strong>{{ labels[entry.decision] || entry.decision }}</strong>
                  <time :datetime="entry.at">{{ formatLocalDateTime(entry.at) }} · 修订 {{ entry.version }}</time>
                  <p>{{ entry.reason }}</p>
                  <p v-if="entry.publicReason">公开理由：{{ entry.publicReason }}</p>
                </li>
              </ol>
              <p v-if="detail.historyTruncated" class="detail-version">显示最近 50 条审核记录</p>
            </div>
          </template>
        </section>
      </div>
    </template>
    <ConfirmModal :open="!!dialog" :title="dialog ? actionLabels[dialog] : '确认审核'" :message="dialogMessage"
      :confirm-label="pending ? '按原请求重试' : '确认提交'" :danger="dialog === 'BLOCK'" :loading="sending"
      @cancel="closeAction" @confirm="confirmAction">
      <div v-if="!pending" class="decision-fields">
        <label>内部理由<textarea v-model="reason" rows="3" maxlength="200" /></label>
        <label v-if="needsPublicReason">公开理由<textarea v-model="publicReason" rows="3" maxlength="500" /></label>
      </div>
      <p v-if="actionError" class="notice-banner warning" role="alert">{{ actionError }}</p>
    </ConfirmModal>
  </main>
</template>

<style scoped>
.reviews-page { max-width: 1180px; }
.review-layout { display: grid; grid-template-columns: minmax(240px, 310px) minmax(0, 1fr); align-items: start; gap: 1rem; }
.review-state { display: grid; justify-items: center; gap: 0.85rem; padding: 2rem 1rem; text-align: center; }
.review-state h2 { font-size: 1.1rem; margin: 0; }
.queue { padding: 1rem; }
.queue-tabs, .queue-filter, .decision-actions { display: flex; align-items: center; gap: 0.5rem; }
.queue-filter { margin: 0.75rem 0; color: var(--text-secondary); font-size: 0.85rem; }
.queue-filter > :deep(.studio-select) { flex: 1; min-width: 0; }
.queue-list, .review-history ol { list-style: none; padding: 0; margin: 0; }
.queue-item { width: 100%; text-align: left; padding: 0.65rem 0.5rem; border: 1px solid transparent; border-radius: var(--radius-sm); background: var(--bg-surface); color: var(--text-primary); cursor: pointer; }
.queue-item[aria-pressed="true"] { background: var(--brand-soft); border-color: var(--brand-soft-border); }
.queue-item strong, .queue-item span { display: block; overflow-wrap: anywhere; }
.queue-item span, .detail-version, .queue-message, .review-history time { font-size: 0.8rem; color: var(--text-secondary); }
.load-more { margin-top: 0.75rem; }
.detail-panel { padding: 1rem 1.25rem; }
.detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 0.75rem; }
.detail-head h2 { font-size: 1.15rem; margin: 0; overflow-wrap: anywhere; }
.detail-head .status-badge { flex: none; }
.review-preview { display: grid; place-items: center; margin-top: 0.85rem; min-height: 12rem; border-radius: var(--radius-md); background: var(--bg-subtle); }
.review-preview img { display: block; max-width: 100%; max-height: 62dvh; object-fit: contain; }
.review-notice { margin: 0.75rem 0; }
.proposed { display: grid; gap: 0.5rem; margin: 0.85rem 0; }
.proposed dt { font-size: 0.8rem; color: var(--text-secondary); }
.proposed dd { margin: 0.2rem 0 0; overflow-wrap: anywhere; }
.decision-actions { flex-wrap: wrap; margin-top: 1rem; }
.decision-fields { display: grid; gap: 0.5rem; }
.decision-fields label { display: grid; gap: 0.25rem; font-size: 0.85rem; }
.decision-fields textarea { font: inherit; border: 1px solid var(--border-strong); border-radius: var(--radius-sm); padding: 0.5rem; resize: vertical; }
.review-history { margin-top: 1rem; border-top: 1px solid var(--border-subtle); }
.review-history h3 { margin: 0.85rem 0 0; font-size: 1rem; }
.review-history li { padding: 0.6rem 0; }
.review-history li + li { border-top: 1px solid var(--border-subtle); }
.review-history time { margin-left: 0.5rem; }
.review-history p { margin: 0.25rem 0 0; overflow-wrap: anywhere; }
@media (max-width: 680px) {
  .review-layout { grid-template-columns: minmax(0, 1fr); }
  .queue-list { max-height: 14rem; overflow: auto; }
}
</style>
