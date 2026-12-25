<script setup lang="ts">
import { nextTick, onScopeDispose, ref, watch } from 'vue'
import { ApiError } from '@/api/http'
import { changeDiscrepancy, getDiscrepancy, listDiscrepancies, type CaseAction,
  type CaseDetail, type Discrepancy } from '@/api/reconciliation'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { createIdempotencyKey, formatLocalDateTime } from '@/utils/format'

const kinds: Record<string, string> = {
  PAID_NO_GRANT: '已付未到账', PAYMENT_MISMATCH: '支付差异', TASK_LEDGER: '任务结算差异',
  FROZEN_OVERDUE: '冻结超期', COST_UNKNOWN: '渠道成本待核对', OUTBOX_FAILED: 'Outbox 异常'
}
const statuses = { OPEN: '待核对', CHECKING: '核对中', RESOLVED: '已关闭', MANUAL: '人工处理' }
const kindOptions: StudioSelectOption[] = [
  { value: '', label: '全部' },
  ...Object.entries(kinds).map(([value, label]) => ({ value, label }))
]
const statusOptions: StudioSelectOption[] = [
  { value: '', label: '全部' },
  ...Object.entries(statuses).map(([value, label]) => ({ value, label }))
]
const sources: Record<string, string> = {
  ORDER: '订单', PAY: '支付', CAMPAIGN: '营销', CREATION: '创作', TASK: '任务', ATTEMPT: '尝试'
}
const facts: Record<string, string> = {
  orderStatus: '订单状态', paymentStatus: '支付状态', orderAmountFen: '订单金额（分）',
  paymentAmountFen: '支付金额（分）', fulfillmentStatus: '履约状态', expectedCredits: '应计点数',
  grantedCredits: '已到账点数', taskStatus: '任务状态', frozenCredits: '冻结点数',
  consumedCredits: '扣除点数', releasedCredits: '返还点数', leaseUntil: '租约截止',
  taskId: '任务编号', providerId: '渠道编号', estimatedMicros: '预计成本（微元）',
  costStatus: '成本状态', authorizedAt: '授权时间', eventState: '消息状态', topic: '主题',
  businessId: '消息业务编号', attempts: '尝试次数', nextSendAt: '下次发送', sourceRecord: '来源记录',
  checkResult: '核对结果'
}
const results: Record<string, string> = {
  CONSISTENT: '证据一致', DIFFERENCE: '发现差异', SOURCE_UNAVAILABLE: '依赖暂不可用',
  RECONCILIATION_RECHECK: '提交复查', RECONCILIATION_ESCALATE: '转人工处理'
}
const date = (value: string | null) => value ? formatLocalDateTime(value) : '—'
const today = new Date(Date.now() + 28_800_000).toISOString().slice(0, 10)
const auth = useAuthStore()
const ui = useUiStore()
const start = ref(today), end = ref(today), kind = ref(''), caseStatus = ref('')
const items = ref<Discrepancy[]>([]), cursor = ref<string | null>(null)
const detail = ref<CaseDetail | null>(null)
const detailHeading = ref<HTMLElement>()
const loading = ref(false), reading = ref(false), sending = ref(false), denied = ref(false)
const writesEnabled = ref(false)
const rechecksEnabled = ref(false)
const error = ref(''), commandError = ref(''), notice = ref('')
const action = ref<{ id: string; version: number; kind: CaseAction } | null>(null), reason = ref('')
const pending = ref<{ id: string; action: CaseAction; key: string; version: number; reason: string } | null>(null)
let listRequest: AbortController | undefined
let detailRequest: AbortController | undefined
let commandRequest: AbortController | undefined
let criteria: Record<string, string> = {}

function reset(): void {
  listRequest?.abort()
  detailRequest?.abort()
  commandRequest?.abort()
  items.value = []
  cursor.value = null
  detail.value = null
  action.value = pending.value = null
  loading.value = reading.value = sending.value = writesEnabled.value = denied.value = false
  rechecksEnabled.value = false
  error.value = commandError.value = notice.value = reason.value = ''
}

function fail(cause: unknown, fallback: string): string {
  if (cause instanceof ApiError && cause.status === 403) {
    reset()
    denied.value = true
    return ''
  }
  return formatApiErrorMessage(cause, fallback)
}

async function load(append = false): Promise<void> {
  if (!auth.session) return
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  denied.value = false
  loading.value = true
  error.value = ''
  try {
    const page = await listDiscrepancies(criteria, append ? cursor.value : null, request.signal)
    if (request.signal.aborted) return
    items.value = append ? [...items.value, ...page.items] : page.items
    cursor.value = page.nextCursor
    writesEnabled.value = page.writesEnabled
    rechecksEnabled.value = page.rechecksEnabled ?? false
  } catch (cause) {
    if (!request.signal.aborted) error.value = fail(cause, '暂时无法查询对账差异。')
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

function search(): void {
  const from = Date.parse(`${start.value}T00:00:00+08:00`)
  const to = Date.parse(`${end.value}T00:00:00+08:00`) + 86_400_000
  if (!Number.isFinite(from) || !Number.isFinite(to) || to <= from || to - from > 31 * 86_400_000) {
    error.value = '请选择不超过 31 天的有效时间段。'
    return
  }
  criteria = { from: new Date(from).toISOString(), to: new Date(to).toISOString() }
  if (kind.value) criteria.kind = kind.value
  if (caseStatus.value) criteria.status = caseStatus.value
  items.value = []
  cursor.value = null
  void load()
}

async function open(id: string, focus = true): Promise<void> {
  if (pending.value && (focus || pending.value.id !== id)) return
  action.value = null
  reason.value = ''
  if (detail.value?.item.id !== id) {
    detail.value = null
    notice.value = commandError.value = ''
  }
  detailRequest?.abort()
  const request = new AbortController()
  detailRequest = request
  reading.value = true
  error.value = ''
  try {
    const found = await getDiscrepancy(id, request.signal)
    if (request.signal.aborted) return
    detail.value = found
    items.value = items.value.map(item => item.id === id ? found.item : item)
    if (focus) {
      await nextTick()
      detailHeading.value?.focus()
    }
  } catch (cause) {
    if (!request.signal.aborted) error.value = fail(cause, '暂时无法读取差异详情。')
  } finally {
    if (!request.signal.aborted) reading.value = false
  }
}

function begin(next: CaseAction): void {
  if (reading.value || sending.value || !detail.value) return
  const { id, version } = detail.value.item
  action.value = { id, version, kind: next }
  reason.value = commandError.value = notice.value = ''
}

async function submit(): Promise<void> {
  const selected = action.value
  if (!selected || reading.value || sending.value || detail.value?.item.id !== selected.id) return
  const note = reason.value.trim()
  if (!pending.value && (note.length < 2 || note.length > 200)) {
    commandError.value = '请填写 2 至 200 字的处理原因。'
    return
  }
  const attempt = pending.value ?? { id: selected.id, action: selected.kind, reason: note,
    key: createIdempotencyKey('OPS'), version: selected.version }
  pending.value = attempt
  const request = new AbortController()
  commandRequest = request
  sending.value = true
  commandError.value = ''
  try {
    const result = await changeDiscrepancy(attempt.id, attempt.action, attempt.key,
      { version: attempt.version, reason: attempt.reason }, request.signal)
    if (request.signal.aborted) return
    action.value = pending.value = null
    notice.value = result.status === 'MANUAL' ? '已登记人工处理。' : '已提交复查，可刷新详情查看进度。'
    await open(attempt.id, false)
  } catch (cause) {
    if (request.signal.aborted) return
    if (cause instanceof ApiError && cause.status === 403) {
      fail(cause, '')
    } else if (cause instanceof ApiError && !cause.isNetworkError &&
        ((cause.status < 500 && cause.status !== 408) || cause.code === 'RECHECK_DISABLED' || cause.code === 'OPS_WRITES_DISABLED')) {
      pending.value = null
      commandError.value = formatApiErrorMessage(cause)
      if (cause.code === 'RECHECK_DISABLED') rechecksEnabled.value = false
      if (cause.code === 'VERSION_CONFLICT') await open(attempt.id, false)
    } else {
      commandError.value = '操作结果待确认，请按原请求号重试。'
    }
  } finally {
    if (!request.signal.aborted) sending.value = false
  }
}

watch(() => auth.session, session => {
  reset()
  if (session) search()
}, { immediate: true, flush: 'sync' })
onScopeDispose(reset)
</script>

<template>
  <main class="page-container reconciliation">
    <header class="page-header"><h1 class="page-title">运营对账</h1></header>
    <section v-if="!auth.isLoggedIn || denied" class="panel centered">
      <h2>{{ denied ? '当前账号没有对账权限' : '登录后查看对账差异' }}</h2>
      <button v-if="!auth.isLoggedIn" class="btn btn-primary" @click="ui.openLoginModal('登录后查看运营对账。')">登录</button>
      <button v-else class="btn btn-secondary" @click="search">重新检查权限</button>
    </section>
    <template v-else>
      <form class="panel filters" @submit.prevent="search">
        <label>起始日期<input v-model="start" type="date" required /></label>
        <label>截止日期（含当天）<input v-model="end" type="date" required /></label>
        <label>差异类型<StudioSelect v-model="kind" :options="kindOptions" size="sm" aria-label="差异类型" /></label>
        <label>处理状态<StudioSelect v-model="caseStatus" :options="statusOptions" size="sm" aria-label="处理状态" /></label>
        <button class="btn btn-primary" type="submit" :disabled="loading">查询</button>
      </form>
      <p v-if="error" class="notice-banner danger" role="alert">{{ error }}</p>
      <p v-if="loading" class="panel centered" role="status">正在查询差异…</p>
      <p v-else-if="!items.length && !error" class="panel centered">所选时段暂无对账差异。</p>
      <section v-if="items.length" class="panel results" aria-label="对账差异">
        <ul>
          <li v-for="item in items" :key="item.id" class="case-row">
            <div><strong>{{ kinds[item.kind] || item.kind }}</strong>
              <p>{{ sources[item.source] || item.source }} <span class="mono">{{ item.businessId }}</span></p>
            </div>
            <span class="status-badge" :class="item.status === 'MANUAL' ? 'warning' : 'neutral'">{{ statuses[item.status] }}</span>
            <button class="btn btn-secondary btn-sm" :disabled="!!action" :aria-pressed="detail?.item.id === item.id"
              @click="open(item.id)">查看证据</button>
          </li>
        </ul>
        <button v-if="cursor" class="btn btn-secondary btn-sm" :disabled="loading" @click="load(true)">加载更多</button>
      </section>
      <p v-if="reading" role="status">正在读取差异详情…</p>
      <section v-if="detail" class="panel detail" aria-label="差异详情">
        <header class="detail-head">
          <h2 ref="detailHeading" tabindex="-1">{{ kinds[detail.item.kind] }} <span class="mono">#{{ detail.item.id }}</span></h2>
          <button class="btn btn-secondary btn-sm" :disabled="reading || sending" @click="open(detail.item.id, false)">刷新详情</button>
        </header>
        <dl class="facts">
          <div><dt>处理状态</dt><dd>{{ statuses[detail.item.status] }}</dd></div>
          <div><dt>发现时间</dt><dd>{{ date(detail.item.createdAt) }}</dd></div>
          <div><dt>最近核对</dt><dd>{{ date(detail.item.checkedAt) }}</dd></div>
          <div><dt>下次核对</dt><dd>{{ date(detail.item.nextCheckAt) }}</dd></div>
          <div v-for="(value, field) in detail.item.evidence" :key="field">
            <dt>{{ facts[field] || field }}</dt><dd>{{ value }}</dd>
          </div>
        </dl>
        <p v-if="notice" role="status">{{ notice }}</p>
        <div v-if="writesEnabled && detail.item.status !== 'RESOLVED' && !action && !reading" class="buttons">
          <button class="btn btn-primary btn-sm" :disabled="!rechecksEnabled" @click="begin('recheck')">发起复查</button>
          <button class="btn btn-secondary btn-sm" @click="begin('escalate')">转人工处理</button>
          <p v-if="!rechecksEnabled">后台对账已暂停，暂无法发起复查。</p>
        </div>
        <form v-if="action" class="command" @submit.prevent="submit">
          <label for="case-reason">处理原因</label>
          <textarea id="case-reason" v-model="reason" rows="2" minlength="2" maxlength="200" required :disabled="!!pending" />
          <p v-if="commandError" class="notice-banner danger" role="alert">{{ commandError }}</p>
          <div class="buttons">
            <button type="submit" class="btn btn-primary btn-sm" :disabled="sending">
              {{ pending ? '按原请求号重试' : action.kind === 'recheck' ? '确认复查' : '确认转人工' }}
            </button>
            <button v-if="!pending" type="button" class="btn btn-secondary btn-sm" @click="action = null">取消</button>
          </div>
        </form>
        <h3>核对历史</h3>
        <ol class="history">
          <li v-for="entry in detail.history" :key="entry.version">
            <strong>{{ results[entry.evidence.checkResult] || statuses[entry.status] }}</strong>
            <p>{{ date(entry.checkedAt) }} · {{ statuses[entry.status] }}</p>
          </li>
        </ol>
      </section>
    </template>
  </main>
</template>

<style scoped>
.reconciliation { padding-block-end: var(--space-10); }
.centered, .filters, .results, .detail { padding: var(--space-5); margin-bottom: var(--space-4); }
.centered { text-align: center; }
.filters, .facts { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px, 100%), 1fr)); gap: var(--space-3); }
.filters { align-items: end; }
.filters label, .command { display: grid; gap: var(--space-2); }
input, select, textarea { width: 100%; min-height: 40px; padding: 8px; font: inherit; color: var(--text-primary);
  background: var(--bg-surface); border: 1px solid var(--border-strong); border-radius: var(--radius-sm); }
.results ul, .history { list-style: none; padding: 0; margin: 0; }
.case-row, .detail-head, .buttons { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.case-row, .history li { padding-block: var(--space-3); border-bottom: 1px solid var(--border-subtle); }
.case-row > div { flex: 1 1 210px; min-width: 0; }
.detail-head { justify-content: space-between; }
.detail-head h2, .case-row p, .history p, .facts dd { margin: 0; overflow-wrap: anywhere; }
.case-row p, .history p, .facts dt { color: var(--text-secondary); font-size: .875rem; }
.facts { margin-block: var(--space-5); }
.mono { font-family: var(--font-mono); }
.command { padding-block: var(--space-3); max-width: 36rem; }
.detail h3 { margin-block: var(--space-5) var(--space-2); }
</style>
