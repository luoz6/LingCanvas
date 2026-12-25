<script setup lang="ts">
import { computed } from 'vue'
import { PhArrowUpRight, PhCheck, PhX } from '@phosphor-icons/vue'
import type { ApiTaskView } from '@/types/api'
import { formatLocalDateTime } from '@/utils/format'

const props = defineProps<{ task: ApiTaskView }>()

const returned = computed(() => ['FAILED', 'CANCELLED'].includes(props.task.status))
const inProgress = computed(() =>
  ['QUEUED', 'SUBMITTING', 'RUNNING', 'DELIVERING', 'UNKNOWN'].includes(props.task.status)
)

const steps = computed(() => {
  if (returned.value) {
    return ['任务受理', props.task.status === 'FAILED' ? '生成失败' : '已取消', '算力返还']
  }
  if (props.task.status === 'UNKNOWN') {
    return ['任务受理', '核对结果', '等待结算']
  }
  return ['任务受理', '模型生成', '作品交付', '算力结算']
})

const index = computed(
  () =>
    ({
      QUEUED: 0,
      SUBMITTING: 1,
      RUNNING: 1,
      DELIVERING: 2,
      UNKNOWN: 1,
      FAILED: 2,
      CANCELLED: 2,
      SUCCEEDED: 3
    })[props.task.status]
)

const fullTime = computed(() => formatLocalDateTime(props.task.createdAt))
const compactTime = computed(() => {
  const full = fullTime.value
  // Show "MM-DD HH:mm" when formatted as "YYYY-MM-DD HH:mm"
  return full.length >= 16 ? full.slice(5, 16) : full
})
</script>

<template>
  <div class="progress-ribbon" :class="{ active: inProgress, failed: returned, done: task.status === 'SUCCEEDED' }">
    <ol class="step-list" aria-label="任务进度">
      <li
        v-for="(step, i) in steps"
        :key="step"
        class="step-item"
        :class="{
          reached: i <= index,
          completed: (i < index && !returned) || (i === index && task.status === 'SUCCEEDED') || (returned && i === 0),
          running: i === index && inProgress,
          errored: returned && i === 1,
          refunded: returned && i === 2
        }"
        :aria-current="i === index ? 'step' : undefined"
      >
        <span v-if="i > 0" class="step-connector" :class="{ lit: i <= index, flowing: i === index && inProgress }" aria-hidden="true" />
        <span class="step-node" aria-hidden="true">
          <PhCheck
            v-if="(i < index && !returned) || (i === index && task.status === 'SUCCEEDED') || (returned && i !== 1)"
            :size="10"
            weight="bold"
          />
          <PhX v-else-if="returned && i === 1" :size="10" weight="bold" />
          <span v-else-if="i === index && inProgress" class="node-pulse" />
          <span v-else class="node-dot" />
        </span>
        <span class="step-text">{{ step }}</span>
      </li>
    </ol>

    <div class="ribbon-meta tabular-nums">
      <span class="meta-time" :title="`${fullTime} 提交`">{{ compactTime }} 提交</span>
      <span class="meta-sep" aria-hidden="true" />
      <RouterLink
        class="ledger-chip"
        :to="{ path: '/credits', query: { tab: 'ledger', task: task.taskId } }"
      >
        <span>{{ returned ? '已返还' : task.status === 'SUCCEEDED' ? '已消费' : '冻结中' }} {{ task.costCredits }} 点 · 查看流水</span>
        <PhArrowUpRight :size="12" weight="bold" aria-hidden="true" />
      </RouterLink>
    </div>
  </div>
</template>

<style scoped>
.progress-ribbon {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px 16px;
  flex-wrap: wrap;
  min-height: 38px;
  padding: 6px 10px 6px 13px;
  background: rgba(255, 255, 255, 0.86);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border: 1px solid rgba(24, 24, 27, 0.08);
  border-radius: 11px;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.92),
    0 2px 8px rgba(15, 23, 42, 0.04);
  font-size: 12px;
  color: var(--text-secondary);
}

.step-list {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  list-style: none;
  gap: 0;
  padding: 0;
  margin: 0;
}

.step-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--text-muted);
  font-weight: 500;
  white-space: nowrap;
}

.step-connector {
  position: relative;
  width: 18px;
  height: 1.5px;
  margin: 0 7px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.12);
  overflow: hidden;
  flex-shrink: 0;
}

.step-connector.lit {
  background: rgba(22, 115, 93, 0.35);
}

.progress-ribbon.failed .step-connector.lit {
  background: rgba(160, 70, 35, 0.32);
}

.step-connector.flowing {
  background: linear-gradient(
    90deg,
    rgba(22, 115, 93, 0.18) 0%,
    #16735d 55%,
    rgba(22, 115, 93, 0.18) 100%
  );
  background-size: 220% 100%;
  animation: connector-flow 1.4s linear infinite;
}

.step-node {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  display: inline-grid;
  place-items: center;
  flex-shrink: 0;
  background: rgba(24, 24, 27, 0.05);
  border: 1px solid rgba(24, 24, 27, 0.1);
  color: var(--text-muted);
}

.step-item.completed .step-node {
  background: #e6f4ee;
  border-color: rgba(22, 115, 93, 0.25);
  color: #16735d;
}

.step-item.running .step-node {
  background: rgba(22, 115, 93, 0.12);
  border-color: rgba(22, 115, 93, 0.38);
}

.step-item.errored .step-node {
  background: var(--tone-danger-bg);
  border-color: var(--tone-danger-border);
  color: var(--tone-danger-text);
}

.step-item.refunded .step-node {
  background: rgba(24, 24, 27, 0.07);
  border-color: rgba(24, 24, 27, 0.14);
  color: var(--text-secondary);
}

.node-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: rgba(24, 24, 27, 0.24);
}

.node-pulse {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #16735d;
  animation: node-breathe 1.3s ease-in-out infinite;
}

.step-text {
  line-height: 1.2;
}

.step-item.reached {
  color: var(--text-primary);
}

.step-item[aria-current='step'] .step-text {
  font-weight: 620;
}

.progress-ribbon.done .step-item.completed {
  color: var(--text-secondary);
}

.progress-ribbon.done .step-item[aria-current='step'] {
  color: var(--text-primary);
}

.ribbon-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
  flex-shrink: 0;
}

.meta-time {
  font-size: 11.5px;
  color: var(--text-muted);
  white-space: nowrap;
}

.meta-sep {
  width: 1px;
  height: 12px;
  background: var(--border-default);
}

.ledger-chip {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  min-height: 24px;
  padding: 0 8px;
  border-radius: 7px;
  background: rgba(24, 24, 27, 0.04);
  border: 1px solid rgba(24, 24, 27, 0.06);
  color: var(--text-primary);
  font-size: 11.5px;
  font-weight: 560;
  white-space: nowrap;
  transition: background-color 140ms var(--ease-out), border-color 140ms var(--ease-out);
}

.ledger-chip:hover {
  background: rgba(24, 24, 27, 0.08);
  border-color: rgba(24, 24, 27, 0.14);
}

@keyframes connector-flow {
  0% { background-position: 200% 0; }
  100% { background-position: -20% 0; }
}

@keyframes node-breathe {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.4; transform: scale(0.75); }
}

@media (prefers-reduced-motion: reduce) {
  .step-connector.flowing,
  .node-pulse {
    animation: none !important;
  }
}

@media (max-width: 720px) {
  .progress-ribbon {
    padding: 8px 10px;
    gap: 8px;
  }
  .step-connector {
    width: 10px;
    margin: 0 4px;
  }
  .ribbon-meta {
    margin-left: 0;
    width: 100%;
    justify-content: space-between;
  }
  .meta-sep {
    display: none;
  }
}
</style>
