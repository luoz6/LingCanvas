<script setup lang="ts">
import { computed } from 'vue'
import type { RoutingPolicy } from '@/types/api'
import { routingLabels } from '@/utils/routing'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'

const props = defineProps<{ id: string; strategies: RoutingPolicy[]; disabled?: boolean }>()
const selected = defineModel<RoutingPolicy>({ required: true })

const strategyDescriptions: Partial<Record<RoutingPolicy, string>> = {
  FIXED: '按默认绑定渠道稳定调度',
  AUTO: '按实时成本与可用性智能选路'
}

const strategyOptions = computed<StudioSelectOption[]>(() =>
  props.strategies.map((strategy) => ({
    value: strategy,
    label: routingLabels[strategy],
    description: strategyDescriptions[strategy]
  }))
)
</script>

<template>
  <div class="routing-field">
    <label :for="id">选路策略</label>
    <StudioSelect
      :id="id"
      v-model="selected"
      :options="strategyOptions"
      :disabled="disabled"
      :aria-describedby="`${id}-hint`"
      aria-label="选路策略"
    />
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

.routing-field p {
  margin: 0;
  color: var(--text-muted);
  font-size: 12px;
  line-height: 1.5;
}
</style>
