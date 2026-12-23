<script setup lang="ts">
import { PhLinkSimple, PhUsersThree } from '@phosphor-icons/vue'

defineProps<{ community?: boolean }>()
</script>

<template>
  <div class="share-option">
    <PhUsersThree v-if="community" class="option-icon community" weight="duotone" :size="21" />
    <PhLinkSimple v-else class="option-icon" :size="21" />
    <div>
      <h3><slot name="title" /></h3>
      <p><slot name="description" /></p>
    </div>
    <slot />
  </div>
</template>

<style scoped>
.share-option {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  padding: 13px 14px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}
.option-icon {
  box-sizing: content-box;
  padding: 8px;
  color: var(--text-secondary);
  background: var(--bg-subtle);
  border-radius: 10px;
}
.community { color: var(--text-primary); background: var(--bg-subtle); }
h3 { margin: 0; font-size: 13.5px; line-height: 1.45; font-weight: 650; color: var(--text-primary); overflow-wrap: anywhere; }
p { margin: 2px 0 0; color: var(--text-muted); font-size: 12px; line-height: 1.45; }
:slotted(.btn) { min-width: 82px; padding-inline: 12px; }
@container (max-width: 312px) {
  .share-option { gap: 8px; padding: 11px; }
  :slotted(.btn) { min-width: 74px; padding-inline: 8px; }
  p { font-size: 12px; }
  .option-icon { padding: 7px; }
}
@container (max-width: 272px) {
  .share-option { grid-template-columns: minmax(0, 1fr) auto; }
  .option-icon { display: none; }
}
</style>
