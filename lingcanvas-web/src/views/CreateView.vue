<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhCheckCircle,
  PhClockCountdown,
  PhDownloadSimple,
  PhInfo,
  PhMagicWand,
  PhShareNetwork,
  PhSpinnerGap,
  PhWarningCircle,
  PhXCircle
} from '@phosphor-icons/vue'
import { references, referenceImage, referenceApp } from '@/inspiration'
import TaskProgress from '@/components/TaskProgress.vue'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import RoutingPolicyField from '@/components/RoutingPolicyField.vue'
import { fetchModelCapabilities } from '@/api/creation'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useMediaStore } from '@/stores/media'
import { useUiStore } from '@/stores/ui'
import type { ApiTaskView, ModelCapabilities, ModelQuoteViewModel, RoutingPolicy, RoutingSelection } from '@/types/api'
import { createIdempotencyKey, formatWorkDisplayName, triggerBlobDownload } from '@/utils/format'
import { availableRoutingPolicy, routingSelection } from '@/utils/routing'

const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const creationStore = useCreationStore()
const creditsStore = useCreditsStore()
const mediaStore = useMediaStore()
const uiStore = useUiStore()
const route = useRoute()
const router = useRouter()

// Only stores a backend-verified quote for the currently selected model (P1-1, P1-2)
const displayedQuote = ref<ModelQuoteViewModel | null>(null)
const priceChangedNotice = ref<{
  oldCost: number
  newCost: number
  latest: ModelQuoteViewModel
} | null>(null)
const inlineError = ref('')
const submitting = ref(false)
const retryingPending = ref(false)
const cancelling = ref(false)
const downloading = ref(false)
const replaceModalOpen = ref(false)
const previewStageRef = ref<HTMLElement | null>(null)
const currentRequestKey = ref<string>(createIdempotencyKey('TASK'))
const capability = ref<ModelCapabilities>()
const capabilityLoading = ref(false)
const capabilityRefreshNeeded = ref(false)
const chosenPolicy = ref<RoutingPolicy>('FIXED')
const currentRouting = computed(() => routingSelection(capability.value, chosenPolicy.value))
let capabilityRequest: AbortController | undefined

let quoteViewSeq = 0

async function loadCapabilities(requireRefresh = false): Promise<void> {
  capabilityRequest?.abort()
  capability.value = undefined
  capabilityRefreshNeeded.value = requireRefresh
  const session = authStore.session
  const modelId = creationStore.selectedModelId
  if (!session || !modelId) {
    capabilityLoading.value = false
    return
  }
  const current = new AbortController()
  capabilityRequest = current
  capabilityLoading.value = true
  try {
    const result = await fetchModelCapabilities(modelId, current.signal)
    if (!current.signal.aborted && result.modelId === modelId) {
      chosenPolicy.value = availableRoutingPolicy(result.strategies, chosenPolicy.value)
      capability.value = result
      capabilityRefreshNeeded.value = false
    }
  } catch {
    // The fixed request remains available through the existing quote and submit endpoints.
  } finally {
    if (!current.signal.aborted) capabilityLoading.value = false
  }
}

watch([() => authStore.session, () => creationStore.selectedModelId], () => {
  chosenPolicy.value = 'FIXED'
  void loadCapabilities()
}, { immediate: true, flush: 'sync' })
watch(chosenPolicy, () => { currentRequestKey.value = createIdempotencyKey('TASK') })
onScopeDispose(() => capabilityRequest?.abort())

function changeTool(event: Event) {
  creationStore.selectedAppId = (event.target as HTMLSelectElement).value
  void router.replace({ query: { ...route.query, app: creationStore.selectedAppId, task: undefined } })
}

const historyOpen = ref(false)
const replacement = ref<string | null>(null)
watch(() => authStore.session, () => { replacement.value = null; historyOpen.value = false })
function requestReplacement(prompt: string) {
  if (creationStore.promptDraft.trim() && creationStore.promptDraft !== prompt) replacement.value = prompt
  else usePrevious(prompt)
}
function usePrevious(prompt: string) {
  replacement.value = null
  creationStore.promptDraft = prompt
  creationStore.referenceId = undefined
  historyOpen.value = false
}
function syncRouteParams(): void {
  const qApp = route.query.app as string | undefined
  if (qApp && catalogStore.tools.some((a) => a.appId === qApp)) {
    creationStore.selectedAppId = qApp
  }
  const qTask = route.query.task
  if (typeof qTask === 'string') {
    creationStore.activeTaskId = qTask
    if (authStore.isLoggedIn && !creationStore.tasks.some((t) => t.taskId === qTask)) {
      void creationStore.refreshSingleTask(qTask)
    }
  }
}

async function fetchQuoteForModel(modelId: string, detectPriceChange = false): Promise<void> {
  if (!authStore.isLoggedIn) {
    displayedQuote.value = null
    return
  }

  const seq = ++quoteViewSeq
  const previousForSameModel =
    displayedQuote.value && displayedQuote.value.modelId === modelId
      ? displayedQuote.value
      : null

  const live = await creationStore.loadModelQuote(modelId)

  // Drop stale responses if user switched models or another quote request started (P1-2)
  if (seq !== quoteViewSeq || creationStore.selectedModelId !== modelId) {
    return
  }

  if (!live) {
    // Keep displayedQuote null when we do not have a valid verified quote (P1-1)
    if (!previousForSameModel) {
      displayedQuote.value = null
    }
    return
  }

  if (
    detectPriceChange &&
    previousForSameModel &&
    (previousForSameModel.costCredits !== live.costCredits ||
      previousForSameModel.pricingVersion !== live.pricingVersion)
  ) {
    priceChangedNotice.value = {
      oldCost: previousForSameModel.costCredits,
      newCost: live.costCredits,
      latest: { ...live }
    }
    return
  }

  displayedQuote.value = { ...live }
  priceChangedNotice.value = null
}

async function syncLiveWorkbench(): Promise<void> {
  if (!authStore.isLoggedIn) {
    displayedQuote.value = null
    return
  }
  const targetModel = creationStore.selectedModelId
  const cached = creationStore.quotesByModel[targetModel]
  if (cached && cached.pricingVersion > 0) {
    displayedQuote.value = { ...cached }
  } else {
    displayedQuote.value = null
  }
  await Promise.all([
    creditsStore.refreshBalance(),
    fetchQuoteForModel(targetModel, Boolean(cached)),
    creationStore.refreshTasks()
  ])
}

onMounted(async () => {
  if (catalogStore.applications.length === 0 && !catalogStore.appsLoading) {
    await catalogStore.loadApplications()
  }
  syncRouteParams()
  await syncLiveWorkbench()
})

watch(() => route.query, syncRouteParams)

watch(
  () => catalogStore.applications,
  () => syncRouteParams()
)

watch(
  () => authStore.session,
  (session) => {
    priceChangedNotice.value = null
    inlineError.value = ''
    if (session) {
      syncRouteParams()
      void syncLiveWorkbench()
    } else {
      quoteViewSeq += 1
      displayedQuote.value = null
    }
  }
)

watch(
  () => creationStore.selectedAppId,
  () => {
    const appModels = creationStore.availableModels
    if (appModels.length > 0 && !appModels.some((m) => m.modelId === creationStore.selectedModelId)) {
      creationStore.selectedModelId = appModels[0].modelId
    }
  }
)

watch(
  () => creationStore.selectedModelId,
  (modelId) => {
    priceChangedNotice.value = null
    inlineError.value = ''
    currentRequestKey.value = createIdempotencyKey('TASK')

    // Never display the previous model's quote while fetching the new model's quote (P1-2)
    const cached = creationStore.quotesByModel[modelId]
    displayedQuote.value = cached && cached.pricingVersion > 0 ? { ...cached } : null

    if (authStore.isLoggedIn) {
      void fetchQuoteForModel(modelId, false)
    }
  }
)

watch(
  () => creationStore.quotesByModel[creationStore.selectedModelId],
  (latest) => {
    if (!authStore.isLoggedIn || !latest || latest.pricingVersion <= 0) return
    if (latest.modelId !== creationStore.selectedModelId) return
    if (!displayedQuote.value && !priceChangedNotice.value) {
      displayedQuote.value = { ...latest }
    }
  }
)

watch(
  () => creationStore.promptDraft,
  () => {
    currentRequestKey.value = createIdempotencyKey('TASK')
    inlineError.value = ''
  }
)

const reference = computed(() => references.find(item =>
  item.id === creationStore.referenceId && referenceApp(item) === creationStore.selectedAppId))
const cover = computed(() => reference.value ? referenceImage(reference.value) : creationStore.currentApp.coverUrl)

const activeTask = computed(() => creationStore.activeTaskDetail)

const activeAssetId = computed<string | null>(() => {
  return activeTask.value?.assets?.[0]?.assetId ?? null
})

// Metadata used for read-only display (model name, max prompt length, fixed dimensions)
const specSummaryQuote = computed<ModelQuoteViewModel>(() => {
  if (displayedQuote.value && displayedQuote.value.modelId === creationStore.selectedModelId) {
    return displayedQuote.value
  }
  return creationStore.activeQuote
})

const currentModelQuoteError = computed(() => {
  if (creationStore.quoteErrorModelId !== creationStore.selectedModelId) return ''
  return creationStore.quoteError
})

// True ONLY when we hold a live backend quote matching the currently selected model AND latest fetch did not fail (P1-1, P1-2, P2)
const hasVerifiedQuote = computed(() => {
  return Boolean(
    authStore.isLoggedIn &&
      displayedQuote.value &&
      displayedQuote.value.pricingVersion > 0 &&
      displayedQuote.value.modelId === creationStore.selectedModelId &&
      !creationStore.quoteLoading &&
      !currentModelQuoteError.value
  )
})

const isPendingInFlight = computed(
  () => creationStore.pendingSubmission?.state === 'IN_FLIGHT'
)

const promptLength = computed(() => creationStore.promptDraft.length)
const isPromptEmpty = computed(() => creationStore.promptDraft.trim().length === 0)
const isPromptOverLimit = computed(() => promptLength.value > specSummaryQuote.value.maxPromptLength)

const availableCredits = computed(() => creditsStore.balance?.available ?? null)

const creditShortfall = computed(() => {
  if (!authStore.isLoggedIn || !hasVerifiedQuote.value || availableCredits.value === null) return 0
  return Math.max(0, displayedQuote.value!.costCredits - availableCredits.value)
})

const pendingMatchesCurrentDraft = computed(() => {
  const p = creationStore.pendingSubmission
  if (!p) return false
  return (
    !p.sourceTaskId &&
    !p.sourcePostId &&
    p.modelId === creationStore.selectedModelId &&
    p.routingPolicy === currentRouting.value.routingPolicy &&
    p.capabilityVersion === currentRouting.value.capabilityVersion &&
    p.prompt.trim() === creationStore.promptDraft.trim()
  )
})

const recentStripTasks = computed(() => creationStore.tasks.slice(0, 6))

function handleInsertExample(): void {
  const example = creationStore.currentApp.examplePrompt
  if (creationStore.promptDraft.trim().length > 0 && creationStore.promptDraft.trim() !== example) {
    replaceModalOpen.value = true
    return
  }
  creationStore.referenceId = undefined
  creationStore.promptDraft = example
}

function confirmReplaceExample(): void {
  creationStore.referenceId = undefined
  creationStore.promptDraft = creationStore.currentApp.examplePrompt
  replaceModalOpen.value = false
}

function confirmUpdatedPrice(): void {
  if (!priceChangedNotice.value) return
  if (priceChangedNotice.value.latest.modelId !== creationStore.selectedModelId) {
    priceChangedNotice.value = null
    return
  }
  displayedQuote.value = { ...priceChangedNotice.value.latest }
  priceChangedNotice.value = null
  currentRequestKey.value = createIdempotencyKey('TASK')
  uiStore.pushToast(`已确认最新报价：${displayedQuote.value.costCredits} 点/次`, 'neutral')
}

async function handleRetryQuote(): Promise<void> {
  inlineError.value = ''
  await fetchQuoteForModel(creationStore.selectedModelId, true)
}

async function executeTaskSubmission(params: RoutingSelection & {
  prompt: string
  quote: ModelQuoteViewModel
  idempotencyKey: string
  sourceTaskId?: string
  sourcePostId?: string
  sourceRevision?: number
}): Promise<void> {
  const res = await creationStore.submitTask(params)

  if (!res.ok) {
    if (res.code === 'PRICE_CHANGED' && res.priceChanged) {
      if (res.priceChanged.latest.modelId === creationStore.selectedModelId) {
        priceChangedNotice.value = res.priceChanged
      }
      return
    }
    inlineError.value = res.message || '提交失败，请稍后重试。'
    if (!res.uncertain) {
      currentRequestKey.value = createIdempotencyKey('TASK')
      if (res.code === 'CAPABILITY_CHANGED' || (res.code === 'MODEL_UNAVAILABLE' && params.capabilityVersion)) {
        await loadCapabilities(true)
      }
    }
    return
  }

  currentRequestKey.value = createIdempotencyKey('TASK')
  if (window.innerWidth <= 900 && previewStageRef.value) {
    previewStageRef.value.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }
}

async function handlePrimarySubmit(): Promise<void> {
  inlineError.value = ''

  if (!authStore.isLoggedIn) {
    uiStore.openLoginModal('登录后将保留你输入的画面描述，并展示当前实时报价。')
    return
  }
  if (capabilityLoading.value || capabilityRefreshNeeded.value) {
    inlineError.value = '正在查询模型能力，请稍后确认生成。'
    return
  }

  // Strictly block submission unless we have a user-seen verified quote matching selectedModelId (P1-1, P1-2)
  if (!hasVerifiedQuote.value || !displayedQuote.value) {
    inlineError.value = '当前尚未获取有效报价，请先点击「重查报价」并确认点数后再生成。'
    return
  }

  if (displayedQuote.value.modelId !== creationStore.selectedModelId) {
    inlineError.value = '报价与当前所选模型不一致，请等待最新报价加载完成。'
    return
  }

  if (creditShortfall.value > 0) {
    router.push('/credits')
    return
  }

  if (isPromptEmpty.value) {
    inlineError.value = '请先描述你想看到的画面，空白内容不可提交。'
    return
  }

  if (isPromptOverLimit.value) {
    inlineError.value = `描述字数超出上限（最多 ${displayedQuote.value.maxPromptLength} 字）。`
    return
  }

  // If there is an unresolved uncertain submission in Pinia, reuse its Idempotency-Key when identical,
  // or prompt user to resolve/dismiss it first so we never silently create a duplicate task (P1-3)
  const pending = creationStore.pendingSubmission
  if (pending?.state === 'IN_FLIGHT') {
    inlineError.value = '上一笔创作请求正在提交中，请等待结果返回，切勿重复提交。'
    return
  }

  let submitKey = currentRequestKey.value
  let submitPrompt = creationStore.promptDraft
  let submitQuote = displayedQuote.value

  if (pending) {
    if (
      !pending.sourceTaskId &&
      !pending.sourcePostId &&
      pending.modelId === displayedQuote.value.modelId &&
      pending.pricingVersion === displayedQuote.value.pricingVersion &&
      pending.routingPolicy === currentRouting.value.routingPolicy &&
      pending.capabilityVersion === currentRouting.value.capabilityVersion &&
      pending.prompt.trim() === creationStore.promptDraft.trim()
    ) {
      submitKey = pending.idempotencyKey
      submitPrompt = pending.prompt
    } else {
      inlineError.value =
        '你有一笔结果未知的创作请求尚未核对。请先在上方提示条中按原请求号重试、刷新任务核对，或确认放弃原请求号后再发起新提交。'
      return
    }
  }

  submitting.value = true
  try {
    await executeTaskSubmission({
      prompt: submitPrompt,
      quote: submitQuote,
      idempotencyKey: submitKey,
      ...currentRouting.value
    })
  } finally {
    submitting.value = false
  }
}

async function handleRetryPendingSubmission(): Promise<void> {
  const pending = creationStore.pendingSubmission
  if (!pending) return
  inlineError.value = ''
  retryingPending.value = true
  try {
    const quoteSnapshot: ModelQuoteViewModel = {
      ...specSummaryQuote.value,
      modelId: pending.modelId,
      pricingVersion: pending.pricingVersion,
      costCredits: pending.costCredits
    }
    await executeTaskSubmission({
      prompt: pending.prompt,
      quote: quoteSnapshot,
      idempotencyKey: pending.idempotencyKey,
      sourceTaskId: pending.sourceTaskId,
      sourcePostId: pending.sourcePostId,
      sourceRevision: pending.sourceRevision,
      routingPolicy: pending.routingPolicy,
      capabilityVersion: pending.capabilityVersion
    })
  } finally {
    retryingPending.value = false
  }
}

async function handleCheckPendingInTasks(): Promise<void> {
  await Promise.all([creationStore.refreshTasks(), creditsStore.refreshBalance()])
  uiStore.pushToast('已刷新最近任务与余额，请核对上方任务记录。', 'neutral')
}

function handleDismissPendingSubmission(): void {
  creationStore.clearPendingSubmission()
  currentRequestKey.value = createIdempotencyKey('TASK')
  uiStore.pushToast('已清除未确认请求记录，可发起新的创作提交。', 'neutral')
}

async function handleCancelTask(): Promise<void> {
  if (!activeTask.value) return
  cancelling.value = true
  try {
    const res = await creationStore.cancelQueuedTask(activeTask.value.taskId)
    uiStore.pushToast(res.message, res.ok ? 'success' : 'warning')
  } finally {
    cancelling.value = false
  }
}

async function handleRefreshTask(): Promise<void> {
  if (!activeTask.value) return
  const updated = await creationStore.refreshSingleTask(activeTask.value.taskId)
  if (updated) {
    uiStore.pushToast(`已刷新任务状态：${statusMeta(updated.status).label}`, 'neutral')
  } else {
    uiStore.pushToast('暂时无法确认结果，稍后再查。', 'danger')
  }
}

async function handleDownloadPng(): Promise<void> {
  if (!activeAssetId.value) return
  downloading.value = true
  try {
    const blob = await mediaStore.ensureLoaded(activeAssetId.value)
    if (!blob) {
      uiStore.pushToast('图片暂时加载失败，请先点击重新加载。', 'danger')
      return
    }
    triggerBlobDownload(blob, `lingcanvas-${activeAssetId.value}.png`)
    uiStore.pushToast('已开始下载 PNG 原图', 'success')
  } finally {
    downloading.value = false
  }
}

function selectTask(taskId: string): void {
  creationStore.activeTaskId = taskId
  if (typeof route.query.task === 'string' && route.query.task !== taskId) {
    void router.replace({ query: { ...route.query, task: taskId } })
  }
  if (creationStore.bgCompletedTaskId === taskId) {
    creationStore.bgCompletedTaskId = null
  }
}

function clearTaskSelection(): void {
  creationStore.activeTaskId = null
  if (typeof route.query.task === 'string') {
    void router.replace({ query: { ...route.query, task: undefined } })
  }
}

function statusMeta(status: ApiTaskView['status']): {
  label: string
  tone: 'neutral' | 'info' | 'success' | 'warning' | 'danger'
} {
  switch (status) {
    case 'QUEUED':
      return { label: '排队中', tone: 'warning' }
    case 'SUBMITTING':
      return { label: '提交中', tone: 'info' }
    case 'RUNNING':
      return { label: '生成中', tone: 'info' }
    case 'DELIVERING':
      return { label: '保存中', tone: 'info' }
    case 'UNKNOWN':
      return { label: '核对中', tone: 'warning' }
    case 'SUCCEEDED':
      return { label: '已完成', tone: 'success' }
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral' }
    case 'FAILED':
      return { label: '生成失败', tone: 'danger' }
  }
}
</script>

<template>
  <main class="page-container workbench-page">
    <ConfirmModal :open="replacement !== null" :title="replacement ? '替换当前描述？' : '清空当前描述？'"
      message="当前草稿将被覆盖，已提交的任务不受影响。" :confirm-label="replacement ? '替换' : '清空'"
      @cancel="replacement = null" @confirm="usePrevious(replacement ?? '')" />
    <!-- Background task completed bar without replacing user's current preview -->
    <div v-if="creationStore.bgCompletedTaskId" class="bg-complete-bar notice-banner success">
      <div class="bg-complete-left">
        <PhCheckCircle :size="18" weight="fill" />
        <span>另一张作品已完成，不会覆盖你当前正在查看的画面。</span>
      </div>
      <div class="bg-complete-actions">
        <button
          type="button"
          class="btn btn-secondary btn-sm"
          @click="selectTask(creationStore.bgCompletedTaskId!)"
        >
          查看该作品
        </button>
        <button
          type="button"
          class="btn btn-ghost btn-sm"
          @click="creationStore.bgCompletedTaskId = null"
        >
          知道了
        </button>
      </div>
    </div>

    <div class="workbench-grid">
      <!-- Left: Editor Column (384px desktop) -->
      <section class="editor-column panel" aria-label="画面描述与参数">
        <!-- Pinia-persisted in-flight & uncertain submission protection banner (P1) -->
        <div
          v-if="authStore.isLoggedIn && creationStore.pendingSubmission"
          class="pending-recovery-box notice-banner"
          :class="isPendingInFlight ? 'info' : 'warning'"
          role="alert"
        >
          <div class="pending-recovery-content">
            <div class="pending-recovery-head">
              <PhSpinnerGap v-if="isPendingInFlight" :size="17" class="icon-spin" />
              <PhWarningCircle v-else :size="17" weight="fill" />
              <strong>
                {{
                  isPendingInFlight
                    ? '创作请求正在提交中，请勿重复发起'
                    : '上次提交结果未知，已保留原请求号'
                }}
              </strong>
            </div>
            <p class="pending-recovery-desc">
              <template v-if="isPendingInFlight">
                当前已有在途请求等待服务端响应，返回结果前已暂停新提交以防重复冻结算力。
              </template>
              <template v-else>
                若上次请求已被服务端受理，使用原请求号重试只会返回原任务，不会重复冻结算力。
                <span v-if="!pendingMatchesCurrentDraft">
                  当前输入框内容已变更，按原请求号重试将沿用原描述提交。
                </span>
              </template>
            </p>
            <div class="pending-recovery-meta mono">
              请求号 {{ creationStore.pendingSubmission.idempotencyKey }} · 模型
              {{ creationStore.pendingSubmission.modelId }} ·
              {{ creationStore.pendingSubmission.costCredits }} 点
            </div>
            <div v-if="!isPendingInFlight" class="pending-recovery-actions">
              <button
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="retryingPending || submitting"
                @click="handleRetryPendingSubmission"
              >
                <PhArrowsClockwise :size="14" :class="{ 'icon-spin': retryingPending }" />
                <span>{{ retryingPending ? '重试中…' : '按原请求号重试' }}</span>
              </button>
              <button
                type="button"
                class="btn btn-ghost btn-sm"
                @click="handleCheckPendingInTasks"
              >
                刷新任务核对
              </button>
              <button
                type="button"
                class="btn btn-ghost btn-sm"
                @click="handleDismissPendingSubmission"
              >
                放弃原请求
              </button>
            </div>
          </div>
        </div>

        <nav class="mode-picker" aria-label="创作模式">
          <strong>单图创作</strong><RouterLink to="/templates">多风格批量创作</RouterLink>
        </nav>
        <div class="editor-top">
          <div class="field-group">
            <label for="app-select" class="field-label">创作工具</label>
            <select id="app-select" :value="creationStore.selectedAppId" @change="changeTool" class="field-select">
              <option v-for="app in catalogStore.tools" :key="app.appId" :value="app.appId">
                {{ app.title }}
              </option>
            </select>
          </div>

          <div v-if="creationStore.availableModels.length > 1" class="field-group">
            <label for="model-select" class="field-label">模型选择</label>
            <select id="model-select" v-model="creationStore.selectedModelId" class="field-select">
              <option v-for="m in creationStore.availableModels" :key="m.modelId" :value="m.modelId">
                {{ m.modelName }}（{{ m.costCredits }} 点）
              </option>
            </select>
          </div>
        </div>

        <RoutingPolicyField v-if="currentRouting.routingPolicy && capability && capability.strategies.length > 1"
          id="creation-routing-policy" v-model="chosenPolicy" :strategies="capability.strategies"
          :disabled="submitting || isPendingInFlight" />

        <div class="field-group prompt-group">
          <div class="prompt-label-row">
            <label for="prompt-textarea" class="field-label">描述你想看到的画面</label>
            <button type="button" class="text-action-btn" @click="handleInsertExample">
              <PhMagicWand :size="15" />
              <span>插入示例</span>
            </button>
          </div>
          <div v-if="creationStore.promptHistory.length" class="history">
            <button type="button" class="text-action-btn" :aria-expanded="historyOpen" @click="historyOpen = !historyOpen">最近使用的描述</button>
            <template v-if="historyOpen">
              <button v-for="prompt in creationStore.promptHistory" :key="prompt" type="button" @click="requestReplacement(prompt)">{{ prompt }}</button>
              <button type="button" @click="creationStore.promptHistory = []; historyOpen = false">清除历史</button>
            </template>
          </div>
          <textarea
            id="prompt-textarea"
            v-model="creationStore.promptDraft"
            rows="5"
            class="field-textarea prompt-textarea"
            :placeholder="creationStore.currentApp.placeholderPrompt"
          />
          <div class="prompt-foot">
            <RouterLink class="browse-inspiration" to="/explore?tab=inspiration">从图库选择画面描述</RouterLink>
            <button v-if="creationStore.promptDraft" type="button" class="text-action-btn" @click="requestReplacement('')">清空</button>
            <span class="char-count tabular-nums" :class="{ over: isPromptOverLimit }">
              {{ promptLength }} / {{ specSummaryQuote.maxPromptLength }}
            </span>
          </div>
        </div>

        <small v-if="creationStore.storageError" role="status">浏览器无法保存草稿，刷新前请备份描述。</small>
        <small v-else-if="catalogStore.appsError" role="status">当前可编辑草稿，服务恢复后可获取报价。</small>
        <!-- Read-only model & fixed output specs -->
        <div class="spec-summary">
          <div class="spec-row">
            <span class="spec-name">{{ specSummaryQuote.modelName }}</span>
            <span class="spec-badge">{{ specSummaryQuote.badgeText }}</span>
          </div>
          <div class="spec-meta tabular-nums">
            <span>{{ specSummaryQuote.width }} × {{ specSummaryQuote.height }} PNG</span>
            <span aria-hidden="true">·</span>
            <span>每次 1 张</span>
            <span aria-hidden="true">·</span>
            <span>默认私有保存</span>
          </div>
        </div>

        <!-- Quote error when logged in (P1-1) -->
        <div
          v-if="authStore.isLoggedIn && currentModelQuoteError"
          class="notice-banner warning quote-error-banner"
          role="alert"
        >
          <span>{{ currentModelQuoteError }}</span>
          <button
            type="button"
            class="btn btn-secondary btn-sm"
            :disabled="creationStore.quoteLoading"
            @click="handleRetryQuote"
          >
            {{ creationStore.quoteLoading ? '获取中…' : '重查报价' }}
          </button>
        </div>

        <!-- Price changed banner (409 PRICE_CHANGED or refreshed quote diff) -->
        <div v-if="priceChangedNotice" class="notice-banner warning" role="alert">
          <div>
            <strong>价格已更新，请确认后继续</strong>
            <div class="price-diff tabular-nums">
              原报价 {{ priceChangedNotice.oldCost }} 点 → 最新报价 {{ priceChangedNotice.newCost }} 点
            </div>
          </div>
          <button type="button" class="btn btn-secondary btn-sm" @click="confirmUpdatedPrice">
            确认新报价
          </button>
        </div>

        <!-- Inline errors -->
        <div v-if="inlineError || capabilityRefreshNeeded" class="notice-banner danger" role="alert">
          <span>{{ inlineError || '请重新查询模型能力，再确认生成。' }}</span>
          <button v-if="capabilityRefreshNeeded" type="button" class="btn btn-secondary btn-sm"
            :disabled="capabilityLoading" @click="loadCapabilities(true)">重新查询模型能力</button>
        </div>

        <!-- Credit state & primary CTA -->
        <div class="submit-section">
          <div class="cost-hint">
            <template v-if="!authStore.isLoggedIn">
              <span>当前未登录。写好描述后登录，系统会保留你的输入内容。</span>
            </template>
            <template v-else-if="creationStore.quoteLoading">
              <span>正在获取当前模型的实时点数报价…</span>
            </template>
            <template v-else-if="!hasVerifiedQuote">
              <span class="shortfall-text">
                暂未获取到有效报价，请先点击「重查报价」确认点数后再提交生成。
              </span>
            </template>
            <template v-else-if="creditsStore.balanceLoading && availableCredits === null">
              <span>正在读取当前可用算力…</span>
            </template>
            <template v-else-if="creditShortfall > 0">
              <span class="shortfall-text tabular-nums">
                本次需要 {{ displayedQuote!.costCredits }} 点，当前可用 {{ availableCredits }} 点，还差 {{ creditShortfall }} 点。
              </span>
            </template>
            <template v-else>
              <span class="tabular-nums">
                本次冻结 {{ displayedQuote!.costCredits }} 点，成功后从冻结中扣除，失败或取消自动返还。
              </span>
            </template>
          </div>

          <button
            v-if="!authStore.isLoggedIn"
            type="button"
            class="btn btn-primary btn-lg btn-block"
            @click="handlePrimarySubmit"
          >
            登录查看报价并生成
          </button>

          <button
            v-else-if="!hasVerifiedQuote"
            type="button"
            class="btn btn-primary btn-lg btn-block"
            disabled
          >
            <PhSpinnerGap v-if="creationStore.quoteLoading" :size="18" class="icon-spin" />
            <span>{{ creationStore.quoteLoading ? '正在获取实时报价…' : '请先获取有效报价' }}</span>
          </button>

          <button
            v-else-if="creditShortfall > 0"
            type="button"
            class="btn btn-primary btn-lg btn-block"
            @click="router.push('/credits')"
          >
            补充算力（还差 {{ creditShortfall }} 点）
          </button>

          <button
            v-else
            type="button"
            class="btn btn-primary btn-lg btn-block"
            :disabled="
              submitting ||
              retryingPending ||
              capabilityLoading ||
              capabilityRefreshNeeded ||
              isPendingInFlight ||
              isPromptEmpty ||
              isPromptOverLimit ||
              Boolean(priceChangedNotice)
            "
            @click="handlePrimarySubmit"
          >
            <PhSpinnerGap v-if="submitting || isPendingInFlight" :size="18" class="icon-spin" />
            <span class="tabular-nums">
              {{
                submitting || isPendingInFlight
                  ? '正在受理任务…'
                  : `生成图片 · ${displayedQuote!.costCredits} 点`
              }}
            </span>
          </button>
        </div>
      </section>

      <!-- Right: Large Square Preview Stage -->
      <section ref="previewStageRef" class="preview-column panel" aria-label="本次创作预览">
        <div class="preview-header">
          <div class="preview-title-wrap">
            <h1 class="section-title">本次创作</h1>
            <span v-if="activeTask" class="status-badge" :class="statusMeta(activeTask.status).tone">
              {{ statusMeta(activeTask.status).label }}
            </span>
            <span v-else class="status-badge neutral">示例预览</span>
          </div>
          <div class="preview-ratio tabular-nums">
            <span>1:1</span>
            <span aria-hidden="true">·</span>
            <span>768 × 768</span>
          </div>
        </div>

        <TaskProgress v-if="activeTask" :task="activeTask" />
        <div class="stage-frame">
          <!-- Idle: clearly labeled Example artwork -->
          <div v-if="!activeTask" class="stage-square" :class="{ 'with-reference': reference }">
            <img
              v-if="cover"
              :src="cover"
              :alt="reference?.title ?? creationStore.currentApp.title"
              class="stage-image sample-image"
            />
            <div v-else class="stage-empty-placeholder">示例画面</div>
            <div class="stage-overlay-pill">参考图 · {{ reference?.title ?? creationStore.currentApp.title }}</div>
            <div class="stage-sample-caption">
              <template v-if="specSummaryQuote.modelId === '301'">本地演示只生成渐变几何图案，用于体验扣点和交付流程。</template>
              <template v-else>仅作构图参考。模型根据文字生成新图，不会收到这张图片。</template>
            </div>
          </div>

          <!-- SUCCEEDED -->
          <div v-else-if="activeTask.status === 'SUCCEEDED' && activeAssetId" class="stage-square">
            <PrivateImage
              :asset-id="activeAssetId"
              alt="已生成的创作作品"
              fit="contain"
            />
            <div class="stage-overlay-pill dark">已保存为私有作品</div>
          </div>

          <!-- QUEUED -->
          <div v-else-if="activeTask.status === 'QUEUED'" class="stage-square">
            <div class="stage-state-box">
              <PhClockCountdown :size="36" weight="duotone" class="state-icon warning" />
              <h3>排队中，已冻结 {{ activeTask.costCredits }} 点算力</h3>
              <p>任务已受理，正在等待调度通道开始绘制。开始生成前可以取消并立即解冻算力。</p>
              <div class="state-meta mono">任务号 {{ activeTask.taskId }}</div>
              <div class="state-actions">
                <button
                  type="button"
                  class="btn btn-secondary"
                  :disabled="cancelling"
                  @click="handleCancelTask"
                >
                  {{ cancelling ? '正在取消…' : '取消排队' }}
                </button>
                <RouterLink to="/library" class="btn btn-ghost">去看其他作品</RouterLink>
              </div>
            </div>
          </div>

          <!-- SUBMITTING / RUNNING -->
          <div
            v-else-if="activeTask.status === 'SUBMITTING' || activeTask.status === 'RUNNING'"
            class="stage-square"
          >
            <div class="stage-state-box">
              <PhSpinnerGap :size="36" class="state-icon info icon-spin" />
              <h3>{{ activeTask.status === 'SUBMITTING' ? '正在提交生成通道' : '正在生成作品' }}</h3>
              <p>已进入生成阶段，无法取消。你可以离开此页，稍后在「任务与作品」中查看结果。</p>
              <div class="state-meta mono">任务号 {{ activeTask.taskId }}</div>
              <div class="state-actions">
                <RouterLink to="/library" class="btn btn-secondary">前往任务与作品</RouterLink>
              </div>
            </div>
          </div>

          <!-- DELIVERING -->
          <div v-else-if="activeTask.status === 'DELIVERING'" class="stage-square">
            <div class="stage-state-box">
              <PhSpinnerGap :size="36" class="state-icon info icon-spin" />
              <h3>图片已生成，正在保存</h3>
              <p>正在校验文件摘要并写入私有存储，完成后即可下载 PNG 原图。</p>
              <div class="state-meta mono">任务号 {{ activeTask.taskId }}</div>
            </div>
          </div>

          <!-- UNKNOWN -->
          <div v-else-if="activeTask.status === 'UNKNOWN'" class="stage-square">
            <div class="stage-state-box">
              <PhInfo :size="36" weight="duotone" class="state-icon warning" />
              <h3>正在核对生成结果，算力暂时冻结</h3>
              <p>系统正在确认通道回执，请勿重复提交以免再次冻结算力。你可以稍后手动刷新状态。</p>
              <div class="state-meta mono">任务号 {{ activeTask.taskId }}</div>
              <div class="state-actions">
                <button type="button" class="btn btn-secondary" @click="handleRefreshTask">
                  <PhArrowsClockwise :size="16" />
                  <span>刷新核对进度</span>
                </button>
              </div>
            </div>
          </div>

          <!-- FAILED / CANCELLED -->
          <div v-else class="stage-square">
            <div class="stage-state-box">
              <PhXCircle :size="36" weight="duotone" class="state-icon danger" />
              <h3>{{ activeTask.status === 'CANCELLED' ? '任务已取消' : '生成未完成' }}</h3>
              <p>
                {{ activeTask.status === 'CANCELLED' ? '你已取消本次排队' : '任务未能完成出图' }}，已返还 {{ activeTask.costCredits }} 点至可用余额。左侧描述仍为你保留。
              </p>
              <div class="state-meta mono">任务号 {{ activeTask.taskId }}</div>
              <div class="state-actions">
                <button type="button" class="btn btn-secondary" @click="clearTaskSelection">
                  返回继续编辑
                </button>
              </div>
            </div>
          </div>
        </div>

        <!-- Stage Footer Actions -->
        <div class="preview-footer">
          <template v-if="activeTask?.status === 'SUCCEEDED' && activeAssetId">
            <div class="preview-footer-info">
              <span>作品已私密保存，消耗 {{ activeTask.costCredits }} 点（已从冻结中扣除）。</span>
            </div>
            <div class="preview-footer-actions">
              <button
                type="button"
                class="btn btn-primary"
                :disabled="downloading"
                @click="handleDownloadPng"
              >
                <PhDownloadSimple :size="16" weight="bold" />
                <span>{{ downloading ? '准备下载…' : '下载 PNG' }}</span>
              </button>
              <RouterLink
                :to="{ path: `/works/${activeAssetId}`, query: { fromTask: activeTask.taskId } }"
                class="btn btn-secondary"
              >
                <PhShareNetwork :size="16" />
                <span>管理分享</span>
              </RouterLink>
            </div>
          </template>
          <template v-else-if="activeTask">
            <div class="preview-footer-info tabular-nums">
              <span>
                <template v-if="activeTask.status === 'FAILED' || activeTask.status === 'CANCELLED'">
                  已返还 {{ activeTask.costCredits }} 点
                </template>
                <template v-else>
                  已冻结 {{ activeTask.costCredits }} 点
                </template>
              </span>
              <span aria-hidden="true">·</span>
              <span>刷新页面后仍可在最近任务中找回</span>
            </div>
          </template>
          <template v-else>
            <div class="preview-footer-info">
              <span>写下画面描述并确认生成后，可在这里查看进度和作品。</span>
            </div>
          </template>
        </div>
      </section>
    </div>

    <!-- Bottom Recent Tasks Strip -->
    <section class="recent-section panel" aria-label="最近任务">
      <div class="recent-head">
        <div class="recent-title-wrap">
          <h2 class="section-title">最近任务</h2>
          <span class="recent-sub">选中新任务时，旧作品会自动留在最近任务中</span>
        </div>
        <RouterLink to="/library" class="view-all-link">
          查看更多
          <PhArrowRight :size="15" />
        </RouterLink>
      </div>

      <div v-if="!authStore.isLoggedIn" class="recent-empty">
        登录后可查看你的最近创作任务与已出图作品。
      </div>
      <div v-else-if="creationStore.tasksLoading" class="recent-empty">
        正在加载最近创作任务…
      </div>
      <div v-else-if="recentStripTasks.length === 0" class="recent-empty">
        还没有创作记录。写一句画面描述，生成你的第一张作品。
      </div>
      <div v-else class="recent-strip">
        <button
          v-for="task in recentStripTasks"
          :key="task.taskId"
          type="button"
          class="recent-tile"
          :class="{ selected: task.taskId === creationStore.activeTaskId }"
          @click="selectTask(task.taskId)"
        >
          <div class="recent-thumb">
            <PrivateImage
              v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
              :asset-id="task.assets[0].assetId"
              :alt="formatWorkDisplayName(task.createdAt)"
              fit="cover"
              compact
            />
            <div v-else class="recent-placeholder">
              <span class="status-badge" :class="statusMeta(task.status).tone">
                {{ statusMeta(task.status).label }}
              </span>
            </div>
          </div>
          <div class="recent-meta">
            <span class="recent-name">{{ formatWorkDisplayName(task.createdAt) }}</span>
            <span class="recent-cost tabular-nums">{{ task.costCredits }} 点</span>
          </div>
        </button>
      </div>
    </section>

    <ConfirmModal
      :open="replaceModalOpen"
      title="替换为示例描述？"
      message="当前输入框已有你编写的内容，插入示例将覆盖现有文字。确定要替换吗？"
      confirm-label="确认替换"
      cancel-label="保留原文"
      @confirm="confirmReplaceExample"
      @cancel="replaceModalOpen = false"
    />
  </main>
</template>

<style scoped>
.browse-inspiration { color: var(--brand-primary); font-size: 14px; align-self: flex-start; }
.browse-inspiration:hover { text-decoration: underline; }
.workbench-page {
  padding-top: var(--space-6);
}

.bg-complete-bar {
  margin-bottom: var(--space-4);
  align-items: center;
}

.bg-complete-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.bg-complete-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.workbench-grid {
  display: grid;
  grid-template-columns: 384px minmax(0, 1fr);
  gap: var(--space-6);
  align-items: start;
}

.editor-column {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.pending-recovery-box {
  flex-direction: column;
  align-items: stretch;
}

.pending-recovery-content {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.pending-recovery-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}

.pending-recovery-desc {
  margin: 0;
  font-size: 12px;
  line-height: 1.55;
}

.pending-recovery-meta {
  font-size: 11px;
  opacity: 0.9;
  word-break: break-all;
}

.pending-recovery-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 2px;
}

.editor-top {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.prompt-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.text-action-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 8px;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--brand-primary);
  font-size: 13px;
  font-weight: 500;
}

.text-action-btn:hover {
  background: var(--brand-soft);
}

.prompt-textarea {
  min-height: 135px;
}

.prompt-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.char-count {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}

.char-count.over {
  color: var(--tone-danger-text);
  font-weight: 600;
}

.spec-summary {
  padding-top: var(--space-4);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.spec-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.spec-name {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.spec-badge {
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  padding: 2px 8px;
  border-radius: var(--radius-pill);
}

.spec-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--text-muted);
}

.quote-error-banner {
  align-items: center;
}

.price-diff {
  margin-top: 4px;
  font-size: 13px;
}

.submit-section {
  padding-top: var(--space-4);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.cost-hint {
  font-size: 13px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.shortfall-text {
  color: var(--tone-warning-text);
  font-weight: 500;
}

/* Right Preview Column */
.preview-column {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.preview-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.preview-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
}

.preview-ratio {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text-muted);
}

.stage-frame {
  display: flex;
  justify-content: center;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  padding: var(--space-5);
}

.stage-square {
  position: relative;
  width: 100%;
  max-width: 520px;
  aspect-ratio: 1 / 1;
  border-radius: var(--radius-md);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-image {
  width: 100%;
  height: 100%;
  object-fit: contain;
  background: var(--bg-surface);
}

.stage-empty-placeholder {
  color: var(--text-muted);
  font-size: 14px;
}

.with-reference { background: #f0eff7; }
.with-reference .sample-image { background-color: transparent; }
.with-reference .stage-sample-caption { bottom: 8px; }
@media (max-width: 520px) {
  .with-reference { flex-direction: column; aspect-ratio: auto; }
  .with-reference .sample-image { height: auto; max-height: 48vh; }
  .with-reference .stage-sample-caption { position: static; margin: 6px; }
}

.stage-overlay-pill {
  position: absolute;
  top: 12px;
  left: 12px;
  padding: 5px 11px;
  border-radius: var(--radius-pill);
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  font-weight: 500;
  color: var(--text-primary);
}

.stage-overlay-pill.dark {
  background: rgba(24, 32, 43, 0.78);
  border-color: transparent;
  color: #FFFFFF;
}

.stage-sample-caption {
  position: absolute;
  left: 12px;
  right: 12px;
  bottom: 12px;
  padding: 10px 12px;
  border-radius: var(--radius-md);
  background: rgba(255, 255, 255, 0.94);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.stage-state-box {
  padding: var(--space-8);
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  max-width: 380px;
}

.stage-state-box h3 {
  margin: 4px 0 0;
  font-size: 17px;
  font-weight: 600;
  color: var(--text-primary);
}

.stage-state-box p {
  margin: 0;
  font-size: 14px;
  color: var(--text-secondary);
  line-height: 1.6;
}

.state-icon.info {
  color: var(--brand-primary);
}

.state-icon.warning {
  color: var(--tone-warning-text);
}

.state-icon.danger {
  color: var(--tone-danger-text);
}

.state-meta {
  font-size: 12px;
  color: var(--text-muted);
  background: var(--bg-subtle);
  padding: 4px 10px;
  border-radius: var(--radius-sm);
}

.state-actions {
  margin-top: 8px;
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 10px;
}

.preview-footer {
  padding-top: var(--space-4);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.preview-footer-info {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}

.preview-footer-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

/* Recent Tasks Strip */
.recent-section {
  margin-top: var(--space-6);
  padding: var(--space-5) var(--space-6);
}

.recent-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: var(--space-4);
}

.recent-title-wrap {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
}

.recent-sub {
  font-size: 13px;
  color: var(--text-muted);
}

.view-all-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 14px;
  font-weight: 500;
  color: var(--brand-primary);
  white-space: nowrap;
}

.view-all-link:hover {
  text-decoration: underline;
}

.recent-empty {
  padding: 20px 0 8px;
  font-size: 14px;
  color: var(--text-muted);
}

.recent-strip {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: var(--space-3);
}

.recent-tile {
  padding: 0;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  background: var(--bg-surface);
  overflow: hidden;
  text-align: left;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.recent-tile:hover {
  border-color: var(--border-strong);
}

.recent-tile.selected {
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 2px rgba(81, 69, 205, 0.14);
}

.recent-thumb {
  aspect-ratio: 1 / 1;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
}

.recent-placeholder {
  padding: 8px;
}

.recent-meta {
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.recent-name {
  font-size: 12px;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.recent-cost {
  font-size: 11px;
  color: var(--text-muted);
}

@media (max-width: 1040px) {
  .workbench-grid {
    grid-template-columns: 340px minmax(0, 1fr);
  }

  .recent-strip {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 820px) {
  .workbench-grid {
    grid-template-columns: 1fr;
  }

  .editor-column,
  .preview-column,
  .recent-section {
    padding: var(--space-4);
  }

  .stage-frame {
    padding: var(--space-3);
  }

  .recent-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .preview-footer-actions {
    width: 100%;
  }

  .preview-footer-actions .btn {
    flex: 1;
  }
}
.mode-picker { display:grid; grid-template-columns:1fr 1.25fr; padding:4px; background:#f0eff8; border-radius:12px; text-align:center; font-size:14px; }
.mode-picker>* { padding:9px 0; }
.mode-picker strong { color:var(--brand-primary); background:white; border-radius:9px; box-shadow:0 1px 4px #21184713; }
.mode-picker a:hover { color:var(--brand-primary); }
.history { display:grid; gap:6px; min-width:0; }
.history button:not(.text-action-btn) { font:inherit; font-size:13px; border:0; color:var(--text-secondary); background:var(--bg-canvas); border-radius:8px; padding:8px; text-align:left; overflow-wrap:anywhere; }
.spec-meta { flex-wrap:wrap; }
.spec-meta span { white-space:nowrap; }
.editor-column { gap:15px; }

@media(max-width:390px) {
  .spec-meta { gap:4px; font-size:12px; }
  .spec-meta span[aria-hidden] { display:none; }
  .prompt-foot { gap:4px; flex-wrap:wrap; }
}
</style>
