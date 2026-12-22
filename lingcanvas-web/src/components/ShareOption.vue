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
}
.option-icon {
  box-sizing: content-box;
  padding: 9px;
  color: var(--text-secondary);
  background: var(--bg-muted);
  border-radius: 12px;
}
.community { color: var(--brand-primary); background: var(--brand-soft); }
h3 { margin: 0; font-size: 14px; line-height: 1.5; font-weight: 600; overflow-wrap: anywhere; }
p { margin: 2px 0 0; color: var(--text-muted); font-size: 13px; line-height: 1.5; }
:slotted(.btn) { min-width: 88px; padding-inline: 12px; }
@container (max-width: 312px) {
  .share-option { gap: 8px; }
  :slotted(.btn) { min-width: 78px; padding-inline: 8px; }
  p { font-size: 12px; }
  .option-icon { padding: 7px; }
}
@container (max-width: 272px) {
  .share-option { grid-template-columns: minmax(0, 1fr) auto; }
  .option-icon { display: none; }
}
</style>
