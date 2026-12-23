import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import {
  cancelTask as apiCancelTask,
  fetchModelQuote,
  fetchTaskById,
  fetchTasks,
  submitCreationTask
} from '@/api/creation'
import { ApiError, retryDeadline } from '@/api/http'
import type { CommunityRecipe } from '@/api/community'
import type {
  ApiModelQuote,
  ApiTaskView,
  ModelQuoteViewModel,
  RoutingSelection,
  TaskStatus
} from '@/types/api'
import { enrichModelQuote, fallbackModelQuote } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { useCatalogStore } from './catalog'
import { useCreditsStore } from './credits'

const TERMINAL_STATUSES = new Set<TaskStatus>(['SUCCEEDED', 'FAILED', 'CANCELLED'])

export function isTerminalTaskStatus(status: TaskStatus): boolean {
  return TERMINAL_STATUSES.has(status)
}

export type PendingSubmissionState = 'IN_FLIGHT' | 'UNCERTAIN'

export interface PendingTaskSubmission extends RoutingSelection {
  sourceTaskId?: string
  sourcePostId?: string
  sourceRevision?: number
  idempotencyKey: string
  prompt: string
  modelId: string
  pricingVersion: number
  costCredits: number
  state: PendingSubmissionState
  createdAt: string
  retryAt?: number
}

export interface SubmitTaskOutcome {
  ok: boolean
  taskId?: string
  priceChanged?: { oldCost: number; newCost: number; latest: ModelQuoteViewModel }
  code?: string
  message?: string
  uncertain?: boolean
}

export const useCreationStore = defineStore('creation', () => {
  const catalogStore = useCatalogStore()
  const creditsStore = useCreditsStore()

  // Workbench draft state (preserved across route hops & login; cleared on logout/account switch)
  const selectedAppId = ref<string>('101')
  const selectedModelId = ref<string>('301')
  const referenceId = ref<string>()
  const promptDraft = ref<string>('')
  const communityDraft = ref<{ userId: string; recipe: CommunityRecipe }>()

  // Live verified quotes keyed by modelId
  const quotesByModel = ref<Record<string, ModelQuoteViewModel>>({})
  const wanTrialAvailable = ref(false)
  const quoteLoading = ref(false)
  const quoteError = ref('')
  const quoteErrorModelId = ref<string | null>(null)

  // Pinia-persisted in-flight & uncertain submission for cross-page idempotent protection (P1)
  const pendingSubmission = ref<PendingTaskSubmission | null>(null)

  // Tasks state
  const tasks = ref<ApiTaskView[]>([])
  const tasksLoading = ref(false)
  const tasksError = ref('')
  const activeTaskId = ref<string | null>(null)
  const activeTaskDetail = ref<ApiTaskView | null>(null)
  const bgCompletedTaskId = ref<string | null>(null)

  watch(activeTaskId,id => {
    activeTaskDetail.value = tasks.value.find(task => task.taskId === id) ?? null
  },{ flush: 'sync' })

  // Concurrency & ordering guards
  let quoteAbortCtrl: AbortController | null = null
  let quoteRequestSeq = 0
  let tasksRequestSeq = 0
  let singleTaskSeq = 0
  let tasksInFlight: Promise<ApiTaskView[]> | null = null
  let tasksInFlightEpoch = -1

  // Adaptive polling
  let pollTimer: number | null = null
  let pollAttempt = 0
  let pollEpoch = 0
  let visibilityBound = false

  const currentApp = computed(() =>
    catalogStore.tools.find(app => app.appId === selectedAppId.value) ?? catalogStore.tools[0]
  )

  type Draft = { prompt: string; referenceId?: string }
  const drafts = new Map<string, Draft>()
  const promptHistory = ref<string[]>([])
  const draftKey = 'lingcanvas.workbench.v1'
  let owner: string | undefined
  let restoring = false
  const storageError = ref(false)

  function saveDraft() {
    if (restoring || owner === undefined) return
    if (promptDraft.value) drafts.set(selectedAppId.value, { prompt: promptDraft.value, referenceId: referenceId.value })
    else drafts.delete(selectedAppId.value)
    try {
      if (!drafts.size && !promptHistory.value.length) sessionStorage.removeItem(draftKey)
      else sessionStorage.setItem(draftKey, JSON.stringify({
        owner, app: selectedAppId.value, drafts: [...drafts], history: promptHistory.value
      }))
      storageError.value = false
    } catch { storageError.value = true }
  }

  function bindDraft(user: string) {
    if (owner === undefined) {
      restoring = true
      try {
        const saved = JSON.parse(sessionStorage.getItem(draftKey) || 'null')
        if (saved?.owner === user && Array.isArray(saved.drafts)) {
          for (const [id, value] of saved.drafts) {
            if (typeof id === 'string' && typeof value?.prompt === 'string') drafts.set(id, value)
          }
          if (Array.isArray(saved.history)) promptHistory.value = saved.history.filter((v: unknown) => typeof v === 'string').slice(0, 6)
          if (drafts.has(saved.app)) {
            selectedAppId.value = saved.app
            promptDraft.value = drafts.get(saved.app)!.prompt
            referenceId.value = drafts.get(saved.app)!.referenceId
          }
        }
      } catch { /* Unavailable storage must not block editing. */ }
      restoring = false
    } else if (owner && owner !== user) clearDrafts()
    owner = user
    saveDraft()
  }

  function clearDrafts() {
    drafts.clear()
    promptHistory.value = []
    promptDraft.value = ''
    referenceId.value = undefined
    saveDraft()
  }

  function draftFor(id: string) {
    return id === selectedAppId.value ? promptDraft.value : drafts.get(id)?.prompt ?? ''
  }

  watch(selectedAppId, id => {
    if (restoring) return
    restoring = true
    promptDraft.value = drafts.get(id)?.prompt ?? ''
    referenceId.value = drafts.get(id)?.referenceId
    activeTaskId.value = null
    restoring = false
    saveDraft()
  }, { flush: 'sync' })
  watch([promptDraft, referenceId, promptHistory], saveDraft, { flush: 'sync' })

  const availableModels = computed<ModelQuoteViewModel[]>(() => {
    const appModelIds =
      currentApp.value.modelIds.length > 0 ? [...currentApp.value.modelIds] : ['301']
    if (wanTrialAvailable.value && !appModelIds.includes('302')) {
      appModelIds.push('302')
    }
    return appModelIds.map(
      (id) => quotesByModel.value[id] ?? fallbackModelQuote(id)
    )
  })

  const liveActiveQuote = computed<ModelQuoteViewModel | null>(() => {
    const q = quotesByModel.value[selectedModelId.value]
    if (!q || q.pricingVersion <= 0) return null
    return q
  })

  const activeQuote = computed<ModelQuoteViewModel>(() => {
    return (
      liveActiveQuote.value ??
      availableModels.value.find((m) => m.modelId === selectedModelId.value) ??
      fallbackModelQuote(selectedModelId.value || '301')
    )
  })

  const succeededTasks = computed(() =>
    tasks.value.filter((t) => t.status === 'SUCCEEDED' && t.assets.length > 0)
  )

  const hasNonTerminalTasks = computed(() => tasks.value.some(task => !isTerminalTaskStatus(task.status))
    || activeTaskDetail.value !== null && !isTerminalTaskStatus(activeTaskDetail.value.status))

  function clearPendingSubmission(): void {
    if (pendingSubmission.value?.state === 'IN_FLIGHT') return
    pendingSubmission.value = null
  }

  async function loadModelQuote(modelId: string): Promise<ModelQuoteViewModel | null> {
    if (quoteAbortCtrl) {
      quoteAbortCtrl.abort()
    }
    const ctrl = new AbortController()
    quoteAbortCtrl = ctrl
    const seq = ++quoteRequestSeq

    quoteLoading.value = true
    quoteError.value = ''
    quoteErrorModelId.value = null

    try {
      const raw = await fetchModelQuote(modelId, ctrl.signal)
      if (seq !== quoteRequestSeq) {
        return null
      }
      const enriched = enrichModelQuote(raw)
      quotesByModel.value = {
        ...quotesByModel.value,
        [enriched.modelId]: enriched
      }
      return enriched
    } catch (err) {
      if ((err as Error)?.name === 'AbortError' || seq !== quoteRequestSeq) {
        return null
      }
      quoteError.value = formatApiErrorMessage(err, '暂时无法获取模型报价，请稍后重试。')
      quoteErrorModelId.value = modelId
      return null
    } finally {
      if (seq === quoteRequestSeq) {
        quoteLoading.value = false
        if (quoteAbortCtrl === ctrl) {
          quoteAbortCtrl = null
        }
      }
    }
  }

  async function loadInitialQuotes(): Promise<void> {
    const baseModelIds =
      currentApp.value.modelIds.length > 0 ? currentApp.value.modelIds : ['301']
    if (!baseModelIds.includes(selectedModelId.value)) {
      selectedModelId.value = baseModelIds[0]
    }
    await loadModelQuote(selectedModelId.value)

    try {
      const wanQuote = await fetchModelQuote('302')
      quotesByModel.value = {
        ...quotesByModel.value,
        '302': enrichModelQuote(wanQuote)
      }
      wanTrialAvailable.value = true
    } catch {
      wanTrialAvailable.value = false
    }
  }

  function mergeTasksWithNotifications(nextTasks: ApiTaskView[]): void {
    const prevById = new Map(tasks.value.map((t) => [t.taskId, t]))
    let anyBecameTerminal = false

    for (const next of nextTasks) {
      const prev = prevById.get(next.taskId)
      if (prev && !isTerminalTaskStatus(prev.status) && isTerminalTaskStatus(next.status)) {
        anyBecameTerminal = true
        if (next.status === 'SUCCEEDED' && activeTaskId.value !== next.taskId) {
          bgCompletedTaskId.value = next.taskId
        }
      }
    }

    tasks.value = nextTasks
    const selected = nextTasks.find(task => task.taskId === activeTaskId.value)
    if (selected) activeTaskDetail.value = selected
    if (anyBecameTerminal) {
      void creditsStore.refreshBalance()
    }
  }

  async function refreshTasks(): Promise<ApiTaskView[]> {
    const epoch = pollEpoch
    if (tasksInFlight && tasksInFlightEpoch === epoch) {
      return tasksInFlight
    }
    const seq = ++tasksRequestSeq
    tasksLoading.value = tasks.value.length === 0
    tasksError.value = ''
    const run = async (): Promise<ApiTaskView[]> => {
      try {
        const list = await fetchTasks()
        if (epoch !== pollEpoch || seq !== tasksRequestSeq) return tasks.value
        const deduped: ApiTaskView[] = []
        const seen = new Set<string>()
        for (const item of Array.isArray(list) ? list : []) {
          if (item && !seen.has(item.taskId)) {
            seen.add(item.taskId)
            deduped.push(item)
          }
        }
        mergeTasksWithNotifications(deduped)
        const selected = activeTaskDetail.value
        if (selected && !isTerminalTaskStatus(selected.status) && !tasks.value.some(task => task.taskId === selected.taskId)) {
          await refreshSingleTask(selected.taskId)
        }
        ensurePolling()
        return tasks.value
      } catch (err) {
        if (epoch === pollEpoch && seq === tasksRequestSeq) {
          tasksError.value = formatApiErrorMessage(err, '暂时无法读取任务记录。')
        }
        return tasks.value
      } finally {
        if (epoch === pollEpoch && seq === tasksRequestSeq) {
          tasksLoading.value = false
        }
      }
    }
    const pending = run().finally(() => {
      if (tasksInFlight === pending) {
        tasksInFlight = null
        tasksInFlightEpoch = -1
      }
    })
    tasksInFlight = pending
    tasksInFlightEpoch = epoch
    return pending
  }

  async function refreshSingleTask(taskId: string): Promise<ApiTaskView | null> {
    const epoch = pollEpoch
    const seq = ++singleTaskSeq
    try {
      const updated = await fetchTaskById(taskId)
      if (epoch !== pollEpoch || seq !== singleTaskSeq || updated?.taskId !== taskId) return null
      const exists = tasks.value.some((t) => t.taskId === updated.taskId)
      if (exists) {
        tasksRequestSeq += 1
        tasksLoading.value = false
        mergeTasksWithNotifications(tasks.value.map(task => task.taskId === updated.taskId ? updated : task))
      } else if (activeTaskId.value === taskId) {
        const previous = activeTaskDetail.value
        activeTaskDetail.value = updated
        if (previous && !isTerminalTaskStatus(previous.status) && isTerminalTaskStatus(updated.status)) {
          void creditsStore.refreshBalance()
        }
      }
      ensurePolling()
      return updated
    } catch {
      return null
    }
  }

  async function submitTask(params: RoutingSelection & {
    sourceTaskId?: string
    sourcePostId?: string
    sourceRevision?: number
    prompt: string
    quote: ModelQuoteViewModel
    idempotencyKey: string
  }): Promise<SubmitTaskOutcome> {
    // Reject concurrent submission if a task request is already in flight across route switches (P1)
    const pending = pendingSubmission.value
    if (pending?.state === 'IN_FLIGHT') {
      return {
        ok: false,
        code: 'SUBMISSION_IN_FLIGHT',
        message: '上一笔创作请求正在提交中，请等待结果返回，切勿重复提交。',
        uncertain: true
      }
    }

    if (pending && pending.idempotencyKey !== params.idempotencyKey) {
      return { ok: false, code: 'SUBMISSION_UNCERTAIN', message: '请先核对上一笔创作请求。', uncertain: true }
    }
    if (pending?.retryAt && pending.retryAt > Date.now()) {
      return { ok: false, code: 'GATEWAY_BUSY', uncertain: true,
        message: `请在 ${Math.ceil((pending.retryAt - Date.now()) / 1000)} 秒后按原请求号重试。` }
    }

    const epoch = pollEpoch
    const snapshot: PendingTaskSubmission = pending ? { ...pending, state: 'IN_FLIGHT' } : {
      sourceTaskId: params.sourceTaskId,
      sourcePostId: params.sourcePostId,
      sourceRevision: params.sourceRevision,
      routingPolicy: params.routingPolicy,
      capabilityVersion: params.capabilityVersion,
      idempotencyKey: params.idempotencyKey,
      prompt: params.prompt,
      modelId: params.quote.modelId,
      pricingVersion: params.quote.pricingVersion,
      costCredits: params.quote.costCredits,
      state: 'IN_FLIGHT',
      createdAt: new Date().toISOString()
    }

    // Persist snapshot BEFORE awaiting network call so leaving & returning mid-flight preserves Idempotency-Key (P1)
    pendingSubmission.value = snapshot

    try {
      const accepted = await submitCreationTask(
        {
          modelId: snapshot.modelId,
          pricingVersion: snapshot.pricingVersion,
          prompt: snapshot.prompt,
          width: 768,
          height: 768,
          sourceTaskId: snapshot.sourceTaskId,
          sourcePostId: snapshot.sourcePostId,
          sourceRevision: snapshot.sourceRevision,
          routingPolicy: snapshot.routingPolicy,
          capabilityVersion: snapshot.capabilityVersion
        },
        snapshot.idempotencyKey
      )

      if (epoch !== pollEpoch) {
        return { ok: false, message: '会话已切换。' }
      }

      if (pendingSubmission.value?.idempotencyKey === snapshot.idempotencyKey) {
        pendingSubmission.value = null
      }
      promptHistory.value = [snapshot.prompt, ...promptHistory.value.filter(p => p !== snapshot.prompt)].slice(0, 6)
      tasksRequestSeq += 1

      const optimistic: ApiTaskView = {
        taskId: accepted.taskId,
        status: (accepted.status as TaskStatus) || 'QUEUED',
        costCredits: accepted.costCredits,
        createdAt: new Date().toISOString(),
        assets: []
      }
      const filtered = tasks.value.filter((t) => t.taskId !== accepted.taskId)
      tasks.value = [optimistic, ...filtered]
      activeTaskId.value = accepted.taskId
      pollAttempt = 0
      ensurePolling()
      void creditsStore.refreshBalance()
      void refreshTasks()

      return { ok: true, taskId: accepted.taskId }
    } catch (err) {
      if (epoch !== pollEpoch) {
        return { ok: false, message: '会话已切换。' }
      }

      if (err instanceof ApiError) {
        if (pending) {
          const retryAt = err.status === 429 ? retryDeadline(err.retryAfter) : undefined
          pendingSubmission.value = { ...snapshot, state: 'UNCERTAIN', retryAt }
          const seconds = retryAt ? Math.ceil((retryAt - Date.now()) / 1000) : 0
          return {
            ok: false, code: err.code, uncertain: true,
            message: seconds > 0 ? `请在 ${seconds} 秒后按原请求号重试。` : '原请求结果仍未知，已保留原请求号。'
          }
        }
        if (err.status === 409 && err.code === 'PRICE_CHANGED') {
          if (pendingSubmission.value?.idempotencyKey === snapshot.idempotencyKey) {
            pendingSubmission.value = null
          }
          const payload = err.payload as { quote?: ApiModelQuote } | null
          const quote = payload?.quote ?? (err.details?.quote as ApiModelQuote | undefined)
          if (quote) {
            const latest = enrichModelQuote(quote)
            quotesByModel.value = {
              ...quotesByModel.value,
              [latest.modelId]: latest
            }
            return {
              ok: false,
              code: 'PRICE_CHANGED',
              priceChanged: {
                oldCost: snapshot.costCredits,
                newCost: latest.costCredits,
                latest
              }
            }
          }
        }
        if (err.status === 409 && err.code === 'INSUFFICIENT_CREDITS') {
          void creditsStore.refreshBalance()
        }

        const uncertain = err.isNetworkError || err.status === 408 || err.status >= 500
        if (uncertain) {
          pendingSubmission.value = { ...snapshot, state: 'UNCERTAIN' }
        } else if (pendingSubmission.value?.idempotencyKey === snapshot.idempotencyKey) {
          pendingSubmission.value = null
        }

        return {
          ok: false,
          code: err.code,
          message: formatApiErrorMessage(err),
          uncertain
        }
      }

      pendingSubmission.value = { ...snapshot, state: 'UNCERTAIN' }
      return {
        ok: false,
        message: '暂时无法确认结果，稍后再查。',
        uncertain: true
      }
    }
  }

  async function cancelQueuedTask(
    taskId: string
  ): Promise<{ ok: boolean; status?: TaskStatus; message: string }> {
    try {
      const updated = await apiCancelTask(taskId)
      tasksRequestSeq += 1
      const exists = tasks.value.some((t) => t.taskId === updated.taskId)
      if (exists) mergeTasksWithNotifications(tasks.value.map(task => task.taskId === updated.taskId ? updated : task))
      if (activeTaskId.value === taskId) activeTaskDetail.value = updated
      void creditsStore.refreshBalance()

      if (updated.status === 'CANCELLED') {
        return {
          ok: true,
          status: updated.status,
          message: `任务已取消，已返还 ${updated.costCredits} 点算力。`
        }
      }
      return {
        ok: false,
        status: updated.status,
        message: '任务已开始，无法取消。'
      }
    } catch (err) {
      return {
        ok: false,
        message: formatApiErrorMessage(err, '暂时无法确认取消结果，请稍后刷新。')
      }
    }
  }

  function stopPolling(): void {
    if (pollTimer !== null) {
      window.clearTimeout(pollTimer)
      pollTimer = null
    }
  }

  function scheduleNextPoll(): void {
    stopPolling()
    if (!hasNonTerminalTasks.value) return
    if (typeof document !== 'undefined' && document.hidden) return

    const delayMs = pollAttempt < 5 ? 2000 : pollAttempt < 12 ? 3000 : 5000
    const epoch = pollEpoch
    pollTimer = window.setTimeout(async () => {
      if (epoch !== pollEpoch) return
      pollAttempt += 1
      await refreshTasks()
      if (epoch === pollEpoch && hasNonTerminalTasks.value) {
        scheduleNextPoll()
      }
    }, delayMs)
  }

  function handleVisibilityChange(): void {
    if (typeof document === 'undefined') return
    if (document.hidden) {
      stopPolling()
    } else if (hasNonTerminalTasks.value) {
      pollAttempt = 0
      void refreshTasks()
    }
  }

  function ensurePolling(): void {
    if (!visibilityBound && typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', handleVisibilityChange)
      visibilityBound = true
    }
    if (hasNonTerminalTasks.value) {
      scheduleNextPoll()
    } else {
      stopPolling()
    }
  }

  function resetUserData(clearDraft: boolean): void {
    communityDraft.value = undefined
    if (quoteAbortCtrl) {
      quoteAbortCtrl.abort()
      quoteAbortCtrl = null
    }
    quoteRequestSeq += 1
    tasksRequestSeq += 1
    singleTaskSeq += 1
    pollEpoch += 1
    tasksInFlight = null
    tasksInFlightEpoch = -1
    pollAttempt = 0
    stopPolling()
    quotesByModel.value = {}
    wanTrialAvailable.value = false
    quoteLoading.value = false
    quoteError.value = ''
    quoteErrorModelId.value = null
    pendingSubmission.value = null
    tasks.value = []
    tasksLoading.value = false
    tasksError.value = ''
    activeTaskId.value = null
    activeTaskDetail.value = null
    bgCompletedTaskId.value = null
    if (clearDraft) {
      clearDrafts()
      selectedModelId.value = '301'
    }
  }

  return {
    communityDraft,
    bindDraft, draftFor, promptHistory, storageError,
    selectedAppId,
    selectedModelId,
    referenceId,
    promptDraft,
    quotesByModel,
    wanTrialAvailable,
    quoteLoading,
    quoteError,
    quoteErrorModelId,
    pendingSubmission,
    tasks,
    tasksLoading,
    tasksError,
    activeTaskId,
    activeTaskDetail,
    bgCompletedTaskId,
    currentApp,
    availableModels,
    liveActiveQuote,
    activeQuote,
    succeededTasks,
    hasNonTerminalTasks,
    clearPendingSubmission,
    loadModelQuote,
    loadInitialQuotes,
    refreshTasks,
    refreshSingleTask,
    submitTask,
    cancelQueuedTask,
    stopPolling,
    resetUserData
  }
})
