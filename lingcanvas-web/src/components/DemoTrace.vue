<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhArrowCounterClockwise, PhArrowRight, PhLinkSimple, PhPause, PhPlay, PhSkipForward } from '@phosphor-icons/vue'
import { actionLabels, replay, services, type DemoCase, type DemoEvent } from '@/demo/schema'

const props = defineProps<{ demo: DemoCase }>()
const route = useRoute()
const router = useRouter()
const playing = ref(false)
const speed = ref(1)
const filter = ref<DemoEvent['service'] | null>(null)
const copyState = ref<'idle' | 'copied' | 'manual'>('idle')
const count = computed(() => props.demo.events.length)
const step = computed(() => {
  const value = route.query.step
  return typeof value === 'string' && /^\d+$/.test(value) ? Math.min(Number(value), count.value) : 0
})
const shown = computed(() => props.demo.events.slice(0, step.value))
const active = computed(() => shown.value.at(-1))
const account = computed(() => replay(props.demo, step.value))
const actualServices = computed(() => services.filter(service => props.demo.events.some(event => event.service === service)))
const filtered = computed(() => shown.value.filter(event => !filter.value || filter.value === event.service).slice().reverse())
const sharedUrl = computed(() => new URL(router.resolve({
  path: `/demo/traces/${props.demo.id}`, query: { step: step.value }
}).href, window.location.href).href)

const taskLabels = {
  TASK_ACCEPTED: '已受理',
  CLAIMED: '已领取',
  DELIVERED: '已交付',
  FAILED_RELEASED: '失败已返还',
  RESULT_UNKNOWN: '结果待核对',
  VERIFICATION_EXPIRED: '已返还',
  LATE_RECEIPT: '迟到回执已记录'
} as const
const taskStates = computed(() => {
  const states = new Map<string, string>()
  for (const event of props.demo.events) {
    if (Object.hasOwn(taskLabels, event.action)) states.set(event.ref, '待受理')
  }
  if (shown.value[0]?.action === 'BATCH_ACCEPTED') {
    for (const ref of states.keys()) {
      if (props.demo.id === 'batch-partial' || ref.startsWith('A')) states.set(ref, '已受理')
    }
  }
  for (const event of shown.value) {
    if (Object.hasOwn(taskLabels, event.action)) states.set(event.ref, taskLabels[event.action as keyof typeof taskLabels])
  }
  return [...states].sort(([a], [b]) => a.localeCompare(b))
})
const grants = computed(() => shown.value.filter(event => event.action === 'GRANT').length)
const sends = computed(() => shown.value.filter(event => event.action === 'DELIVERY_ATTEMPT').length)
const claims = computed(() => shown.value.filter(event => event.action === 'CLAIMED').length)

async function move(next: number, pause = true): Promise<void> {
  if (pause) playing.value = false
  if (next < 0 || next > count.value) return
  await router.replace({ path: route.path, query: { ...route.query, step: next } })
}

async function toggle(): Promise<void> {
  if (playing.value) playing.value = false
  else {
    if (step.value === count.value) await move(0)
    playing.value = true
  }
}

watch([playing, step, speed], ([run, position, factor], _, onCleanup) => {
  if (!run) return
  if (position >= count.value) {
    playing.value = false
    return
  }
  const currentAt = props.demo.events[position - 1]?.at ?? 0
  const nextAt = props.demo.events[position].at
  const gap = props.demo.unit === 'ms' ? Math.max(680, Math.min(nextAt - currentAt, 2200)) : 580
  const timer = window.setTimeout(() => { void move(position + 1, false) }, gap / factor)
  onCleanup(() => window.clearTimeout(timer))
})
watch(step, () => { copyState.value = 'idle' })

async function copy(): Promise<void> {
  const url = sharedUrl.value
  try {
    await navigator.clipboard.writeText(url)
    if (sharedUrl.value === url) copyState.value = 'copied'
  } catch {
    if (sharedUrl.value === url) copyState.value = 'manual'
  }
}

const time = (at: number) => props.demo.unit === 'ms' ? `+${at.toLocaleString()} ms` : `第 ${at} 轮`
const deltaText = (delta: number) => delta > 0 ? `+${delta}` : String(delta)
const balances = [
  { key: 'available', title: '可用点数', index: 0 },
  { key: 'frozen', title: '冻结点数', index: 1 },
  { key: 'consumed', title: '已消费', index: 2 }
] as const
</script>

<template>
  <div class="trace">
    <section class="trace-result" aria-labelledby="trace-result-title">
      <div class="trace-result-head">
        <p class="trace-position">第 {{ step }} / {{ count }} 步</p>
        <span v-if="active">{{ time(active.at) }}</span>
      </div>
      <h2 id="trace-result-title" aria-live="polite">{{ active ? actionLabels[active.action] : '等待开始回放' }}</h2>
      <dl class="trace-balance">
        <div v-for="{ key, title, index } in balances" :key="key">
          <dt>{{ title }}</dt>
          <dd>{{ account[key] }}<small v-if="active?.delta[index]" class="trace-delta">{{ deltaText(active.delta[index]) }}</small></dd>
        </div>
      </dl>
      <p v-if="demo.id === 'batch-fairness'" class="trace-note">余额对应六图批次的账号 A。</p>
    </section>

    <section class="trace-controls" aria-label="回放控制">
      <label class="trace-scrubber">
        <span>回放进度</span>
        <input type="range" :value="step" min="0" :max="count" :aria-valuetext="`第 ${step} 步，共 ${count} 步`"
          @input="move(Number(($event.target as HTMLInputElement).value))" />
      </label>
      <div class="trace-buttons">
        <button class="btn btn-primary" type="button" @click="toggle">
          <PhPause v-if="playing" :size="17" /><PhPlay v-else :size="17" />
          {{ playing ? '暂停' : step === count ? '重播' : '播放' }}
        </button>
        <button class="btn btn-secondary" type="button" :disabled="step >= count" @click="move(step + 1)">
          <PhSkipForward :size="17" />单步
        </button>
        <button class="btn btn-secondary" type="button" @click="move(0)"><PhArrowCounterClockwise :size="17" />复位</button>
        <select v-model.number="speed" aria-label="播放速度">
          <option v-for="option in [0.5, 1, 2]" :key="option" :value="option">{{ option }} 倍速</option>
        </select>
        <button class="btn btn-secondary trace-copy" type="button" @click="copy">
          <PhLinkSimple :size="17" />{{ copyState === 'copied' ? '已复制链接' : '复制当前步骤' }}
        </button>
      </div>
      <input v-if="copyState === 'manual'" class="trace-link" aria-label="当前步骤链接" :value="sharedUrl" readonly @focus="($event.target as HTMLInputElement).select()" />
    </section>

    <section class="trace-system" aria-labelledby="trace-system-title">
      <h2 id="trace-system-title">服务与任务状态</h2>
      <div class="trace-services" aria-label="按服务筛选事件">
        <template v-for="(service, index) in actualServices" :key="service">
          <PhArrowRight v-if="index" :size="14" aria-hidden="true" class="trace-edge" />
          <button type="button" :aria-pressed="filter === service" :class="{ current: active?.service === service }"
            @click="filter = filter === service ? null : service">{{ service }}</button>
        </template>
      </div>
      <p v-if="demo.id === 'trade-once'" class="trace-counters">投递 {{ sends }} 次，账本发放 {{ grants }} 笔</p>
      <p v-else-if="demo.id === 'batch-fairness'" class="trace-counters">成功领取 {{ claims }} / 8 次</p>
      <ul v-if="taskStates.length" class="trace-tasks">
        <li v-for="[ref, state] in taskStates" :key="ref">
          <strong>{{ ref }}</strong><span :class="{ delivered: state === '已交付', released: state.includes('返还') }">{{ state }}</span>
        </li>
      </ul>
      <RouterLink v-if="demo.reportId" :to="`/demo/reports/${demo.reportId}`" class="demo-inline-link">查看采集报告</RouterLink>
    </section>

    <section class="trace-events" aria-labelledby="trace-events-title">
      <div class="trace-events-head">
        <h2 id="trace-events-title">原始事件</h2>
        <button v-if="filter" class="btn btn-secondary btn-sm" type="button" @click="filter = null">清除 {{ filter }} 筛选</button>
      </div>
      <p v-if="!filtered.length" class="trace-empty">{{ step ? '当前步骤没有匹配事件。' : '播放或单步推进后显示事件。' }}</p>
      <ol v-else class="trace-event-list">
        <li v-for="event in filtered" :key="event.seq">
          <button type="button" class="trace-event" :aria-current="event.seq === step ? 'step' : undefined" @click="move(event.seq)">
            <span class="trace-event-seq">{{ String(event.seq).padStart(2, '0') }}</span>
            <span><strong>{{ actionLabels[event.action] }}</strong><small>{{ event.service }} / {{ event.ref }} / {{ time(event.at) }}</small></span>
            <code :aria-label="`可用、冻结、消费变化 ${event.delta.join('，')}`">{{ event.delta.map(deltaText).join(' / ') }}</code>
          </button>
        </li>
      </ol>
    </section>
  </div>
</template>

<style scoped>
.trace { display: grid; grid-template-columns: minmax(0, 1.65fr) minmax(0, 1fr); gap: 20px; }
.trace-result { grid-area: 1 / 1; padding: clamp(19px, 3vw, 32px); border-radius: 18px; color: white; background: #242044; }
.trace-result-head { display: flex; justify-content: space-between; gap: 12px; color: #d1caf8; font-size: 13px; font-variant-numeric: tabular-nums; }
.trace-position { margin: 0; }
.trace-result h2 { margin: 9px 0 21px; font-size: clamp(19px, 3vw, 30px); line-height: 1.35; }
.trace-balance { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); margin: 0; padding-top: 17px; border-top: 1px solid #51496a; gap: 8px; }
.trace-balance dt { color: #ded9f6; font-size: 13px; }
.trace-balance dd { margin: 1px 0 0; font-variant-numeric: tabular-nums; font-size: clamp(25px, 4vw, 46px); letter-spacing: -.035em; line-height: 1.25; font-weight: 650; }
.trace-delta { margin-left: 6px; font-size: 13px; color: #c4e8d8; letter-spacing: normal; white-space: nowrap; }
.trace-note { margin: 12px 0 0; color: #ded9f6; font-size: 13px; }
.trace-controls { grid-area: 2 / 1; padding: 0 2px; }
.trace-scrubber { display: flex; align-items: center; gap: 14px; margin: 0 0 10px; font-size: 14px; font-weight: 600; }
.trace-scrubber input { flex: 1; min-width: 0; min-height: 28px; accent-color: var(--brand-primary); }
.trace-buttons { display: flex; flex-wrap: wrap; gap: 8px; }
.trace-buttons select, .trace-link { border: 1px solid var(--border-strong); background: white; border-radius: var(--radius-md); padding: 0 10px; color: var(--text-primary); font: inherit; }
.trace-link { width: 100%; padding-block: 8px; margin-top: 8px; }
.trace-system { grid-area: 1 / 2 / span 2; background: white; border: 1px solid var(--border-subtle); border-radius: 16px; padding: 20px; }
.trace h2:not(#trace-result-title) { margin: 0 0 10px; font-size: 16px; }
.trace-services { display: flex; flex-wrap: wrap; align-items: center; gap: 7px; margin: 14px 0; }
.trace-services button { background: var(--bg-subtle); border: 1px solid var(--border-strong); border-radius: 6px; padding: 6px 9px; color: var(--text-secondary); font: 13px var(--font-mono); cursor: pointer; }
.trace-services button.current { border-color: var(--brand-primary); color: var(--brand-soft-text); }
.trace-services button[aria-pressed="true"] { background: var(--brand-soft); color: var(--brand-soft-text); border-color: var(--brand-primary); }
.trace-edge { color: var(--text-muted); }
.trace-tasks { display: grid; grid-template-columns: repeat(auto-fit, minmax(90px, 1fr)); gap: 7px; list-style: none; padding: 0; margin: 12px 0; }
.trace-tasks li { padding: 8px; border: 1px solid var(--border-subtle); border-radius: 6px; font-size: 12px; }
.trace-tasks li strong { display: block; font: 600 13px var(--font-mono); margin-bottom: 4px; }
.trace-tasks li span { color: var(--text-secondary); }
.trace-tasks li span.delivered { color: var(--tone-success-text); }
.trace-tasks li span.released { color: var(--tone-warning-text); }
.trace-counters { font-size: 14px; color: var(--text-secondary); }
.trace-events { grid-column: 1 / -1; padding: 17px 0 0; border-top: 1px solid var(--border-strong); min-width: 0; }
.trace-events-head { display: flex; align-items: baseline; justify-content: space-between; gap: 8px; }
.trace-event-list { padding: 0; margin: 0; list-style: none; }
.trace-event { display: grid; grid-template-columns: 28px minmax(0, 1fr) auto; align-items: center; gap: 10px; text-align: left; width: 100%; background: transparent; color: inherit; border: 0; border-bottom: 1px solid var(--border-subtle); padding: 10px 6px; font: inherit; cursor: pointer; }
.trace-event[aria-current="step"], .trace-event:hover { background: var(--brand-soft); }
.trace-event strong { display: block; font-size: 14px; font-weight: 600; }
.trace-event small, .trace-event-seq { color: var(--text-secondary); font-size: 12px; }
.trace-event code { font: 12px var(--font-mono); }
.trace-empty { color: var(--text-secondary); font-size: 14px; }
@media (max-width: 730px) {
  .trace { display: flex; flex-direction: column; gap: 15px; }
  .trace-system { padding: 15px; }
  .trace-event { gap: 6px; grid-template-columns: 21px minmax(0, 1fr) auto; }
}
</style>
