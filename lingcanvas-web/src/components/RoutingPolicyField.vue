<script setup lang="ts">
import type { RoutingPolicy } from '@/types/api'
import { routingLabels } from '@/utils/routing'

defineProps<{ id: string; strategies: RoutingPolicy[]; disabled?: boolean }>()
const selected = defineModel<RoutingPolicy>({ required: true })
</script>

<template>
  <div class="routing-field">
    <label :for="id">选路策略</label>
    <select :id="id" v-model="selected" :disabled="disabled" :aria-describedby="`${id}-hint`">
      <option v-for="strategy in strategies" :key="strategy" :value="strategy">{{ routingLabels[strategy] }}</option>
    </select>
    <p :id="`${id}-hint`">成本优先按平台预估成本选路，点数按确认报价结算。</p>
  </div>
</template>

<style scoped>
.routing-field { display: grid; gap: 6px; min-width: 0; }
.routing-field label { font-weight: 600; }
.routing-field select {
  min-height: 42px;
  width: 100%;
  padding: 0 12px;
  color: var(--text-primary);
  background: var(--bg-surface);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-sm);
  font: inherit;
}
.routing-field p { margin: 0; color: var(--text-secondary); font-size: 0.8125rem; }
</style>
