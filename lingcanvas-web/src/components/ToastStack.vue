<script setup lang="ts">
import { PhCheckCircle, PhInfo, PhWarningCircle, PhXCircle } from '@phosphor-icons/vue'
import { useUiStore } from '@/stores/ui'

const uiStore = useUiStore()
</script>

<template>
  <Teleport to="body">
    <div class="toast-stack" aria-live="polite" aria-atomic="true">
      <div v-for="t in uiStore.toasts" :key="t.id" class="toast-item" :class="t.tone">
        <PhCheckCircle v-if="t.tone === 'success'" :size="17" weight="fill" />
        <PhWarningCircle v-else-if="t.tone === 'warning'" :size="17" weight="fill" />
        <PhXCircle v-else-if="t.tone === 'danger'" :size="17" weight="fill" />
        <PhInfo v-else :size="17" weight="fill" />
        <span>{{ t.message }}</span>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.toast-stack {
  position: fixed;
  top: 76px;
  right: 20px;
  z-index: var(--z-toast);
  display: flex;
  flex-direction: column;
  gap: 8px;
  pointer-events: none;
  max-width: 360px;
}

.toast-item {
  pointer-events: auto;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 11px 16px;
  border-radius: 14px;
  border: 1px solid var(--glass-border);
  background: var(--glass-bg-strong);
  backdrop-filter: blur(18px) saturate(180%);
  -webkit-backdrop-filter: blur(18px) saturate(180%);
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 550;
  box-shadow: var(--shadow-modal), inset 0 1px 0 rgba(255, 255, 255, 0.08);
  animation: toast-in 200ms var(--ease-out);
}

@media (prefers-reduced-transparency: reduce) {
  .toast-item {
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
    background: var(--bg-surface);
  }
}

.toast-item.success {
  background: var(--tone-success-bg);
  border-color: var(--tone-success-border);
  color: var(--tone-success-text);
}

.toast-item.warning {
  background: var(--tone-warning-bg);
  border-color: var(--tone-warning-border);
  color: var(--tone-warning-text);
}

.toast-item.danger {
  background: var(--tone-danger-bg);
  border-color: var(--tone-danger-border);
  color: var(--tone-danger-text);
}

@keyframes toast-in {
  from {
    opacity: 0;
    transform: translateY(-6px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@media (max-width: 768px) {
  .toast-stack {
    left: 16px;
    right: 16px;
    max-width: none;
  }
}
</style>
