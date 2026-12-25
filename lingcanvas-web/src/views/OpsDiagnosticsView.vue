<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError } from '@/api/http'
import {
  fetchDiagnostics, fetchOpsFilters, fetchTaskDiagnostics, type OpsAudit, type OpsAuditState, type OpsFilterOption,
  type OpsTask, type OpsTaskDetail
} from '@/api/ops'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { formatLocalDateTime } from '@/utils/format'

const props = defineProps<{ section: 'tasks' | 'audit' }>()
const auth = useAuthStore()
const ui = useUiStore()
const title = computed(() => props.section === 'tasks' ? '任务排查' : '操作审计')
const DAY = 86_400_000
const today = () => new Date(Date.now() + 28_800_000).toISOString().slice(0, 10)
const start = ref(today()), end = ref(start.value)
const taskId = ref(''), batchId = ref(''), providerId = ref(''), status = ref('')
const actorId = ref(''), targetId = ref(''), action = ref('')
const providers = ref<OpsFilterOption[]>([])
const rows = ref<Array<OpsTask | OpsAudit>>([])
const cursor = ref<string | null>(null)
const detail = ref<OpsTaskDetail | null>(null)
const detailTitle = ref<HTMLHeadingElement>()
const chosen = ref('')
const loading = ref(false), detailLoading = ref(false), forbidden = ref(false)
const failure = ref(''), detailError = ref('')
let search: AbortController | undefined
let read: AbortController | undefined
let filtersRequest: AbortController | undefined
let criteria: Record<string, string> = {}

const taskLabels: Record<string, string> = {
  QUEUED: '排队中', SUBMITTING: '提交中', RUNNING: '执行中', UNKNOWN: '核对中',
  DELIVERING: '交付中', SUCCEEDED: '成功', FAILED: '失败', CANCELLED: '已取消'
}
const statusOptions: StudioSelectOption[] = [
  { value: '', label: '全部' },
  ...Object.entries(taskLabels).map(([value, label]) => ({ value, label }))
]
const providerOptions = computed<StudioSelectOption[]>(() => [
  { value: '', label: '全部' },
  ...providers.value.map((p) => ({ value: p.id, label: p.name }))
])
const delivery: Record<string, string> = {
  DELIVERED: '已交付', DELIVERY_FAILED: '交付失败', DELIVERING: '交付中', NOT_DELIVERED: '未交付'
}
const actions: Record<string, string> = {
  ROLE_GRANT: '授予角色', ROLE_REVOKE: '撤回角色', REVIEW_APPROVE: '批准审核',
  REVIEW_REJECT: '驳回审核', REVIEW_BLOCK: '封禁下架', REVIEW_UNBLOCK: '解除封禁',
  CHANNEL_UPDATE: '更新渠道配置', MODEL_PRICE: '发布模型报价',
  RECONCILIATION_RECHECK: '发起对账复查', RECONCILIATION_ESCALATE: '转人工处理'
}
const creditActions: Record<string, string> = { FREEZE: '冻结', CONSUME: '扣除', RELEASE: '返还' }
const states: Record<string, string> = {
  PENDING: '待审', APPROVED: '已通过', REJECTED: '已驳回', LIVE: '已上架', HIDDEN: '已隐藏', BLOCKED: '已封禁',
  ACTIVE: '启用', PAUSED: '已暂停',
  OPEN: '待核对', CHECKING: '核对中', RESOLVED: '已关闭', MANUAL: '人工处理'
}
const provider = (id: string | null) => providers.value.find(option => option.id === id)?.name ?? id ?? '未领取'
const policies: Record<string, string> = { FIXED: '固定', AUTO: '自动', FAST: '速度优先', ECONOMY: '成本优先' }
const candidateStates: Record<string, string> = {
  ELIGIBLE: '可选', INCOMPATIBLE: '能力或资格不匹配', DISABLED: '已停用', NO_SLOT: '无可用槽位',
  BREAKER_UNAVAILABLE: '熔断冷却或探测中', PREVIOUSLY_TRIED: '此任务已尝试该渠道'
}
const decisionLabels: Record<string, string> = {
  FIXED_ROUTE: '固定选路', ACTIVE_ROUTE: '主动选路记录'
}
const usableId = (value: string) => /^[1-9][0-9]{0,18}$/.test(value)
const amount = (value: number | null) => value === null ? '待核对' : `${value.toLocaleString('zh-CN')} 微元`
const date = (value: string | null) => value ? formatLocalDateTime(value) : '—'

function changes(snapshot: OpsAuditState | null): string {
  if (!snapshot) return '—'
  return [
    snapshot.status && (states[snapshot.status] ?? snapshot.status),
    snapshot.version != null && `修订 ${snapshot.version}`,
    snapshot.role,
    snapshot.hardLimit != null && `并发上限 ${snapshot.hardLimit}`,
    snapshot.costCredits != null && `${snapshot.costCredits} 点／张`,
    snapshot.expiresAt && `到期 ${date(snapshot.expiresAt)}`,
    snapshot.revokedAt && `撤回 ${date(snapshot.revokedAt)}`
  ].filter(Boolean).join(' · ')
}

function clearDetail(): void {
  read?.abort()
  read = undefined
  detail.value = null
  chosen.value = ''
  detailLoading.value = false
  detailError.value = ''
}

function resetRows(): void {
  search?.abort()
  search = undefined
  loading.value = false
  rows.value = []
  cursor.value = null
  clearDetail()
}

function deny(cause: unknown): boolean {
  if (!(cause instanceof ApiError) || cause.status !== 403) return false
  resetRows()
  failure.value = ''
  forbidden.value = true
  filtersRequest?.abort()
  providers.value = []
  return true
}

async function query(append = false): Promise<void> {
  if (!auth.session || loading.value || (append && !cursor.value)) return
  const current = new AbortController()
  search = current
  loading.value = true
  failure.value = ''
  try {
    const result = await fetchDiagnostics(props.section,criteria,append ? cursor.value : null,current.signal)
    if (search !== current) return
    const known = new Set(append ? rows.value.map(row => 'taskId' in row ? row.taskId : row.auditId) : [])
    rows.value = [...(append ? rows.value : []), ...result.items.filter(row => !known.has('taskId' in row ? row.taskId : row.auditId))]
    cursor.value = result.nextCursor
    forbidden.value = false
  } catch (cause) {
    if (search === current && !deny(cause)) failure.value = formatApiErrorMessage(cause, '暂时无法查询记录。')
  } finally {
    if (search === current) {
      search = undefined
      loading.value = false
    }
  }
}

function apply(): void {
  const from = Date.parse(`${start.value}T00:00:00+08:00`)
  const to = Date.parse(`${end.value}T00:00:00+08:00`) + DAY
  if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to || to - from > 31 * DAY) {
    failure.value = '请选择不超过 31 天的有效日期。'
    return
  }
  const filters = props.section === 'tasks'
    ? { taskId: taskId.value, batchId: batchId.value, providerId: providerId.value, status: status.value }
    : { actorId: actorId.value, targetId: targetId.value, action: action.value }
  criteria = { from: new Date(from).toISOString(), to: new Date(to).toISOString() }
  for (const [key,value] of Object.entries(filters)) if (value.trim()) criteria[key] = value.trim()
  resetRows()
  void query()
}

async function open(id: string): Promise<void> {
  clearDetail()
  if (!auth.session || !usableId(id)) {
    detailError.value = '请输入有效的任务编号。'
    return
  }
  chosen.value = id
  const current = new AbortController()
  read = current
  detailLoading.value = true
  try {
    const saved = await fetchTaskDiagnostics(id, current.signal)
    if (read === current && saved.task.taskId === id) {
      detail.value = saved
      await nextTick()
      if (read === current) detailTitle.value?.focus()
    }
  } catch (cause) {
    if (read === current && !deny(cause)) detailError.value = formatApiErrorMessage(cause, '无法读取该任务。')
  } finally {
    if (read === current) {
      read = undefined
      detailLoading.value = false
    }
  }
}

onMounted(() => {
  watch([() => auth.session, () => props.section], () => {
    resetRows()
    filtersRequest?.abort()
    providers.value = []
    start.value = today()
    end.value = start.value
    taskId.value = batchId.value = providerId.value = status.value = ''
    actorId.value = targetId.value = action.value = ''
    failure.value = ''
    forbidden.value = false
    if (auth.session) {
      apply()
      if (props.section === 'tasks') {
        const request = new AbortController()
        filtersRequest = request
        void fetchOpsFilters(request.signal).then(result => {
          if (!request.signal.aborted) providers.value = result.providers ?? []
        }).catch(() => {})
      }
    }
  }, { immediate: true, flush: 'sync' })
})
onBeforeUnmount(() => {
  filtersRequest?.abort()
  resetRows()
})
</script>

<template>
  <main class="page-container diagnostics">
    <header class="page-header"><h1 class="page-title">{{ title }}</h1></header>
    <section v-if="!auth.isLoggedIn || forbidden" class="panel centered">
      <h2>{{ forbidden ? '当前账号没有访问权限' : '请登录后查看' }}</h2>
      <button v-if="!auth.isLoggedIn" class="btn btn-primary" @click="ui.openLoginModal(`登录后查看${title}。`)">登录</button>
      <button v-else class="btn btn-secondary" :disabled="loading" @click="query()">重新检查权限</button>
    </section>
    <template v-else>
      <form class="panel filters" @submit.prevent="apply">
        <label>起始日期<input v-model="start" type="date" required /></label>
        <label>截止日期（含当天）<input v-model="end" type="date" required /></label>
        <template v-if="section === 'tasks'">
          <label>任务编号<input v-model="taskId" inputmode="numeric" maxlength="19" /></label>
          <label>批次编号<input v-model="batchId" inputmode="numeric" maxlength="19" /></label>
          <label>任务状态<StudioSelect v-model="status" :options="statusOptions" size="sm" aria-label="任务状态" /></label>
          <label>尝试渠道<StudioSelect v-model="providerId" :options="providerOptions" size="sm" aria-label="尝试渠道" /></label>
        </template>
        <template v-else>
          <label>操作者编号<input v-model="actorId" inputmode="numeric" maxlength="19" /></label>
          <label>目标编号或标识<input v-model="targetId" placeholder="例如 ASSET:123" maxlength="72" /></label>
          <label>操作<StudioSelect v-model="action" :options="[{ value: '', label: '全部' }, ...Object.entries(actions).map(([value, label]) => ({ value, label }))]" size="sm" aria-label="操作" /></label>
        </template>
        <div class="filter-actions">
          <button type="submit" class="btn btn-primary">查询</button>
          <button v-if="section === 'tasks' && usableId(taskId.trim())" type="button" class="btn btn-secondary"
            @click="open(taskId.trim())">直接查看任务</button>
          <span>UTC+8</span>
        </div>
      </form>
      <p v-if="failure" class="notice-banner danger" role="alert">{{ failure }}</p>
      <p v-if="loading && !rows.length" class="panel centered" role="status">正在查询…</p>
      <p v-else-if="!rows.length && !failure" class="panel centered">所选时段没有匹配记录</p>
      <div v-if="rows.length" class="panel result-panel">
        <ul class="results" :aria-label="title">
          <li v-for="row in rows" :key="'taskId' in row ? row.taskId : row.auditId" class="result">
            <template v-if="'taskId' in row">
              <div><strong class="mono">{{ row.taskId }}</strong>
                <p>{{ date(row.createdAt) }} · 模型 {{ row.modelId }}<template v-if="row.batchId"> · 批次 {{ row.batchId }}</template></p>
              </div>
              <span class="status-badge neutral">{{ taskLabels[row.status] || row.status }}</span>
              <button type="button" class="btn btn-secondary btn-sm" :aria-pressed="chosen === row.taskId"
                @click="open(row.taskId)">查看任务</button>
            </template>
            <template v-else>
              <div class="audit-row">
                <div class="audit-head"><strong>{{ actions[row.action] || row.action }}</strong>
                  <time :datetime="row.createdAt">{{ date(row.createdAt) }}</time>
                </div>
                <p>{{ row.reason }}</p>
                <dl class="facts">
                  <div><dt>操作者</dt><dd class="mono">{{ row.actorId }}</dd></div>
                  <div><dt>目标</dt><dd class="mono">{{ row.target }}</dd></div>
                  <div><dt>结果</dt><dd>{{ row.result === 'SUCCESS' ? '成功' : row.result }}</dd></div>
                  <div><dt>修改前</dt><dd>{{ changes(row.before) }}</dd></div>
                  <div><dt>修改后</dt><dd>{{ changes(row.after) }}</dd></div>
                  <div><dt>TraceId</dt><dd class="mono">{{ row.traceId }}</dd></div>
                </dl>
              </div>
            </template>
          </li>
        </ul>
        <button v-if="cursor" type="button" class="btn btn-secondary btn-sm more" :disabled="loading"
          @click="query(true)">加载更多</button>
      </div>
      <p v-if="detailLoading" class="panel centered" role="status">正在读取任务详情…</p>
      <p v-if="detailError" class="notice-banner danger detail" role="alert">{{ detailError }}</p>
      <section v-if="detail" class="panel detail" aria-label="任务详情">
        <div class="detail-head">
          <h2 ref="detailTitle" tabindex="-1">任务 <span class="mono">{{ detail.task.taskId }}</span></h2>
          <button type="button" class="btn btn-secondary btn-sm" @click="open(detail.task.taskId)">刷新详情</button>
        </div>
        <dl class="facts">
          <div><dt>任务状态</dt><dd>{{ taskLabels[detail.task.status] || detail.task.status }}</dd></div>
          <div><dt>当前渠道</dt><dd>{{ detail.task.providerId ? provider(detail.task.providerId) : '暂无' }}</dd></div>
          <div v-if="detail.task.batchId"><dt>所属批次</dt><dd class="mono">{{ detail.task.batchId }}</dd></div>
          <div><dt>交付</dt><dd>{{ delivery[detail.task.deliveryStatus] }}</dd></div>
          <div><dt>报价</dt><dd>{{ detail.task.costCredits }} 点</dd></div>
          <div><dt>受理时间</dt><dd>{{ date(detail.task.createdAt) }}</dd></div>
          <div><dt>终态时间</dt><dd>{{ date(detail.task.terminalAt) }}</dd></div>
          <div v-if="detail.task.publicFailureCode"><dt>失败码</dt><dd class="mono">{{ detail.task.publicFailureCode }}</dd></div>
          <div><dt>最近选路策略</dt><dd>{{ detail.decision ? policies[detail.decision.policy] || detail.decision.policy : '暂无记录' }}</dd></div>
        </dl>
        <h3>执行尝试</h3>
        <p v-if="!detail.attempts.length" class="muted">暂无领取记录</p>
        <ol v-else class="timeline">
          <li v-for="attempt in detail.attempts" :key="attempt.attemptId">
            <strong>第 {{ attempt.attemptNo }} 次 · {{ provider(attempt.providerId) }}</strong>
            <span class="status-badge neutral">{{ taskLabels[attempt.status] || attempt.status }}</span>
            <dl class="facts">
              <div><dt>尝试编号</dt><dd class="mono">{{ attempt.attemptId }}</dd></div>
              <div><dt>领取时间</dt><dd>{{ date(attempt.createdAt) }}</dd></div>
              <div v-if="attempt.authorizedAt"><dt>调用授权</dt><dd>{{ date(attempt.authorizedAt) }}</dd></div>
              <div><dt>最后更新</dt><dd>{{ date(attempt.updatedAt) }}</dd></div>
              <div v-if="attempt.nextCheckAt"><dt>下次核对</dt><dd>{{ date(attempt.nextCheckAt) }}</dd></div>
              <div v-if="attempt.slotStatus"><dt>槽位</dt><dd>{{ attempt.slotStatus === 'ISOLATED' ? '结果隔离中' : '占用中' }}</dd></div>
              <template v-if="attempt.costStatus">
                <div><dt>成本状态</dt><dd>{{ attempt.costStatus }}</dd></div>
                <div><dt>预算日</dt><dd>{{ attempt.budgetDay }}</dd></div>
                <div><dt>预计成本</dt><dd>{{ amount(attempt.estimatedCostMicros) }}</dd></div>
                <div><dt>实际成本</dt><dd>{{ amount(attempt.actualCostMicros) }}</dd></div>
              </template>
            </dl>
            <details v-if="attempt.decision" class="routing-detail">
              <summary>{{ decisionLabels[attempt.decision.reasonCode] || '影子选路记录' }}</summary>
              <dl class="facts">
                <div><dt>实际渠道</dt><dd>{{ provider(attempt.decision.chosenProvider) }}</dd></div>
                <div v-if="attempt.decision.reasonCode.startsWith('SHADOW_')">
                  <dt>影子建议</dt>
                  <dd>{{ attempt.decision.reasonCode === 'SHADOW_UNAVAILABLE' ? '暂不可用'
                    : attempt.decision.shadowProvider ? provider(attempt.decision.shadowProvider) : '无可用候选' }}</dd>
                </div>
                <div><dt>统计时点</dt><dd>{{ date(attempt.decision.statsAt) }}</dd></div>
              </dl>
              <ul v-if="attempt.decision.candidates.length" class="route-candidates">
                <li v-for="candidate in attempt.decision.candidates" :key="candidate.providerId">
                  <strong>{{ provider(candidate.providerId) }}</strong>
                  <p v-if="candidate.reason === 'ELIGIBLE'">
                    预计 {{ candidate.etaMs.toLocaleString('zh-CN') }} 毫秒 · {{ amount(candidate.estimatedMicros) }}
                    · {{ candidate.availableSlots }} 个可用槽位
                    <template v-if="candidate.sampleCount < 20"> · 基线估算</template>
                  </p>
                  <p v-else>{{ candidateStates[candidate.reason] || candidate.reason }}</p>
                </li>
              </ul>
            </details>
          </li>
        </ol>
        <h3>算力结算</h3>
        <p v-if="!detail.ledgerActions.length" class="muted">暂无结算流水</p>
        <ul v-else class="timeline">
          <li v-for="entry in detail.ledgerActions" :key="entry.action">
            <strong>{{ creditActions[entry.action] || entry.action }}</strong>
            <p>{{ date(entry.createdAt) }} · 可用 {{ entry.deltaAvailable }} · 冻结 {{ entry.deltaFrozen }} · 已消费 {{ entry.deltaConsumed }}</p>
          </li>
        </ul>
      </section>
    </template>
  </main>
</template>

<style scoped>
.diagnostics { max-width: 1100px; }
.filters { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 0.8rem; padding: 1rem 1.25rem; margin-bottom: 1rem; }
.filters label { display: grid; gap: 0.35rem; font-size: 0.85rem; color: var(--text-secondary); }
.filters input, .filters select { min-width: 0; min-height: 2.5rem; padding: 0.4rem 0.55rem; font: inherit; color: var(--text-primary); border: 1px solid var(--border-strong); border-radius: var(--radius-sm); background: var(--bg-surface); }
.filter-actions { grid-column: 1/-1; display: flex; flex-wrap: wrap; align-items: center; gap: 0.65rem; }
.filter-actions span, .muted, .result p, .audit-head time, .timeline p { color: var(--text-secondary); font-size: 0.85rem; }
.centered { text-align: center; padding: 2rem 1rem; }
.centered h2 { font-size: 1.1rem; }
.notice-banner { margin-bottom: 0.85rem; }
.result-panel { padding: 0 1.25rem; }
.results, .timeline { list-style: none; padding: 0; margin: 0; }
.result { display: flex; flex-wrap: wrap; align-items: center; gap: 0.5rem 1rem; padding: 0.9rem 0; }
.result > div:first-child { flex: 1; min-width: min(100%,12rem); }
.result + .result { border-top: 1px solid var(--border-subtle); }
.result p, .timeline p { margin: 0.3rem 0 0; overflow-wrap: anywhere; }
.more { margin: 0.25rem 0 1rem; }
.detail { margin-top: 1rem; padding: 1rem 1.25rem; }
.detail-head, .audit-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0.4rem 0.75rem; }
.detail h2 { font-size: 1.15rem; margin: 0; overflow-wrap: anywhere; }
.detail h2:focus { scroll-margin-top: calc(var(--nav-height) + 1rem); }
.detail h3 { font-size: 1rem; padding-top: 1rem; border-top: 1px solid var(--border-subtle); }
.facts { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)); gap: 0.5rem 1rem; margin: 0.55rem 0 0.2rem; }
.facts dt { color: var(--text-secondary); font-size: 0.78rem; }
.facts dd { margin: 0.2rem 0 0; font-size: 0.88rem; overflow-wrap: anywhere; }
.timeline { border-left: 2px solid var(--brand-soft-border); }
.timeline li { padding: 0.6rem 0.85rem; }
.timeline .status-badge { margin-left: 0.5rem; }
.routing-detail { margin: 0.75rem 0 0; padding: 0.55rem 0.7rem; background: var(--bg-subtle); }
.routing-detail summary { cursor: pointer; color: var(--brand-primary); font-size: 0.85rem; }
.route-candidates { list-style: none; padding: 0; margin-top: 0.4rem; }
.route-candidates li { padding: 0.45rem 0; border-top: 1px solid var(--border-subtle); }
@media (max-width: 640px) {
  .filters, .facts { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .filters, .result-panel, .detail { padding-inline: 0.9rem; }
}
</style>
