<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { PhX } from '@phosphor-icons/vue'

const props = withDefaults(
  defineProps<{
    open: boolean
    title: string
    message: string
    confirmLabel?: string
    cancelLabel?: string
    danger?: boolean
    loading?: boolean
  }>(),
  {
    confirmLabel: '确认',
    cancelLabel: '取消',
    danger: false,
    loading: false
  }
)

const emit = defineEmits<{
  (e: 'confirm'): void
  (e: 'cancel'): void
}>()

const confirmBtnRef = ref<HTMLButtonElement | null>(null)
let lastFocused: HTMLElement | null = null

watch(
  () => props.open,
  async (isOpen) => {
    if (isOpen) {
      lastFocused = document.activeElement as HTMLElement | null
      await nextTick()
      confirmBtnRef.value?.focus()
    } else if (lastFocused) {
      lastFocused.focus()
      lastFocused = null
    }
  }
)
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="modal-backdrop"
      role="dialog"
      aria-modal="true"
      @click.self="emit('cancel')"
      @keydown.esc="emit('cancel')"
    >
      <div class="modal-card">
        <div class="confirm-head">
          <h3 class="confirm-title">{{ title }}</h3>
          <button type="button" class="close-btn" aria-label="关闭弹窗" @click="emit('cancel')">
            <PhX :size="18" />
          </button>
        </div>
        <div class="confirm-body">
          <p class="confirm-msg">{{ message }}</p>
          <slot />
        </div>
        <div class="confirm-foot">
          <button type="button" class="btn btn-secondary" :disabled="loading" @click="emit('cancel')">
            {{ cancelLabel }}
          </button>
          <button
            ref="confirmBtnRef"
            type="button"
            class="btn"
            :class="danger ? 'btn-danger' : 'btn-primary'"
            :disabled="loading"
            @click="emit('confirm')"
          >
            {{ loading ? '处理中…' : confirmLabel }}
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.confirm-head {
  padding: 20px 24px 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.confirm-title {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
}

.close-btn {
  width: 34px;
  height: 34px;
  border-radius: var(--radius-md);
  border: none;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.close-btn:hover {
  background: var(--bg-canvas);
  color: var(--text-primary);
}

.confirm-body {
  padding: 4px 24px 20px;
}

.confirm-msg {
  margin: 0;
  font-size: 14px;
  color: var(--text-secondary);
  line-height: 1.65;
}

.confirm-foot {
  padding: 14px 24px 20px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
  gap: 10px;
}
</style>
