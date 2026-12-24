import { defineStore } from 'pinia'
import { onScopeDispose, reactive, ref } from 'vue'
import type { ToastItem, ToastTone } from '@/types/api'

const TOAST_DURATION_MS = 3200

export const useUiStore = defineStore('ui', () => {
  const toasts = ref<ToastItem[]>([])
  const toastTimers = new Map<string, number>()
  const loginModal = reactive<{
    open: boolean
    reason: string
    onSuccess: (() => void) | null
    keepRoute: boolean
    returnTo: string | null
  }>({
    open: false,
    reason: '登录后可查看模型报价、保存作品与收藏喜欢的画作。',
    onSuccess: null,
    keepRoute: false,
    returnTo: null
  })

  function scheduleToastRemoval(id: string): void {
    const existingTimer = toastTimers.get(id)
    if (existingTimer !== undefined) {
      window.clearTimeout(existingTimer)
    }
    const timer = window.setTimeout(() => {
      toastTimers.delete(id)
      toasts.value = toasts.value.filter((item) => item.id !== id)
    }, TOAST_DURATION_MS)
    toastTimers.set(id, timer)
  }

  function pushToast(message: string, tone: ToastTone = 'neutral'): void {
    const existing = toasts.value.find((item) => item.message === message)
    if (existing) {
      existing.tone = tone
      scheduleToastRemoval(existing.id)
      return
    }
    const id = `toast-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`
    toasts.value.push({ id, message, tone })
    scheduleToastRemoval(id)
  }

  onScopeDispose(() => {
    for (const timer of toastTimers.values()) {
      window.clearTimeout(timer)
    }
    toastTimers.clear()
  })

  function openLoginModal(
    reason?: string,
    onSuccess?: () => void,
    options?: { keepRoute?: boolean; returnTo?: string }
  ): void {
    loginModal.reason = reason || '登录后可查看模型报价、保存作品与收藏喜欢的画作。'
    loginModal.onSuccess = onSuccess ?? null
    loginModal.keepRoute = Boolean(options?.keepRoute || onSuccess)
    loginModal.returnTo = options?.returnTo ?? null
    loginModal.open = true
  }

  function closeLoginModal(): void {
    loginModal.open = false
    loginModal.onSuccess = null
    loginModal.keepRoute = false
    loginModal.returnTo = null
  }

  function completeLoginModal(): void {
    const cb = loginModal.onSuccess
    loginModal.open = false
    loginModal.onSuccess = null
    loginModal.keepRoute = false
    loginModal.returnTo = null
    if (cb) cb()
  }

  const studioModal = ref<'ideas' | 'recent' | 'batches' | 'new-creation' | null>(null)

  function openStudioModal(name: 'ideas' | 'recent' | 'batches' | 'new-creation'): void {
    studioModal.value = name
  }

  function closeStudioModal(): void {
    studioModal.value = null
  }

  return {
    toasts,
    loginModal,
    studioModal,
    pushToast,
    openLoginModal,
    closeLoginModal,
    completeLoginModal,
    openStudioModal,
    closeStudioModal
  }
})
