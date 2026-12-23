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
.routing-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.routing-field label {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}

.routing-field select {
  min-height: 40px;
  width: 100%;
  padding: 0 12px;
  color: var(--text-primary);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: 10px;
  font: inherit;
  font-size: 13.5px;
}

.routing-field select:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.routing-field p {
  margin: 0;
  color: var(--text-muted);
  font-size: 12px;
  line-height: 1.5;
}
</style>
