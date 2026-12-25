<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PhArrowsClockwise } from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import { fetchOpsFilters, fetchOpsOverview, type OpsFilterOption, type OpsOverview, type OpsOverviewQuery } from '@/api/ops'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'

const DAY_MS = 86_400_000
const HOUR_MS = 3_600_000
const auth = useAuthStore()
const ui = useUiStore()
const today = () => new Date(Date.now() + 8 * HOUR_MS).toISOString().slice(0, 10)
const startDay = ref(today())
const endDay = ref(startDay.value)
const providerId = ref('')
const modelId = ref('')
const providers = ref<OpsFilterOption[]>([])
const models = ref<OpsFilterOption[]>([])
const providerOptions = computed<StudioSelectOption[]>(() => [
  { value: '', label: '全部渠道' },
  ...providers.value.map((p) => ({ value: p.id, label: p.name }))
])
const modelOptions = computed<StudioSelectOption[]>(() => [
  { value: '', label: '全部模型' },
  ...models.value.map((m) => ({ value: m.id, label: m.name }))
])
const filterLoadError = ref('')
const report = ref<OpsOverview | null>(null)
const loading = ref(false)
const forbidden = ref(false)
const error = ref('')
const filterError = ref('')
let applied: OpsOverviewQuery = {}
let request: AbortController | undefined
let filtersRequest: AbortController | undefined
let timer: number | undefined

const count = new Intl.NumberFormat('zh-CN')
const yuan = new Intl.NumberFormat('zh-CN', {
  style: 'currency', currency: 'CNY', maximumFractionDigits: 6
})
const asOf = computed(() => report.value
  ? new Date(Date.parse(report.value.asOf) + 8 * HOUR_MS).toISOString().slice(11, 19)
  : '')
const activityDays = computed(() => {
  if (!report.value) return ''
  const from = new Date(Date.parse(report.value.from) + 8 * HOUR_MS).toISOString().slice(0, 10)
  const to = new Date(Date.parse(report.value.to) + 8 * HOUR_MS - 1).toISOString().slice(0, 10)
  return from === to ? from : `${from} 至 ${to}`
})
const lastCostDay = computed(() => report.value
  ? new Date(Date.parse(report.value.costToDayExclusive) - DAY_MS).toISOString().slice(0, 10)
  : '')
const unavailable = computed(() => new Set(report.value?.unavailableMetrics))
const channelSelected = ref(false)
const breakerLabel: Record<string, string> = { CLOSED: '正常', OPEN: '熔断中', HALF_OPEN: '探测中' }

type Metric = {
  key: 'accepted' | 'succeeded' | 'failed' | 'waitP95Ms' | 'queued' | 'frozenCredits' |
    'confirmedCostMicros' | 'reservedCostMicros'
  label: string
  format?: (value: number) => string
}
const intervalMetrics: Metric[] = [
  { key: 'accepted', label: '受理任务' },
  { key: 'succeeded', label: '成功交付' },
  { key: 'failed', label: '失败任务' },
  { key: 'waitP95Ms', label: '排队 P95', format: ms => ms < 1000 ? `${count.format(ms)} 毫秒` : `${count.format(ms / 1000)} 秒` }
]
const snapshotMetrics: Metric[] = [
  { key: 'queued', label: '排队任务' },
  { key: 'frozenCredits', label: '冻结算力', format: value => `${count.format(value)} 点` }
]
const costMetrics: Metric[] = [
  { key: 'confirmedCostMicros', label: '已确认成本', format: value => yuan.format(value / 1_000_000) },
  { key: 'reservedCostMicros', label: '待核对成本', format: value => yuan.format(value / 1_000_000) }
]

function valueFor(metric: Metric): string {
  if (unavailable.value.has(metric.key)) return '暂不可用'
  const value = report.value?.[metric.key]
  if (value == null) return '暂无数据'
  return metric.format ? metric.format(value) : count.format(value)
}

async function loadFilters(): Promise<void> {
  filtersRequest?.abort()
  const current = new AbortController()
  filtersRequest = current
  filterLoadError.value = ''
  try {
    const options = await fetchOpsFilters(current.signal)
    if (current.signal.aborted) return
    providers.value = options.providers ?? []
    models.value = options.models ?? []
  } catch (cause) {
    if (!current.signal.aborted && !(cause instanceof ApiError && cause.status === 403)) {
      filterLoadError.value = '暂时无法读取渠道和模型选项。'
    }
  }
}

function cancel(): void {
  request?.abort()
  request = undefined
  loading.value = false
}

async function load(): Promise<void> {
  const session = auth.session
  if (!session || loading.value) return
  const pending = new AbortController()
  request = pending
  loading.value = true
  error.value = ''
  try {
    const result = await fetchOpsOverview(applied, pending.signal)
    if (request !== pending || auth.session !== session) return
    forbidden.value = false
    channelSelected.value = !!applied.providerId
    report.value = result
  } catch (cause) {
    if (request !== pending || auth.session !== session) return
    report.value = null
    forbidden.value = cause instanceof ApiError && cause.status === 403
    if (!forbidden.value) error.value = formatApiErrorMessage(cause, '暂时无法读取运营指标。')
  } finally {
    if (request === pending) {
      request = undefined
      loading.value = false
    }
  }
}

function applyFilter(): void {
  filterError.value = ''
  const from = Date.parse(`${startDay.value}T00:00:00+08:00`)
  const end = Date.parse(`${endDay.value}T00:00:00+08:00`) + DAY_MS
  if (!Number.isFinite(from) || !Number.isFinite(end) || end <= from || end - from > 31 * DAY_MS) {
    filterError.value = '请选择起止日期，时间段最多 31 天。'
    return
  }
  cancel()
  report.value = null
  applied = { from: new Date(from).toISOString(), to: new Date(end).toISOString(), providerId: providerId.value, modelId: modelId.value }
  void load()
}

function refreshVisible(): void {
  if (!document.hidden && !forbidden.value) void load()
}

onMounted(() => {
  watch(() => auth.session, session => {
    cancel()
    report.value = null
    forbidden.value = false
    error.value = ''
    filterError.value = ''
    applied = {}
    channelSelected.value = false
    startDay.value = today()
    endDay.value = startDay.value
    providerId.value = ''
    modelId.value = ''
    filtersRequest?.abort()
    filterLoadError.value = ''
    providers.value = []
    models.value = []
    if (session) {
      void load()
      void loadFilters()
    }
  }, { immediate: true, flush: 'sync' })
  timer = window.setInterval(refreshVisible, 30_000)
  document.addEventListener('visibilitychange', refreshVisible)
})
onBeforeUnmount(() => {
  cancel()
  filtersRequest?.abort()
  if (timer !== undefined) window.clearInterval(timer)
  document.removeEventListener('visibilitychange', refreshVisible)
})
</script>

<template>
  <main class="page-container ops-page">
    <header class="page-header ops-header">
      <h1 class="page-title">运营看板</h1>
      <div v-if="auth.isLoggedIn && !forbidden" class="refresh">
        <span v-if="asOf" class="tabular-nums">更新于 {{ asOf }} · UTC+8</span>
        <button type="button" class="btn btn-secondary btn-sm" :disabled="loading" @click="load()">
          <PhArrowsClockwise :size="16" :class="{ 'icon-spin': loading }" aria-hidden="true" />
          刷新
        </button>
      </div>
    </header>
    <div v-if="!auth.isLoggedIn" class="panel ops-state">
      <h2>登录后查看运营指标</h2>
      <button type="button" class="btn btn-primary" @click="ui.openLoginModal('登录后查看运营看板。')">登录</button>
    </div>
    <div v-else-if="forbidden" class="panel ops-state">
      <h2>当前账号没有看板权限</h2>
      <button type="button" class="btn btn-secondary" @click="load()">重新检查权限</button>
    </div>
    <template v-else>
      <form class="panel ops-filters" @submit.prevent="applyFilter">
        <label>起始日期<input v-model="startDay" type="date" required /></label>
        <label>截止日期<input v-model="endDay" type="date" required /></label>
        <label>渠道
          <StudioSelect v-model="providerId" :options="providerOptions" size="sm" aria-label="渠道" />
        </label>
        <label>模型
          <StudioSelect v-model="modelId" :options="modelOptions" size="sm" aria-label="模型" />
        </label>
        <button type="submit" class="btn btn-primary">应用筛选</button>
      </form>
      <p v-if="filterLoadError" class="notice-banner warning ops-message" role="status">
        {{ filterLoadError }} <button type="button" class="btn btn-secondary btn-sm" @click="loadFilters">重试</button>
      </p>
      <p v-if="filterError || error" class="notice-banner danger ops-message" role="alert">{{ filterError || error }}</p>
      <p v-else-if="loading && !report" class="panel ops-state" role="status">正在读取运营指标…</p>
      <template v-if="report">
        <p v-if="unavailable.size" class="notice-banner warning ops-message" role="status">部分指标暂不可用，可刷新重试。</p>
        <section v-if="channelSelected" class="panel ops-section">
          <div class="section-head"><h2>渠道实际尝试</h2><span>{{ activityDays }} · {{ report.timezone }}</span></div>
          <dl v-if="report.channel" class="metrics period-metrics">
            <div><dt>已领取尝试</dt><dd>{{ count.format(report.channel.attempts) }}</dd></div>
            <div><dt>尝试成功</dt><dd>{{ count.format(report.channel.succeeded) }}</dd></div>
            <div><dt>尝试失败</dt><dd>{{ count.format(report.channel.failed) }}</dd></div>
            <div><dt>尝试耗时 P95</dt><dd>{{ report.channel.executionP95Ms == null ? '暂无数据' : count.format(report.channel.executionP95Ms) + ' 毫秒' }}</dd></div>
            <div><dt>首次领取排队 P95</dt><dd>{{ valueFor(intervalMetrics[3]) }}</dd></div>
            <div><dt>当前熔断</dt><dd>{{ report.channel.breaker ? breakerLabel[report.channel.breaker] : '暂无数据' }}</dd></div>
          </dl>
          <p v-else>渠道尝试指标暂不可用。</p>
        </section>
        <section v-else class="panel ops-section">
          <div class="section-head">
            <h2>所选时段</h2>
            <span>{{ activityDays }} · {{ report.timezone }}</span>
          </div>
          <dl class="metrics period-metrics">
            <div v-for="metric in intervalMetrics" :key="metric.key">
              <dt>{{ metric.label }}</dt>
              <dd class="tabular-nums" :class="{ absent: report[metric.key] == null }">{{ valueFor(metric) }}</dd>
              <small v-if="metric.key === 'waitP95Ms' && report.waitSamples !== null">
                {{ count.format(report.waitSamples) }} 个首次领取样本
              </small>
            </div>
          </dl>
          <div class="section-note">
            <span v-if="report.unclaimed !== null">时段内受理、从未领取 {{ count.format(report.unclaimed) }} 项</span>
            <span v-if="report.missingTerminalTime">历史终态时间缺失 {{ count.format(report.missingTerminalTime) }} 项</span>
          </div>
        </section>
        <div class="ops-detail">
          <section v-if="!channelSelected" class="panel ops-section">
            <div class="section-head"><h2>当前队列与冻结</h2><span>查询时快照</span></div>
            <dl class="metrics">
              <div v-for="metric in snapshotMetrics" :key="metric.key">
                <dt>{{ metric.label }}</dt>
                <dd class="tabular-nums" :class="{ absent: report[metric.key] == null }">{{ valueFor(metric) }}</dd>
              </div>
            </dl>
          </section>
          <section class="panel ops-section">
            <div class="section-head">
              <h2>平台成本</h2>
              <span>预算日 {{ report.costFromDay }}<template v-if="lastCostDay !== report.costFromDay"> 至 {{ lastCostDay }}</template></span>
            </div>
            <dl class="metrics">
              <div v-for="metric in costMetrics" :key="metric.key">
                <dt>{{ metric.label }}</dt>
                <dd class="tabular-nums" :class="{ absent: report[metric.key] == null }">{{ valueFor(metric) }}</dd>
              </div>
            </dl>
          </section>
        </div>
      </template>
    </template>
  </main>
</template>

<style scoped>
.ops-page { max-width: 1120px; }
.ops-header, .section-head, .refresh {
  display: flex; justify-content: space-between; align-items: center; gap: 0.75rem; flex-wrap: wrap;
}
.ops-header { align-items: flex-end; }
.refresh span, .section-head span, .section-note, .metrics small {
  color: var(--text-secondary); font-size: 0.8rem;
}
.ops-state { display: grid; gap: 1rem; justify-items: center; text-align: center; padding: 2.5rem 1rem; }
.ops-state h2 { margin: 0; font-size: 1.1rem; }
.ops-filters {
  display: grid; grid-template-columns: repeat(3,minmax(0,1fr)) auto;
  align-items: end; gap: 0.75rem; padding: 1rem 1.25rem; margin-bottom: 1rem;
}
.ops-filters label { display: grid; gap: 0.35rem; color: var(--text-secondary); font-size: 0.85rem; }
.ops-filters input, .ops-filters select {
  min-width: 0; min-height: 2.5rem; padding: 0.4rem 0.55rem; font: inherit;
  color: var(--text-primary); border: 1px solid var(--border-strong);
  border-radius: var(--radius-sm); background: var(--bg-surface);
}
.ops-message { margin-bottom: 1rem; }
.ops-section { padding: 1.15rem 1.25rem; }
.section-head { padding-bottom: 0.8rem; border-bottom: 1px solid var(--border-subtle); }
.section-head h2 { margin: 0; font-size: 1.05rem; }
.metrics { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 1rem; margin: 1rem 0 0; }
.period-metrics { grid-template-columns: repeat(4,minmax(0,1fr)); }
.metrics dt { color: var(--text-secondary); font-size: 0.85rem; }
.metrics dd { margin: 0.35rem 0 0; font-weight: 700; font-size: clamp(1.25rem,3vw,1.9rem); overflow-wrap: anywhere; }
.metrics dd.absent { color: var(--text-secondary); font-size: 1rem; }
.metrics small { display: block; margin-top: 0.25rem; }
.section-note { display: flex; gap: 0.4rem 1rem; flex-wrap: wrap; }
.section-note:not(:empty) { margin-top: 1rem; }
.ops-detail { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 1rem; margin-top: 1rem; }
@media (max-width: 680px) {
  .ops-filters { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .period-metrics { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .ops-detail { grid-template-columns: minmax(0,1fr); }
}
</style>
