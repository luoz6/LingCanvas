import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import {
  loginViaBff,
  registerEmailViaBff,
  registerViaBff,
  sendEmailCodeViaBff,
  type EmailRegisterCredentials,
  type LoginCredentials,
  type PhoneCredentials
} from '@/api/auth'
import { ApiError, configureHttpAuth } from '@/api/http'
import type { AuthSession } from '@/types/api'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { maskMobile } from '@/utils/format'
import { useCreationStore, type PendingTaskSubmission } from './creation'
import { useCreditsStore } from './credits'
import { useFavoritesStore } from './favorites'
import { useMediaStore } from './media'
import { useUiStore } from './ui'
import { useBatchDraftStore } from './batchDraft'

const SESSION_STORAGE_KEY = 'lingcanvas.session.v1'

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
const MOBILE_RE = /^1[0-9]{10}$/

function loadStoredSession(): AuthSession | null {
  try {
    const raw = sessionStorage.getItem(SESSION_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<AuthSession>
    if (parsed.code && parsed.token && parsed.userId && parsed.mobile
      && (MOBILE_RE.test(parsed.mobile) || EMAIL_RE.test(parsed.mobile))) {
      return {
        userId: String(parsed.userId),
        code: String(parsed.code),
        token: String(parsed.token),
        mobile: parsed.mobile,
        maskedLabel: maskMobile(parsed.mobile)
      }
    }
    return null
  } catch {
    return null
  }
}

function saveStoredSession(session: AuthSession | null): void {
  try {
    if (!session) {
      sessionStorage.removeItem(SESSION_STORAGE_KEY)
    } else {
      sessionStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify(session))
    }
  } catch {
    // ignore storage errors
  }
}

export const useAuthStore = defineStore('auth', () => {
  const uiStore = useUiStore()
  const creditsStore = useCreditsStore()
  const creationStore = useCreationStore()
  const favoritesStore = useFavoritesStore()
  const mediaStore = useMediaStore()
  const batchDraftStore = useBatchDraftStore()

  const session = ref<AuthSession | null>(loadStoredSession())
  let initialized = false
  let suspendedSubmission: { userId: string; snapshot: PendingTaskSubmission } | undefined

  const isLoggedIn = computed(() => Boolean(session.value?.token && session.value?.code))

  function clearUserStores(clearDraft: boolean): void {
    mediaStore.revokeAll()
    creditsStore.reset()
    creationStore.resetUserData(clearDraft)
    favoritesStore.reset()
    if (clearDraft) batchDraftStore.reset()
  }

  function hydrateAuthenticatedUser(nextSession: AuthSession): void {
    creditsStore.bindUser(nextSession.userId)
    void creditsStore.refreshBalance()
    void creationStore.loadInitialQuotes()
    void creationStore.refreshTasks()
  }

  function handleUnauthorized(): void {
    if (!session.value) return
    const pending = creationStore.pendingSubmission
    suspendedSubmission = pending ? { userId: session.value.userId, snapshot: { ...pending, state: 'UNCERTAIN' } } : undefined
    session.value = null
    saveStoredSession(null)
    // Preserve draft on 401 session expiration per spec Section 5
    clearUserStores(false)
    uiStore.openLoginModal('登录已过期，重新登录后可继续。你的画面描述已保留。', undefined, { keepRoute: true })
  }

  // Reloads interrupt the HTTP response. Restore original request keys for manual
  // reconciliation, never replay a creation or purchase automatically.
  const recoveryKey = 'lingcanvas.pending.v1'
  function restorePending() {
    try {
      const saved = JSON.parse(sessionStorage.getItem(recoveryKey) || 'null')
      if (!session.value || saved?.owner !== session.value.userId) return
      const task = saved.task
      if (typeof task?.idempotencyKey === 'string' && typeof task.prompt === 'string' &&
          Number.isSafeInteger(task.pricingVersion) && Number.isSafeInteger(task.costCredits)) {
        creationStore.pendingSubmission = { ...task, state: 'UNCERTAIN' }
      }
      if (Array.isArray(saved.orders)) {
        for (const order of saved.orders) {
          if (typeof order?.idempotencyKey === 'string' && typeof order.createdAt === 'string' &&
              ['NORMAL','SECKILL'].includes(order.orderType) && Number.isSafeInteger(order.priceFen)) {
            creditsStore.upsertPendingPurchase({
              ...order,
              state: order.state === 'CONFLICT' ? 'CONFLICT' : 'UNCERTAIN',
              verifyBeforeRetry: order.state === 'IN_FLIGHT' || order.verifyBeforeRetry !== false
            })
          }
        }
      }
    } catch { /* Ignore damaged or blocked storage. */ }
  }

  function savePending() {
    const task = creationStore.pendingSubmission
    const orders = creditsStore.pendingPurchaseList
    try {
      if (session.value && (task || orders.length)) {
        sessionStorage.setItem(recoveryKey, JSON.stringify({ owner: session.value.userId, task, orders }))
      } else sessionStorage.removeItem(recoveryKey)
    } catch { /* Cross-route recovery still works in memory. */ }
  }

  function init(): void {
    if (initialized) return
    initialized = true
    creationStore.bindDraft(session.value?.userId ?? '')
    batchDraftStore.bindOwner(session.value?.userId ?? '')
    restorePending()
    watch([session, () => creationStore.pendingSubmission, () => creditsStore.pendingPurchases],
      savePending, { immediate: true, flush: 'sync' })
    configureHttpAuth({
      getCredentials: () =>
        session.value ? { code: session.value.code, token: session.value.token } : null,
      onUnauthorized: handleUnauthorized
    })
    if (session.value) {
      hydrateAuthenticatedUser(session.value)
    }
  }

  function applyAuthenticatedSession(nextSession: AuthSession): void {
    const previous = session.value
    const snapshot = suspendedSubmission?.userId === nextSession.userId ? suspendedSubmission.snapshot
      : previous?.userId === nextSession.userId ? creationStore.pendingSubmission : undefined
    suspendedSubmission = undefined
    if (previous && (previous.userId !== nextSession.userId || previous.token !== nextSession.token)) {
      clearUserStores(true)
    } else {
      mediaStore.revokeAll()
    }

    if (snapshot && creationStore.pendingSubmission === null) creationStore.pendingSubmission = { ...snapshot, state: 'UNCERTAIN' }
    creationStore.bindDraft(nextSession.userId)
    batchDraftStore.bindOwner(nextSession.userId)
    session.value = nextSession
    saveStoredSession(nextSession)
    hydrateAuthenticatedUser(nextSession)
    uiStore.completeLoginModal()
    uiStore.pushToast(`已登录 ${nextSession.maskedLabel}`, 'success')
  }

  interface AuthResult {
    ok: boolean
    error?: string
    switchToLogin?: boolean
  }

  async function requestEmailCode(
    rawEmail: string,
    captchaVerification: string
  ): Promise<{ ok: boolean; cooldownSeconds?: number; error?: string; switchToLogin?: boolean }> {
    const email = rawEmail.trim().toLowerCase()
    const verification = captchaVerification.trim()
    if (!EMAIL_RE.test(email)) return { ok: false, error: '请输入有效的电子邮箱地址（支持 QQ / 163 / Gmail 等）。' }
    if (!verification) return { ok: false, error: '请先完成滑块人机验证。' }
    try {
      const res = await sendEmailCodeViaBff(email, verification)
      return { ok: true, cooldownSeconds: res.cooldownSeconds ?? 60 }
    } catch (err) {
      return {
        ok: false,
        switchToLogin: err instanceof ApiError && err.code === 'USER_EXIST',
        error: formatApiErrorMessage(err, '验证码发送失败，请稍后重试。')
      }
    }
  }

  async function registerWithEmail(params: EmailRegisterCredentials): Promise<AuthResult> {
    const email = params.email.trim().toLowerCase()
    const verifyCode = params.verifyCode.trim()
    const { password } = params
    if (!EMAIL_RE.test(email)) return { ok: false, error: '请输入有效的电子邮箱地址。' }
    if (!/^[0-9]{6}$/.test(verifyCode)) return { ok: false, error: '请输入 6 位数字验证码。' }
    if (!password.trim() || password.length < 8 || password.length > 128) {
      return { ok: false, error: '请设置 8 至 128 位密码。' }
    }
    try {
      const result = await registerEmailViaBff({ email, verifyCode, password })
      if (!result.registered) return { ok: false, error: '注册失败，请稍后再试。' }
    } catch (err) {
      return {
        ok: false,
        switchToLogin: err instanceof ApiError && err.code === 'USER_EXIST',
        error: formatApiErrorMessage(err, '注册失败，请检查验证码是否正确。')
      }
    }
    try {
      const res = await loginViaBff({ account: email, password })
      applyAuthenticatedSession({
        userId: String(res.userId),
        code: res.code,
        token: res.token,
        mobile: email,
        maskedLabel: maskMobile(email)
      })
      uiStore.pushToast('注册成功，已自动赠送 30 点新手体验算力', 'success')
      return { ok: true }
    } catch {
      return { ok: false, switchToLogin: true, error: '注册成功，自动登录失败，请使用刚设置的密码登录。' }
    }
  }

  async function loginWithAccount(params: LoginCredentials): Promise<AuthResult> {
    const email = (params.email ?? params.account ?? '').trim().toLowerCase()
    const { password } = params
    if (!EMAIL_RE.test(email)) {
      return { ok: false, error: '请输入有效的电子邮箱地址。' }
    }
    if (!password.trim()) return { ok: false, error: '请输入密码。' }
    try {
      const res = await loginViaBff({ account: email, password })
      applyAuthenticatedSession({
        userId: String(res.userId),
        code: res.code,
        token: res.token,
        mobile: email,
        maskedLabel: maskMobile(email)
      })
      return { ok: true }
    } catch (err) {
      if (err instanceof ApiError && err.code === 'INVALID_CREDENTIALS') {
        return { ok: false, error: '邮箱或密码不正确。' }
      }
      return { ok: false, error: formatApiErrorMessage(err, '登录失败，请稍后再试。') }
    }
  }

  async function authenticate(params: PhoneCredentials, register: boolean): Promise<AuthResult> {
    const mobile = params.mobile.trim()
    const { password } = params
    if (!MOBILE_RE.test(mobile)) return { ok: false, error: '请输入 11 位手机号。' }
    if (!password.trim() || (register && (password.length < 8 || password.length > 128))) {
      return { ok: false, error: register ? '请设置 8 至 128 位密码。' : '请输入密码。' }
    }
    if (register) {
      try {
        const result = await registerViaBff({ mobile, password })
        if (!result.registered) return { ok: false, error: '注册失败，请稍后再试。' }
      } catch (err) {
        return {
          ok: false,
          switchToLogin: err instanceof ApiError && err.code === 'USER_EXIST',
          error: formatApiErrorMessage(err, '注册失败，请稍后再试。')
        }
      }
    }
    try {
      const res = await loginViaBff({ mobile, password })
      applyAuthenticatedSession({
        userId: String(res.userId),
        code: res.code,
        token: res.token,
        mobile,
        maskedLabel: maskMobile(mobile)
      })
      return { ok: true }
    } catch (err) {
      if (register) {
        return {
          ok: false,
          switchToLogin: true,
          error: '注册成功，自动登录失败，请使用刚设置的密码登录。'
        }
      }
      return { ok: false, error: formatApiErrorMessage(err, '登录失败，请稍后再试。') }
    }
  }

  function loginWithPassword(params: PhoneCredentials | LoginCredentials) {
    if ('account' in params || 'email' in params || typeof params.mobile !== 'string') {
      return loginWithAccount(params)
    }
    return authenticate({ mobile: params.mobile, password: params.password }, false)
  }

  function registerWithPassword(params: PhoneCredentials) {
    return authenticate(params, true)
  }

  function logout(): void {
    suspendedSubmission = undefined
    session.value = null
    saveStoredSession(null)
    // Spec: logging out clears draft, cached private images, balance, and page state
    clearUserStores(true)
    creationStore.bindDraft('')
    batchDraftStore.bindOwner('')
    uiStore.pushToast('已退出登录', 'neutral')
  }

  return {
    session,
    isLoggedIn,
    init,
    requestEmailCode,
    registerWithEmail,
    loginWithAccount,
    loginWithPassword,
    registerWithPassword,
    logout
  }
})
