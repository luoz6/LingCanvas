<script setup lang="ts">
import { computed, ref } from 'vue'
import type { Comparison, Variant } from '@/demo/schema'

const props = defineProps<{ comparison: Comparison }>()
const round = ref(0)
const maxRounds = computed(() => Math.max(...props.comparison.variants.map(variant => variant.rounds.length)))
const series = computed(() => props.comparison.variants.map(variant => {
  const visible = variant.rounds.slice(0, round.value)
  return {
    ...variant,
    visible,
    completed: visible.reduce((sum, row) => sum + row.completed, 0),
    throttled: visible.reduce((sum, row) => sum + row.throttled, 0)
  }
}))
const algorithmLabel: Record<Variant['algorithm'], string> = { FIFO: 'FIFO', FAIR: '公平调度', FIXED: '固定并发', AIMD: 'AIMD' }
const rate = (variant: Variant) => `${variant.summary.throttled} / ${variant.summary.submitted}（${(100 * variant.summary.throttled / variant.summary.submitted).toFixed(1)}%）`
const throughput = (variant: Variant) => (variant.summary.completed / variant.rounds.length).toFixed(2)
</script>

<template>
  <div class="comparison">
    <p class="compare-load">{{ comparison.load }}</p>
    <table class="compare-summary">
      <thead>
        <tr><th scope="col">全程指标</th><th v-for="variant in comparison.variants" :key="variant.algorithm" scope="col">{{ algorithmLabel[variant.algorithm] }}</th></tr>
      </thead>
      <tbody>
        <tr><th scope="row">已完成</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ variant.summary.completed }} 项</td></tr>
        <tr><th scope="row">等待 P95</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ variant.summary.waitP95 }} 轮</td></tr>
        <tr><th scope="row">429 次数与比例</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ rate(variant) }}</td></tr>
        <tr><th scope="row">总轮次</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ variant.rounds.length }} 轮</td></tr>
        <tr><th scope="row">每轮平均处理</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ throughput(variant) }} 项</td></tr>
        <tr><th scope="row">调度参数</th><td v-for="variant in comparison.variants" :key="variant.algorithm">{{ variant.parameters }}</td></tr>
      </tbody>
    </table>
    <p class="compare-note">{{ comparison.id === 'fair-vs-fifo' ? '等待 P95 统计 8 个零星用户任务，已完成表示槽位已处理并释放。' : '等待按入队到模拟上游受理的轮数计算。' }}</p>
    <section class="compare-play" aria-labelledby="compare-play-title">
      <header>
        <div>
          <h2 id="compare-play-title">逐轮调度</h2>
          <p>第 {{ round }} / {{ maxRounds }} 轮</p>
        </div>
        <div class="compare-actions">
          <button type="button" class="btn btn-primary" :disabled="round >= maxRounds" @click="round++">下一轮</button>
          <button type="button" class="btn btn-secondary" @click="round = 0">复位</button>
        </div>
      </header>
      <input v-model.number="round" type="range" min="0" :max="maxRounds" aria-label="对照进度" />
      <div v-for="variant in series" :key="variant.algorithm" class="compare-series">
        <div class="compare-series-head">
          <strong>{{ algorithmLabel[variant.algorithm] }}</strong>
          <span>已处理 {{ variant.completed }} 项 · 429 {{ variant.throttled }} 次</span>
        </div>
        <div class="compare-rounds" :style="{ '--rounds': maxRounds }" aria-hidden="true">
          <span v-for="index in maxRounds" :key="index" :data-state="index > variant.rounds.length ? 'none' : index > round ? 'future' :
            variant.rounds[index - 1].throttled ? 'throttle' : variant.rounds[index - 1].subject === 'S' ? 'small' : 'completed'" />
        </div>
        <p v-if="round && round <= variant.visible.length" class="compare-round-text">
          <template v-if="variant.visible[round - 1].subject">
            {{ variant.visible[round - 1].subject === 'S' ? `零星用户领取，等候 ${variant.visible[round - 1].wait} 轮` : '积压任务领取' }}
          </template>
          <template v-else>本轮提交 {{ variant.visible[round - 1].submitted }} 项，完成 {{ variant.visible[round - 1].completed }} 项，429 {{ variant.visible[round - 1].throttled }} 次。</template>
        </p>
        <p v-else-if="round" class="compare-round-text">已结束</p>
      </div>
    </section>
    <details class="compare-raw">
      <summary>逐轮原始序列</summary>
      <div class="compare-raw-cols">
        <ol v-for="variant in comparison.variants" :key="variant.algorithm" :aria-label="algorithmLabel[variant.algorithm]">
          <li v-for="item in variant.rounds" :key="item.seq">
            {{ algorithmLabel[variant.algorithm] }} 第 {{ item.seq }} 轮
            <span v-if="item.subject === 'B'">积压任务</span>
            <span v-else-if="item.subject === 'S'">零星任务，等候 {{ item.wait }} 轮</span>
            <span v-else>提交 {{ item.submitted }}，完成 {{ item.completed }}，429 {{ item.throttled }}</span>
          </li>
        </ol>
      </div>
    </details>
    <RouterLink :to="`/demo/reports/${comparison.reportId}`" class="demo-inline-link">查看采集报告</RouterLink>
  </div>
</template>

<style scoped>
.compare-load, .compare-note { color: var(--text-secondary); line-height: 1.65; }
.compare-load { margin: 0 0 14px; }
.compare-note { font-size: 13px; margin: 9px 0 20px; }
.compare-summary { width: 100%; table-layout: fixed; border-collapse: collapse; background: white; }
.compare-summary th, .compare-summary td { padding: 11px 14px; text-align: left; border-bottom: 1px solid var(--border-subtle); overflow-wrap: anywhere; }
.compare-summary thead th { color: white; background: #242044; }
.compare-summary tbody th { font-size: 14px; font-weight: 600; }
.compare-summary td { font-size: 14px; font-variant-numeric: tabular-nums; }
.compare-play { border: 1px solid var(--border-subtle); background: white; padding: 18px; border-radius: 14px; }
.compare-play header, .compare-series-head, .compare-actions { display: flex; gap: 8px; align-items: center; justify-content: space-between; }
.compare-play h2 { font-size: 17px; margin: 0; }
.compare-play header p, .compare-round-text { font-size: 13px; color: var(--text-secondary); margin: 4px 0; }
.compare-play input { display: block; width: 100%; accent-color: var(--brand-primary); min-height: 28px; margin: 10px 0; }
.compare-series + .compare-series { margin-top: 16px; }
.compare-series-head { margin-bottom: 6px; font-size: 14px; flex-wrap: wrap; }
.compare-rounds { display: grid; gap: 3px; grid-template-columns: repeat(var(--rounds), minmax(0, 1fr)); }
.compare-rounds span { height: 12px; border-radius: 3px; background: var(--bg-muted); }
.compare-rounds span[data-state="completed"] { background: var(--brand-primary); }
.compare-rounds span[data-state="small"] { background: var(--tone-success-text); }
.compare-rounds span[data-state="throttle"] { background: var(--tone-warning-text); }
.compare-rounds span[data-state="none"] { background: transparent; }
.compare-raw { margin: 16px 0; font-size: 14px; }
.compare-raw summary { cursor: pointer; }
.compare-raw-cols { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.compare-raw li { padding-block: 4px; }
.compare-raw li span { display: block; color: var(--text-secondary); }
@media (max-width: 600px) {
  .compare-summary th, .compare-summary td { padding: 8px; font-size: 12px; }
  .compare-play { padding: 12px; }
}
</style>
