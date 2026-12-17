<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { PhArrowLeft, PhCirclesThreePlus, PhGraph } from '@phosphor-icons/vue'
import DemoTrace from '@/components/DemoTrace.vue'
import DemoComparison from '@/components/DemoComparison.vue'
import { loadEntry, loadManifest } from '@/demo/load'
import { sourceLabels, type Comparison, type DemoCase, type Manifest, type Report } from '@/demo/schema'

const route = useRoute()
const manifest = shallowRef<Manifest>()
const trace = shallowRef<DemoCase>()
const comparison = shallowRef<Comparison>()
const report = shallowRef<Report>()
const manifestError = ref(false)
const entryError = ref(false)
const retry = ref(0)
const kind = computed(() => route.path === '/demo/scheduling' ? 'comparisons' : route.path.startsWith('/demo/reports/') ? 'reports' : 'cases')
const selected = computed(() => {
  if (kind.value === 'reports') return String(route.params.reportId ?? '')
  if (kind.value === 'cases') return String(route.params.caseId ?? 'batch-partial')
  return typeof route.query.load === 'string' ? route.query.load : 'fair-vs-fifo'
})
const choices = computed(() => manifest.value?.[kind.value] ?? [])
const current = computed(() => choices.value.find(entry => entry.id === selected.value))
const loaded = computed(() => trace.value ?? comparison.value ?? report.value)
const source = computed(() => {
  if (report.value?.verdict === 'UNVERIFIED') return '未验证'
  return loaded.value ? sourceLabels[loaded.value.source] : ''
})
const pathFor = (id: string) => kind.value === 'cases' ? `/demo/traces/${id}`
  : kind.value === 'reports' ? `/demo/reports/${id}` : `/demo/scheduling?load=${id}`

watch(retry, (_, __, cleanup) => {
  if (manifest.value) return
  const request = new AbortController()
  cleanup(() => request.abort())
  manifestError.value = false
  void loadManifest(request.signal).then(value => {
    if (!request.signal.aborted) manifest.value = value
  }).catch(() => {
    if (!request.signal.aborted) manifestError.value = true
  })
}, { immediate: true })

watch([manifest, kind, selected, retry], async ([index, key, id], _, cleanup) => {
  trace.value = comparison.value = report.value = undefined
  entryError.value = false
  if (!index) return
  const request = new AbortController()
  cleanup(() => request.abort())
  try {
    if (key === 'cases') {
      const data = await loadEntry(index, key, id, request.signal)
      if (!request.signal.aborted) trace.value = data
    } else if (key === 'comparisons') {
      const data = await loadEntry(index, key, id, request.signal)
      if (!request.signal.aborted) comparison.value = data
    } else {
      const data = await loadEntry(index, key, id, request.signal)
      if (!request.signal.aborted) report.value = data
    }
  } catch {
    if (!request.signal.aborted) entryError.value = true
  }
}, { immediate: true })
</script>

<template>
  <div class="demo-shell">
    <header class="demo-top">
      <div class="demo-top-inner">
        <RouterLink to="/" class="demo-home"><PhArrowLeft :size="16" />灵绘首页</RouterLink>
        <nav aria-label="演示导航">
          <RouterLink to="/demo" :aria-current="kind === 'cases' ? 'page' : undefined">案例回放</RouterLink>
          <RouterLink to="/demo/scheduling" :aria-current="kind === 'comparisons' ? 'page' : undefined">调度对照</RouterLink>
          <RouterLink to="/demo/reports/fair-dispatch" :aria-current="kind === 'reports' ? 'page' : undefined">报告</RouterLink>
        </nav>
      </div>
    </header>

    <main class="demo-main">
      <header class="demo-heading">
        <div>
          <h1>{{ kind === 'cases' ? '技术演示' : kind === 'comparisons' ? '调度对照' : '验证报告' }}</h1>
          <p v-if="kind === 'cases'">从受理到结算，逐步查看任务、服务与点数变化。</p>
          <p v-else-if="kind === 'comparisons'">用相同负载比较两种策略，查看每一轮的取舍。</p>
        </div>
        <PhCirclesThreePlus v-if="kind === 'cases'" class="demo-heading-icon" :size="35" aria-hidden="true" />
        <PhGraph v-else-if="kind === 'comparisons'" class="demo-heading-icon" :size="35" aria-hidden="true" />
      </header>
      <div v-if="manifestError" class="notice-banner danger" role="alert">
        演示目录暂时无法读取。<button type="button" class="btn btn-secondary btn-sm" @click="retry++">重新加载</button>
      </div>
      <div v-else-if="!manifest" role="status" class="demo-loading">正在读取演示目录…</div>
      <div v-else class="demo-layout">
        <aside class="demo-index" aria-label="演示记录">
          <h2>{{ kind === 'cases' ? '选择案例' : kind === 'comparisons' ? '选择负载' : '选择报告' }}</h2>
          <RouterLink v-for="item in choices" :key="item.id" :to="pathFor(item.id)"
            :aria-current="item.id === selected ? 'page' : undefined">{{ item.title }}</RouterLink>
          <p v-if="kind === 'cases'" class="demo-index-note">无需登录。回放仅使用静态样本。</p>
        </aside>
        <article class="demo-detail" aria-labelledby="demo-entry-title">
          <header class="demo-detail-head">
            <h2 id="demo-entry-title">{{ current?.title ?? '记录未找到' }}</h2>
            <span v-if="source" class="demo-source" :class="{ measured: loaded?.source === 'ISOLATED_TEST' }">{{ source }}</span>
          </header>
          <div v-if="entryError" class="notice-banner danger" role="alert">
            {{ current ? '该文件不可用或未通过校验。可重试或选择其他记录。' : '请选择目录中已发布的记录。' }}
            <button v-if="current" type="button" class="btn btn-secondary btn-sm" @click="retry++">重新读取</button>
          </div>
          <DemoTrace v-else-if="trace" :key="route.path" :demo="trace" />
          <DemoComparison v-else-if="comparison" :key="comparison.id" :comparison="comparison" />
          <div v-else-if="report" class="demo-report">
            <dl>
              <div><dt>样本时间</dt><dd>{{ report.recordedAt ?? '未采集' }}</dd></div>
              <div><dt>Git 基线</dt><dd><code>{{ report.commit ?? '未采集' }}</code></dd></div>
              <div><dt>环境</dt><dd>{{ report.environment }}</dd></div>
              <div><dt>输入</dt><dd>{{ report.workload }}</dd></div>
            </dl>
            <section>
              <h3>样本与结果</h3>
              <ul v-if="report.samples.length || report.metrics.length">
                <li v-for="item in [...report.samples, ...report.metrics]" :key="item">{{ item }}</li>
              </ul>
              <p v-else>未验证</p>
            </section>
            <section>
              <h3>失败样本</h3>
              <ul v-if="report.failures.length"><li v-for="item in report.failures" :key="item">{{ item }}</li></ul>
              <p v-else>未采集</p>
            </section>
            <section>
              <h3>限制</h3>
              <ul><li v-for="item in report.limitations" :key="item">{{ item }}</li></ul>
            </section>
            <section v-if="report.commands.length">
              <h3>复现命令</h3>
              <pre v-for="command in report.commands" :key="command"><code>{{ command }}</code></pre>
            </section>
          </div>
          <p v-else class="demo-loading" role="status">正在校验演示文件…</p>
        </article>
      </div>
    </main>
  </div>
</template>

<style>
.demo-inline-link { color: var(--brand-soft-text); font-size: 14px; font-weight: 600; text-decoration: underline; text-underline-offset: 3px; }
</style>

<style scoped>
.demo-shell { min-height: 100dvh; background: var(--bg-canvas); }
.demo-top { background: var(--bg-surface); border-bottom: 1px solid var(--border-subtle); }
.demo-top-inner, .demo-main { margin-inline: auto; max-width: 1220px; padding-inline: clamp(16px, 4vw, 44px); }
.demo-top-inner { display: flex; min-height: 62px; align-items: center; justify-content: space-between; gap: 12px; }
.demo-home { display: inline-flex; align-items: center; gap: 7px; font-weight: 650; white-space: nowrap; }
.demo-top nav { display: flex; align-items: center; gap: clamp(10px, 2vw, 24px); }
.demo-top a { color: var(--text-secondary); font-size: 14px; text-decoration: none; }
.demo-top a[aria-current="page"] { color: var(--brand-soft-text); font-weight: 650; }
.demo-main { padding-block: clamp(18px, 4vw, 42px) 60px; }
.demo-heading { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: clamp(17px, 3vw, 28px); padding-bottom: 17px; border-bottom: 1px solid var(--border-strong); }
.demo-heading h1 { font-size: clamp(28px, 4vw, 43px); letter-spacing: -.044em; margin: 0; line-height: 1.22; }
.demo-heading p { margin: 6px 0 0; font-size: 14px; color: var(--text-secondary); }
.demo-heading-icon { color: var(--brand-primary); flex: 0 0 auto; }
.demo-layout { display: grid; grid-template-columns: minmax(156px, 200px) minmax(0, 1fr); gap: clamp(15px, 3vw, 30px); }
.demo-index h2 { margin: 0 0 9px; font-size: 14px; font-weight: 650; }
.demo-index a { display: block; color: var(--text-secondary); border-left: 2px solid var(--border-strong); padding: 9px 10px; font-size: 14px; text-decoration: none; }
.demo-index a[aria-current="page"] { border-color: var(--brand-primary); color: var(--brand-soft-text); background: var(--brand-soft); font-weight: 650; }
.demo-index a:hover { text-decoration: underline; text-underline-offset: 3px; }
.demo-index-note { font-size: 12px; color: var(--text-secondary); margin: 12px 0 0; }
.demo-detail { min-width: 0; }
.demo-detail-head { display: flex; gap: 10px; align-items: center; margin: 0 0 12px; flex-wrap: wrap; }
.demo-detail-head h2 { margin: 0; font-size: clamp(20px, 3vw, 26px); line-height: 1.3; }
.demo-source { display: inline-block; background: var(--brand-soft); color: var(--brand-soft-text); border: 1px solid var(--brand-soft-border); border-radius: var(--radius-pill); padding: 2px 9px; font-size: 12px; font-weight: 650; }
.demo-source.measured { color: var(--tone-success-text); background: var(--tone-success-bg); border-color: var(--tone-success-border); }
.demo-loading { min-height: 90px; margin: 0; color: var(--text-secondary); }
.demo-report { padding: 16px 20px; background: white; border: 1px solid var(--border-subtle); border-radius: 14px; }
.demo-report dl { margin: 0; }
.demo-report dl div { display: grid; grid-template-columns: 100px minmax(0, 1fr); gap: 8px; padding: 9px 0; border-bottom: 1px solid var(--border-subtle); }
.demo-report dt { font-weight: 650; }
.demo-report dd { margin: 0; overflow-wrap: anywhere; }
.demo-report h3 { margin: 17px 0 4px; font-size: 16px; }
.demo-report ul { margin: 0; padding-left: 1.2rem; }
.demo-report p { margin: 0; }
.demo-report li, .demo-report dd { color: var(--text-secondary); overflow-wrap: anywhere; }
.demo-report pre { padding: 12px; margin: 5px 0 0; background: var(--bg-muted); white-space: pre-wrap; overflow-wrap: anywhere; }
@media (prefers-reduced-motion: reduce) {
  .demo-shell :deep(.btn) { transition: none; transform: none; }
}
@media (max-width: 730px) {
  .demo-layout { display: block; }
  .demo-index { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; margin-bottom: 17px; }
  .demo-index h2 { width: 100%; margin: 0; }
  .demo-index a { border: 1px solid var(--border-strong); border-radius: 6px; padding: 5px 8px; font-size: 12px; }
  .demo-index-note { width: 100%; margin: 2px 0 0; }
  .demo-report { padding: 12px; }
  .demo-report dl div { grid-template-columns: 70px minmax(0, 1fr); }
}
</style>
