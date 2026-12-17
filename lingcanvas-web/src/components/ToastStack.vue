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
  z-index: 1200;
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
  padding: 10px 14px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 500;
  box-shadow: var(--shadow-modal);
  animation: toast-in 180ms var(--ease-out);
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
