import { defineStore } from 'pinia'
import { reactive, ref } from 'vue'
import type { ToastItem, ToastTone } from '@/types/api'

export const useUiStore = defineStore('ui', () => {
  const toasts = ref<ToastItem[]>([])
  const loginModal = reactive<{
    open: boolean
    reason: string
    onSuccess: (() => void) | null
  }>({
    open: false,
    reason: '登录后可查看模型报价、保存作品与收藏喜欢的画作。',
    onSuccess: null
  })

  function pushToast(message: string, tone: ToastTone = 'neutral'): void {
    const id = `toast-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`
    toasts.value.push({ id, message, tone })
    window.setTimeout(() => {
      toasts.value = toasts.value.filter((item) => item.id !== id)
    }, 3200)
  }

  function openLoginModal(reason?: string, onSuccess?: () => void): void {
    loginModal.reason = reason || '登录后可查看模型报价、保存作品与收藏喜欢的画作。'
    loginModal.onSuccess = onSuccess ?? null
    loginModal.open = true
  }

  function closeLoginModal(): void {
    loginModal.open = false
    loginModal.onSuccess = null
  }

  function completeLoginModal(): void {
    const cb = loginModal.onSuccess
    loginModal.open = false
    loginModal.onSuccess = null
    if (cb) cb()
  }

  return {
    toasts,
    loginModal,
    pushToast,
    openLoginModal,
    closeLoginModal,
    completeLoginModal
  }
})
