<script setup lang="ts">
import { computed } from 'vue'
import type { ApiTaskView } from '@/types/api'
import { formatLocalDateTime } from '@/utils/format'

const props = defineProps<{ task: ApiTaskView }>()
const returned = computed(() => ['FAILED','CANCELLED'].includes(props.task.status))
const steps = computed(() => {
  if (returned.value) return ['任务受理', props.task.status === 'FAILED' ? '生成失败' : '已取消', '算力返还']
  if (props.task.status === 'UNKNOWN') return ['任务受理', '核对结果', '等待结算']
  return ['任务受理', '模型生成', '作品交付', '算力结算']
})
const index = computed(() => ({ QUEUED:0, SUBMITTING:1, RUNNING:1, DELIVERING:2,
  UNKNOWN:1, FAILED:2, CANCELLED:2, SUCCEEDED:3 })[props.task.status])
</script>

<template>
  <div class="progress">
    <ol aria-label="任务进度">
      <li v-for="(step, i) in steps" :key="step" :class="{ reached:i <= index }" :aria-current="i === index ? 'step' : undefined">{{ step }}</li>
    </ol>
    <div class="summary">
      <span>{{ formatLocalDateTime(task.createdAt) }} 提交</span>
      <RouterLink :to="{ path:'/credits', query:{ tab:'ledger', task:task.taskId } }">
        {{ returned ? '已返还' : task.status === 'SUCCEEDED' ? '已消费' : '冻结中' }} {{ task.costCredits }} 点 · 查看流水
      </RouterLink>
    </div>
  </div>
</template>

<style scoped>
.progress { font-size:13px; color:var(--text-secondary); }
ol { display:flex; list-style:none; gap:4px; padding:0; margin:0 0 10px; }
li { flex:1; text-align:center; border-top:4px solid #e6e6f0; padding-top:6px; }
.reached { border-color:var(--brand-primary); color:var(--brand-primary); }
[aria-current] { font-weight:700; }
.summary { display:flex; flex-wrap:wrap; justify-content:space-between; gap:5px; }
a { color:var(--brand-primary); }
@media(max-width:420px) { .progress { font-size:12px; } }
</style>
