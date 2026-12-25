<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowCounterClockwise,
  PhArrowRight,
  PhArrowsClockwise,
  PhArrowsLeftRight,
  PhArrowsOutSimple,
  PhCheckCircle,
  PhDownloadSimple,
  PhImageSquare,
  PhMagicWand,
  PhMinus,
  PhPaintBrushBroad,
  PhPlus,
  PhShareNetwork,
  PhSlidersHorizontal,
  PhSparkle,
  PhSpinnerGap,
  PhSplitHorizontal,
  PhWarningCircle,
  PhX,
  PhXCircle
} from '@phosphor-icons/vue'
import { references, referenceImage, referenceApp } from '@/inspiration'
import CanvasMaskEditor, { type MaskRegionSummary } from '@/components/CanvasMaskEditor.vue'
import GenerationStageLoader from '@/components/GenerationStageLoader.vue'
import TaskProgress from '@/components/TaskProgress.vue'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import RoutingPolicyField from '@/components/RoutingPolicyField.vue'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import { fetchModelCapabilities, fetchTaskRecipe } from '@/api/creation'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useMediaStore } from '@/stores/media'
import { useUiStore } from '@/stores/ui'
import type { ApiTaskView, ModelCapabilities, ModelQuoteViewModel, RoutingPolicy, RoutingSelection } from '@/types/api'
import { createIdempotencyKey, formatTaskDisplayTitle, triggerBlobDownload } from '@/utils/format'
import { availableRoutingPolicy, routingSelection } from '@/utils/routing'

const authStore = useAuthStore()
const batchDraftStore = useBatchDraftStore()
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
const zoom = ref(100)
const lightboxOpen = ref(false)
const currentRequestKey = ref<string>(createIdempotencyKey('TASK'))

// Post-generation canvas editing studio state
type CanvasEditMode = 'none' | 'mask' | 'vary' | 'adjust'
const editMode = ref<CanvasEditMode>('none')
const compareOpen = ref(false)
const compareSplit = ref(50)
const beforeEditAssetId = ref<string | null>(null)
const varyCustomNote = ref('')
const exportingGraded = ref(false)
const loadingRecipe = ref(false)
const activeGradePreset = ref('original')
const grade = ref({ brightness: 100, contrast: 100, saturate: 100, sepia: 0 })

const variationPresets = [
  { label: '保留构图微调', suffix: '保留整体主体与构图布局，微调细节层次与自然光影' },
  { label: '电影级光影', suffix: '增强电影级体积光与明暗立体层次，画面通透富有层次' },
  { label: '高清材质精修', suffix: '强化细腻表面材质纹理、锐利边缘与精致微观细节' },
  { label: '温暖日落氛围', suffix: '转为柔和温暖的日落金调光线，氛围治愈松弛' },
  { label: '清冷胶片色调', suffix: '转为清冷克制的复古胶片青蓝调，细腻颗粒质感' }
]

const gradePresets = [
  { key: 'original', label: '原图', brightness: 100, contrast: 100, saturate: 100, sepia: 0 },
  { key: 'daylight', label: '清透日光', brightness: 106, contrast: 104, saturate: 108, sepia: 0 },
  { key: 'warmfilm', label: '胶片暖调', brightness: 103, contrast: 106, saturate: 96, sepia: 18 },
  { key: 'cinema', label: '高反差质感', brightness: 98, contrast: 118, saturate: 112, sepia: 4 },
  { key: 'mono', label: '高级黑白', brightness: 104, contrast: 116, saturate: 0, sepia: 0 }
]

const hasGradeChanges = computed(
  () =>
    grade.value.brightness !== 100 ||
    grade.value.contrast !== 100 ||
    grade.value.saturate !== 100 ||
    grade.value.sepia !== 0
)

const imageFilterCss = computed(() => {
  if (!hasGradeChanges.value) return undefined
  return `brightness(${grade.value.brightness}%) contrast(${grade.value.contrast}%) saturate(${grade.value.saturate}%) sepia(${grade.value.sepia}%)`
})

const canCompare = computed(
  () => Boolean(activeAssetId.value) && (Boolean(beforeEditAssetId.value && beforeEditAssetId.value !== activeAssetId.value) || hasGradeChanges.value)
)

const isActiveTaskProcessing = computed(() => {
  const s = activeTask.value?.status
  return s === 'QUEUED' || s === 'SUBMITTING' || s === 'RUNNING' || s === 'DELIVERING' || s === 'UNKNOWN'
})

function resetPostEditTools(): void {
  editMode.value = 'none'
  compareOpen.value = false
  varyCustomNote.value = ''
  activeGradePreset.value = 'original'
  grade.value = { brightness: 100, contrast: 100, saturate: 100, sepia: 0 }
}

function toggleEditMode(target: CanvasEditMode): void {
  if (editMode.value === target) {
    editMode.value = 'none'
    return
  }
  editMode.value = target
  if (target === 'mask') {
    compareOpen.value = false
    zoom.value = 100
  }
}

function applyGradePreset(preset: (typeof gradePresets)[number]): void {
  activeGradePreset.value = preset.key
  grade.value = {
    brightness: preset.brightness,
    contrast: preset.contrast,
    saturate: preset.saturate,
    sepia: preset.sepia
  }
}

function resetGrade(): void {
  applyGradePreset(gradePresets[0])
}

async function resolveBasePromptForEdit(): Promise<string> {
  if (activeTask.value) {
    try {
      const recipe = await fetchTaskRecipe(activeTask.value.taskId)
      if (recipe?.prompt?.trim()) return recipe.prompt.trim()
    } catch {
      // Fallback to draft or subjectSummary
    }
  }
  return creationStore.promptDraft.trim() || activeTask.value?.subjectSummary?.trim() || creationStore.currentApp.title
}

async function submitDerivedEdit(composedPrompt: string, sourceTaskId: string, toastLabel: string): Promise<void> {
  inlineError.value = ''
  if (!authStore.isLoggedIn) {
    uiStore.openLoginModal('登录后即可基于当前作品进行二次生成。')
    return
  }
  if (!hasVerifiedQuote.value || !displayedQuote.value) {
    inlineError.value = '请等待右侧实时报价加载完成后再发起二次生成。'
    uiStore.pushToast('请先等待最新报价加载完成。', 'warning')
    return
  }
  if (creditShortfall.value > 0) {
    router.push('/credits')
    return
  }
  const maxLen = displayedQuote.value.maxPromptLength
  creationStore.promptDraft = composedPrompt
  if (composedPrompt.length > maxLen) {
    inlineError.value = `合并后的修改描述共 ${composedPrompt.length} 字，超出当前模型上限（${maxLen} 字），请在右侧精简后点击生成。`
    editMode.value = 'none'
    return
  }
  const pending = creationStore.pendingSubmission
  if (pending) {
    inlineError.value = '你有一笔结果待核对的创作请求，请先在右侧上方处理后再发起二次生成。'
    return
  }
  if (activeAssetId.value) {
    beforeEditAssetId.value = activeAssetId.value
  }
  editMode.value = 'none'
  compareOpen.value = false
  submitting.value = true
  try {
    await executeTaskSubmission({
      prompt: composedPrompt,
      quote: displayedQuote.value,
      idempotencyKey: createIdempotencyKey('TASK'),
      sourceTaskId,
      ...currentRouting.value
    })
    uiStore.pushToast(toastLabel, 'success')
  } finally {
    submitting.value = false
  }
}

async function handleMaskRegenerate(payload: {
  instruction: string
  region: MaskRegionSummary
  maskDataUrl: string
}): Promise<void> {
  if (!activeTask.value) return
  const base = await resolveBasePromptForEdit()
  const composed = `${base}。${payload.region.promptFragment}；局部修改要求：${payload.instruction}`
  await submitDerivedEdit(composed, activeTask.value.taskId, `已按「${payload.region.positionLabel}」发起二次生成`)
}

async function handleVariationSubmit(suffix: string): Promise<void> {
  if (!activeTask.value) return
  const note = suffix.trim()
  if (!note) return
  const base = await resolveBasePromptForEdit()
  const composed = `${base}。二次微调方向：${note}`
  varyCustomNote.value = ''
  await submitDerivedEdit(composed, activeTask.value.taskId, '已基于当前作品发起微调二次生成')
}

async function handleReusePromptToEditor(): Promise<void> {
  if (!activeTask.value) return
  loadingRecipe.value = true
  try {
    const promptText = await resolveBasePromptForEdit()
    creationStore.promptDraft = promptText
    uiStore.pushToast('已将本图画面描述载入右侧输入框，可直接修改再生成。', 'success')
  } finally {
    loadingRecipe.value = false
  }
}

async function handleExportGradedPng(): Promise<void> {
  if (!activeAssetId.value) return
  if (!hasGradeChanges.value) {
    await handleDownloadPng()
    return
  }
  exportingGraded.value = true
  try {
    const blob = await mediaStore.ensureLoaded(activeAssetId.value)
    if (!blob) {
      uiStore.pushToast('图片尚未加载完成，请稍后重试。', 'danger')
      return
    }
    const url = URL.createObjectURL(blob)
    try {
      const img = await new Promise<HTMLImageElement>((resolve, reject) => {
        const el = new Image()
        el.onload = () => resolve(el)
        el.onerror = reject
        el.src = url
      })
      const canvas = document.createElement('canvas')
      canvas.width = img.naturalWidth || 768
      canvas.height = img.naturalHeight || 768
      const ctx = canvas.getContext('2d')
      if (!ctx) {
        triggerBlobDownload(blob, `lingcanvas-${activeAssetId.value}.png`)
        return
      }
      ctx.filter = imageFilterCss.value || 'none'
      ctx.drawImage(img, 0, 0, canvas.width, canvas.height)
      const gradedBlob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, 'image/png'))
      if (gradedBlob) {
        triggerBlobDownload(gradedBlob, `lingcanvas-${activeAssetId.value}-edited.png`)
        uiStore.pushToast('已导出调色精修 PNG', 'success')
      }
    } finally {
      URL.revokeObjectURL(url)
    }
  } finally {
    exportingGraded.value = false
  }
}

function stepZoom(delta: number): void {
  zoom.value = Math.min(200, Math.max(75, zoom.value + delta))
}

function resetZoom(): void {
  zoom.value = 100
}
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

const APP_TO_TEMPLATE: Record<string, string> = {
  '101': '1002',
  '102': '1001',
  '103': '1003',
  '104': '1004',
  '105': '1005',
  '106': '1006',
  '107': '1007',
  '108': '1008'
}

const APP_EXTRA_STARTERS: Record<string, Array<{ id: string; title: string; prompt: string }>> = {
  '103': [
    { id: 'st-103-1', title: '海边晴日写真', prompt: '穿米白风衣的短发成年女性站在海边木栈道上，海风轻拂发丝，清透浅蓝日光，浅景深胶片人像。' },
    { id: 'st-103-2', title: '城市天桥胶片', prompt: '戴细框眼镜的男摄影师穿深蓝衬衫站在傍晚城市天桥上，暖橙落日侧光，复古胶片颗粒质感。' },
    { id: 'st-103-3', title: '练功房柔光', prompt: '穿白色练功服的成年芭蕾舞者站在落地窗明亮练功房中，逆光勾勒发丝与轮廓，静谧通透。' }
  ],
  '104': [
    { id: 'st-104-1', title: '晴空高山湖帆', prompt: '群山环抱的碧蓝高山湖泊上，一叶小帆船静静驶过，远处雪山与层叠白云倒映澄澈水面。' },
    { id: 'st-104-2', title: '紫粉银河夜景', prompt: '静谧高山湖泊上停着一艘白色小帆船，夜空中紫粉银河与繁星清晰倒映在镜面湖水上。' },
    { id: 'st-104-3', title: '青山晨雾留白', prompt: '雾绿色远山层叠渐隐在清晨薄雾之中，极简空灵构图，宁静治愈壁纸。' }
  ],
  '105': [
    { id: 'st-105-1', title: '北欧原木客厅', prompt: '北欧原木风明亮客厅，浅橡木地板与低矮茶几，右侧落地窗洒入自然日光，亚麻沙发与绿植。' },
    { id: 'st-105-2', title: '侘寂微水泥居', prompt: '侘寂留白风格客厅，暖灰微水泥墙面与原木矮几，柔和散射天光，克制安静的建筑空间感。' },
    { id: 'st-105-3', title: '临窗咖啡书房', prompt: '独立书房靠窗长原木桌与通顶书柜，桌上放着陶瓷咖啡杯与黄铜阅读灯，窗外绿意透光。' }
  ],
  '106': [
    { id: 'st-106-1', title: '黏土微缩橘猫', prompt: '一只白胸小橘猫坐在开满雏菊的微缩花园中好奇望向镜头，手捏黏土手作质感，柔和糖果色。' },
    { id: 'st-106-2', title: '小侦探橘猫', prompt: '拟人化白胸橘猫小侦探，戴英伦格纹猎鹿帽与短斗篷，手持放大镜，温暖复古绘本质感。' },
    { id: 'st-106-3', title: '草地奔跑柯基', prompt: '短腿大耳朵柯基犬在阳光明媚的春草地上开心奔跑追球，毛发细节清晰，清新自然光摄影。' }
  ],
  '107': [
    { id: 'st-107-1', title: '青绿山水仙鹤', prompt: '一只丹顶鹤展翅掠过层峦叠嶂的青绿山水与蜿蜒溪谷，石青石绿配细金线勾勒，流云缥缈。' },
    { id: 'st-107-2', title: '水墨写意流云', prompt: '传统宣纸水墨写意画，浓淡墨色勾勒远山近松，一只丹顶鹤优雅展翅，大幅空灵留白。' },
    { id: 'st-107-3', title: '荷塘锦鲤工笔', prompt: '工笔重彩绢本纹理，清澈荷塘水面涟漪轻漾，红白锦鲤游弋于碧绿荷叶与粉白莲花之间。' }
  ],
  '108': [
    { id: 'st-108-1', title: '立体行星主图', prompt: '一颗温润磨砂金橙色带环行星悬浮在深蓝几何山脊上方，高级立体雕塑质感，极简无文字视觉海报。' },
    { id: 'st-108-2', title: '科幻电影海报', prompt: '巨大炽橙色带环行星从异星崎岖山脉地平线升起，电影级青橙对比体积光，史诗宽银幕视觉主图。' },
    { id: 'st-108-3', title: '极简建筑光影', prompt: '极简几何建筑拱门在午后斜阳下投出锐利长影，暖沙色与深海蓝撞色构图，杂志级创意海报。' }
  ]
}

const toolSelectOptions = computed<StudioSelectOption[]>(() =>
  catalogStore.tools.map((app) => ({
    value: app.appId,
    label: app.title,
    thumb: app.coverUrl ?? undefined,
    description: app.description ?? undefined
  }))
)

const modelSelectOptions = computed<StudioSelectOption[]>(() =>
  creationStore.availableModels.map((m) => ({
    value: m.modelId,
    label: m.modelName,
    badge: `${m.costCredits} 点`
  }))
)

function changeTool(appId: string) {
  creationStore.selectedAppId = appId
  void router.replace({ query: { ...route.query, app: creationStore.selectedAppId, task: undefined } })
}

const historyOpen = ref(false)
const ideasOpen = ref(false)
const replacement = ref<string | null>(null)
const multiStyleTargetId = computed(
  () => APP_TO_TEMPLATE[creationStore.selectedAppId] || batchDraftStore.latestTemplateDraft?.templateId || '1001'
)

const quickInspirationItems = computed(() => {
  const matched = references.filter((item) => referenceApp(item) === creationStore.selectedAppId)
  return (matched.length ? matched : references).slice(0, 8)
})

const quickStarterChips = computed(() => {
  const dedicated = APP_EXTRA_STARTERS[creationStore.selectedAppId]
  if (dedicated?.length) return dedicated
  return quickInspirationItems.value.slice(0, 3).map((item) => ({
    id: item.id,
    title: item.title,
    prompt: item.prompt
  }))
})

function applyInspirationReference(item: (typeof references)[number]): void {
  ideasOpen.value = false
  if (creationStore.promptDraft.trim() && creationStore.promptDraft !== item.prompt) {
    replacement.value = item.prompt
    return
  }
  creationStore.promptDraft = item.prompt
  creationStore.referenceId = item.id
}

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key !== 'Escape') return
  if (lightboxOpen.value) {
    lightboxOpen.value = false
  } else if (ideasOpen.value) {
    ideasOpen.value = false
  }
}

watch(() => authStore.session, () => { replacement.value = null; historyOpen.value = false })
watch(
  () => uiStore.studioModal,
  (modal) => {
    if (modal === 'ideas') {
      uiStore.closeStudioModal()
      ideasOpen.value = true
    } else if (modal === 'recent') {
      uiStore.closeStudioModal()
      historyOpen.value = true
    }
  }
)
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
  window.addEventListener('keydown', onWindowKeydown)
  if (catalogStore.applications.length === 0 && !catalogStore.appsLoading) {
    await catalogStore.loadApplications()
  }
  syncRouteParams()
  await syncLiveWorkbench()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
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
  if (creationStore.activeTaskId !== taskId) {
    resetPostEditTools()
  }
  creationStore.activeTaskId = taskId
  if (typeof route.query.task === 'string' && route.query.task !== taskId) {
    void router.replace({ query: { ...route.query, task: taskId } })
  }
  if (creationStore.bgCompletedTaskId === taskId) {
    creationStore.bgCompletedTaskId = null
  }
}

function clearTaskSelection(): void {
  resetPostEditTools()
  beforeEditAssetId.value = null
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
      <!-- Right (via grid-area): White Studio Inspector (376px desktop) -->
      <section class="editor-column" aria-label="画面描述与参数">
        <div class="editor-scroll">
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
            <strong class="mode-tab active">单图</strong>
            <RouterLink class="mode-tab" :to="{ path: '/create', query: { templateId: multiStyleTargetId } }">多风格</RouterLink>
          </nav>

          <div class="editor-top">
            <div class="field-group">
              <label for="app-select" class="field-label">创作工具</label>
              <StudioSelect
                id="app-select"
                :model-value="creationStore.selectedAppId"
                :options="toolSelectOptions"
                aria-label="创作工具"
                @change="changeTool"
              />
            </div>

            <div v-if="creationStore.availableModels.length > 1" class="field-group">
              <label for="model-select" class="field-label">模型选择</label>
              <StudioSelect
                id="model-select"
                v-model="creationStore.selectedModelId"
                :options="modelSelectOptions"
                aria-label="模型选择"
              />
            </div>
          </div>

          <RoutingPolicyField
            v-if="currentRouting.routingPolicy && capability && capability.strategies.length > 1"
            id="creation-routing-policy"
            v-model="chosenPolicy"
            :strategies="capability.strategies"
            :disabled="submitting || isPendingInFlight"
          />

          <div class="field-group prompt-group">
            <div class="prompt-label-row">
              <label for="prompt-textarea" class="field-label">描述你想看到的画面</label>
              <button type="button" class="text-action-btn" @click="handleInsertExample">
                <PhMagicWand :size="14" />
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
              <div class="prompt-foot-right">
                <button v-if="creationStore.promptDraft" type="button" class="text-action-btn muted" @click="requestReplacement('')">清空</button>
                <span class="char-count tabular-nums" :class="{ over: isPromptOverLimit }">
                  {{ promptLength }} / {{ specSummaryQuote.maxPromptLength }}
                </span>
              </div>
            </div>
          </div>

          <small v-if="creationStore.storageError" class="status-hint" role="status">浏览器无法保存草稿，刷新前请备份描述。</small>
          <small v-else-if="catalogStore.appsError" class="status-hint" role="status">当前可编辑草稿，服务恢复后可获取报价。</small>

          <!-- Quick-start prompt inspirations for current tool -->
          <div v-if="quickStarterChips.length" class="starter-section">
            <div class="starter-head">
              <span class="starter-label">灵感速填</span>
              <button type="button" class="text-action-btn" @click="ideasOpen = true">更多参考</button>
            </div>
            <div class="starter-chips">
              <button
                v-for="chip in quickStarterChips"
                :key="chip.id"
                type="button"
                class="starter-chip"
                @click="requestReplacement(chip.prompt)"
              >
                {{ chip.title }}
              </button>
            </div>
          </div>

          <!-- Read-only model & fixed output specs card (Proposal 1 light surface) -->
          <div class="spec-summary">
            <div class="spec-row">
              <span class="spec-name">{{ specSummaryQuote.modelName }}</span>
              <span class="spec-badge">{{ specSummaryQuote.badgeText }}</span>
            </div>
            <div class="spec-meta tabular-nums">
              <span class="spec-pill">{{ specSummaryQuote.width }} × {{ specSummaryQuote.height }} PNG</span>
              <span class="spec-pill">每次 1 张</span>
              <span class="spec-pill">默认私有保存</span>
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
        </div>

        <!-- Pinned Credit Summary & Primary CTA -->
        <div class="submit-section">
          <div v-if="hasVerifiedQuote && displayedQuote" class="quote-summary-row">
            <span class="quote-summary-label">本次预估消耗</span>
            <strong class="quote-summary-cost tabular-nums">{{ displayedQuote.costCredits }} 点</strong>
          </div>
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
                本次冻结 {{ displayedQuote!.costCredits }} 点<template v-if="availableCredits !== null"> · 冻结后可用 {{ Math.max(0, availableCredits - displayedQuote!.costCredits) }} 点</template> · 失败或取消自动返还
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

      <!-- Left (via grid-area): Recraft Light Micro-Dot Canvas Stage -->
      <section ref="previewStageRef" class="preview-column studio-dot-canvas" aria-label="本次创作预览">
        <div class="preview-header">
          <div class="preview-title-wrap">
            <PhImageSquare :size="17" aria-hidden="true" class="stage-head-icon" />
            <h1 class="stage-title">{{ reference?.title ?? creationStore.currentApp.title }}</h1>
            <span class="preview-ratio mono tabular-nums">{{ specSummaryQuote.width }} × {{ specSummaryQuote.height }}</span>
            <span v-if="activeTask" class="status-badge" :class="statusMeta(activeTask.status).tone">
              {{ statusMeta(activeTask.status).label }}
            </span>
            <span v-else class="stage-ref-tag">参考图预览</span>
          </div>
          <div class="stage-zoom-tools" role="group" aria-label="画布缩放控制">
            <div class="zoom-capsule">
              <button type="button" class="zoom-cap-btn" aria-label="缩小画布" :disabled="zoom <= 75" @click="stepZoom(-25)">
                <PhMinus :size="14" />
              </button>
              <button type="button" class="zoom-cap-scale mono tabular-nums" aria-label="恢复原始大小" @click="resetZoom">
                {{ zoom }}%
              </button>
              <button type="button" class="zoom-cap-btn" aria-label="放大画布" :disabled="zoom >= 200" @click="stepZoom(25)">
                <PhPlus :size="14" />
              </button>
            </div>
            <button
              v-if="(!activeTask && cover) || (activeTask?.status === 'SUCCEEDED' && activeAssetId)"
              type="button"
              class="stage-expand-btn"
              aria-label="全图预览"
              @click="lightboxOpen = true"
            >
              <PhArrowsOutSimple :size="15" />
            </button>
          </div>
        </div>

        <div v-if="activeTask" class="stage-progress-wrap">
          <TaskProgress :task="activeTask" />
        </div>

        <div class="stage-frame">
          <!-- Idle: clearly labeled Example artwork -->
          <div v-if="!activeTask" class="stage-square" :class="{ 'with-reference': reference }">
            <img
              v-if="cover"
              :src="cover"
              :alt="reference?.title ?? creationStore.currentApp.title"
              class="stage-image sample-image"
              :style="{ transform: `scale(${zoom / 100})` }"
            />
            <div v-else class="stage-empty-placeholder">示例画面</div>
          </div>

          <!-- SUCCEEDED -->
          <div
            v-else-if="activeTask.status === 'SUCCEEDED' && activeAssetId"
            class="stage-square succeeded-stage"
            :class="{ 'is-masking': editMode === 'mask' }"
          >
            <!-- Before / After Interactive Split Comparison -->
            <div v-if="compareOpen && canCompare" class="compare-stage" :style="{ '--split': `${compareSplit}%` }">
              <div class="compare-layer">
                <div class="zoom-canvas-inner" :style="{ transform: `scale(${zoom / 100})`, filter: imageFilterCss }">
                  <PrivateImage :asset-id="activeAssetId" alt="当前成图" fit="contain" />
                </div>
              </div>
              <div class="compare-layer compare-before">
                <div class="zoom-canvas-inner" :style="{ transform: `scale(${zoom / 100})` }">
                  <PrivateImage
                    :asset-id="beforeEditAssetId && beforeEditAssetId !== activeAssetId ? beforeEditAssetId : activeAssetId"
                    alt="修改前原图"
                    fit="contain"
                  />
                </div>
              </div>
              <div class="compare-divider" aria-hidden="true">
                <span class="compare-knob"><PhArrowsLeftRight :size="14" weight="bold" /></span>
              </div>
              <span class="compare-badge left">修改前</span>
              <span class="compare-badge right">当前效果</span>
              <input
                v-model.number="compareSplit"
                type="range"
                min="0"
                max="100"
                step="1"
                class="compare-range"
                aria-label="左右拖动对比修改前后效果"
              />
            </div>

            <!-- Standard / Graded Image Display -->
            <div
              v-else
              class="zoom-canvas-inner image-materialize"
              :style="{ transform: `scale(${zoom / 100})`, filter: imageFilterCss }"
            >
              <PrivateImage
                :asset-id="activeAssetId"
                alt="已生成的创作作品"
                fit="contain"
              />
            </div>

            <!-- Interactive Brush Region Mask Overlay -->
            <CanvasMaskEditor
              v-if="editMode === 'mask'"
              :busy="submitting"
              :cost-label="hasVerifiedQuote && displayedQuote ? `${displayedQuote.costCredits} 点` : ''"
              @close="editMode = 'none'"
              @submit="handleMaskRegenerate"
            />

            <div v-if="editMode !== 'mask' && !compareOpen" class="stage-overlay-pill delivered">
              {{ hasGradeChanges ? '已应用调色预览' : '已保存为私有作品' }}
            </div>
          </div>

          <!-- QUEUED / SUBMITTING / RUNNING / DELIVERING / UNKNOWN -->
          <div v-else-if="isActiveTaskProcessing" class="stage-square state-surface processing-stage">
            <GenerationStageLoader
              :task="activeTask"
              :prompt-preview="creationStore.promptDraft"
              :cancelling="cancelling"
              @cancel="handleCancelTask"
              @refresh="handleRefreshTask"
            />
          </div>

          <!-- FAILED / CANCELLED -->
          <div v-else class="stage-square state-surface">
            <div class="stage-state-box">
              <PhXCircle :size="36" weight="duotone" class="state-icon danger" />
              <h3>{{ activeTask.status === 'CANCELLED' ? '任务已取消' : '生成未完成' }}</h3>
              <p>
                {{ activeTask.status === 'CANCELLED' ? '你已取消本次排队' : '任务未能完成出图' }}，已返还 {{ activeTask.costCredits }} 点至可用余额。右侧描述仍为你保留。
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

        <!-- Post-Generation Floating Studio Action Dock -->
        <div
          v-if="activeTask?.status === 'SUCCEEDED' && activeAssetId"
          class="post-edit-dock-wrap"
        >
          <!-- Variation Popover Tray -->
          <Transition name="studio-pop-up">
            <div v-if="editMode === 'vary'" class="edit-tray" role="region" aria-label="变体微调选项">
              <div class="edit-tray-head">
                <strong>基于当前作品二次微调</strong>
                <button type="button" class="tray-close-btn" aria-label="关闭微调面板" @click="editMode = 'none'">
                  <PhX :size="14" />
                </button>
              </div>
              <div class="vary-chips">
                <button
                  v-for="preset in variationPresets"
                  :key="preset.label"
                  type="button"
                  class="vary-chip"
                  :disabled="submitting"
                  @click="handleVariationSubmit(preset.suffix)"
                >
                  <PhSparkle :size="12" weight="fill" />
                  <span>{{ preset.label }}</span>
                </button>
              </div>
              <form class="vary-custom-form" @submit.prevent="handleVariationSubmit(varyCustomNote)">
                <input
                  v-model="varyCustomNote"
                  type="text"
                  class="vary-input"
                  placeholder="输入自定义微调要求，如：把背景换成雪后松林"
                  maxlength="240"
                />
                <button type="submit" class="btn btn-primary btn-sm" :disabled="!varyCustomNote.trim() || submitting">
                  二次生成
                </button>
              </form>
            </div>
          </Transition>

          <!-- Real-Time Studio Color Grading Tray -->
          <Transition name="studio-pop-up">
            <div v-if="editMode === 'adjust'" class="edit-tray" role="region" aria-label="调色精修选项">
              <div class="edit-tray-head">
                <strong>画布实时调色（免费无损导出）</strong>
                <div class="tray-head-right">
                  <button v-if="hasGradeChanges" type="button" class="text-action-btn" @click="resetGrade">重置</button>
                  <button type="button" class="tray-close-btn" aria-label="关闭调色面板" @click="editMode = 'none'">
                    <PhX :size="14" />
                  </button>
                </div>
              </div>
              <div class="vary-chips">
                <button
                  v-for="p in gradePresets"
                  :key="p.key"
                  type="button"
                  class="vary-chip"
                  :class="{ active: activeGradePreset === p.key }"
                  @click="applyGradePreset(p)"
                >
                  {{ p.label }}
                </button>
              </div>
              <div class="grade-sliders">
                <label class="grade-slider">
                  <span>亮度 <b class="tabular-nums">{{ grade.brightness }}%</b></span>
                  <input v-model.number="grade.brightness" type="range" min="70" max="135" @input="activeGradePreset = 'custom'" />
                </label>
                <label class="grade-slider">
                  <span>对比度 <b class="tabular-nums">{{ grade.contrast }}%</b></span>
                  <input v-model.number="grade.contrast" type="range" min="75" max="140" @input="activeGradePreset = 'custom'" />
                </label>
                <label class="grade-slider">
                  <span>饱和度 <b class="tabular-nums">{{ grade.saturate }}%</b></span>
                  <input v-model.number="grade.saturate" type="range" min="0" max="160" @input="activeGradePreset = 'custom'" />
                </label>
              </div>
            </div>
          </Transition>

          <!-- Primary Studio Action Bar -->
          <div class="post-edit-dock" role="toolbar" aria-label="成图后编辑操作">
            <button
              type="button"
              class="dock-btn"
              :class="{ active: editMode === 'mask' }"
              @click="toggleEditMode('mask')"
            >
              <PhPaintBrushBroad :size="15" weight="duotone" />
              <span>局部重绘</span>
            </button>
            <button
              type="button"
              class="dock-btn"
              :class="{ active: editMode === 'vary' }"
              @click="toggleEditMode('vary')"
            >
              <PhSparkle :size="15" weight="duotone" />
              <span>变体微调</span>
            </button>
            <button
              type="button"
              class="dock-btn"
              :class="{ active: editMode === 'adjust' || hasGradeChanges }"
              @click="toggleEditMode('adjust')"
            >
              <PhSlidersHorizontal :size="15" />
              <span>调色精修</span>
            </button>
            <button
              v-if="canCompare"
              type="button"
              class="dock-btn"
              :class="{ active: compareOpen }"
              @click="compareOpen = !compareOpen"
            >
              <PhSplitHorizontal :size="15" />
              <span>前后对比</span>
            </button>
            <button
              type="button"
              class="dock-btn"
              :disabled="loadingRecipe"
              @click="handleReusePromptToEditor"
            >
              <PhArrowCounterClockwise :size="15" />
              <span>复用描述</span>
            </button>
          </div>
        </div>

        <div v-if="activeTask" class="preview-footer">
          <template v-if="activeTask.status === 'SUCCEEDED' && activeAssetId">
            <div class="preview-footer-info">
              <span>已私密保存 · 消耗 {{ activeTask.costCredits }} 点</span>
            </div>
            <div class="preview-footer-actions">
              <button
                v-if="hasGradeChanges"
                type="button"
                class="btn btn-primary btn-sm"
                :disabled="exportingGraded"
                @click="handleExportGradedPng"
              >
                <PhDownloadSimple :size="15" weight="bold" />
                <span>{{ exportingGraded ? '正在导出…' : '导出精修 PNG' }}</span>
              </button>
              <button
                type="button"
                :class="hasGradeChanges ? 'btn btn-secondary btn-sm' : 'btn btn-primary btn-sm'"
                :disabled="downloading"
                @click="handleDownloadPng"
              >
                <PhDownloadSimple :size="15" weight="bold" />
                <span>{{ downloading ? '准备下载…' : '下载 PNG' }}</span>
              </button>
              <RouterLink
                :to="{ path: `/works/${activeAssetId}`, query: { fromTask: activeTask.taskId } }"
                class="btn btn-secondary btn-sm"
              >
                <PhShareNetwork :size="15" />
                <span>管理分享</span>
              </RouterLink>
            </div>
          </template>
          <template v-else>
            <div class="preview-footer-info tabular-nums">
              <span>
                <template v-if="activeTask.status === 'FAILED' || activeTask.status === 'CANCELLED'">
                  已返还 {{ activeTask.costCredits }} 点
                </template>
                <template v-else>
                  已冻结 {{ activeTask.costCredits }} 点
                </template>
              </span>
            </div>
          </template>
        </div>

        <!-- Docked White Bottom Recent Creations Strip (matches Proposal 1 Screen 03) -->
        <section class="recent-section" aria-label="最近任务">
          <div class="recent-bar-left">
            <span class="recent-label">最近单图创作</span>
            <div v-if="!authStore.isLoggedIn" class="recent-inline-empty">
              登录后可查看最近任务与已出图作品
            </div>
            <div v-else-if="creationStore.tasksLoading" class="recent-inline-empty">
              正在加载最近创作…
            </div>
            <div v-else-if="recentStripTasks.length === 0" class="recent-inline-empty">
              还没有创作记录，写下描述开始第一张作品
            </div>
            <div v-else class="recent-strip">
              <button
                v-for="task in recentStripTasks"
                :key="task.taskId"
                type="button"
                class="recent-tile"
                :class="{ selected: task.taskId === creationStore.activeTaskId }"
                :title="`${formatTaskDisplayTitle(task)} · ${task.costCredits} 点`"
                @click="selectTask(task.taskId)"
              >
                <div class="recent-thumb">
                  <PrivateImage
                    v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                    :asset-id="task.assets[0].assetId"
                    :alt="formatTaskDisplayTitle(task)"
                    fit="cover"
                    compact
                  />
                  <span v-else class="recent-status-dot" :class="statusMeta(task.status).tone" :title="statusMeta(task.status).label">
                    {{ statusMeta(task.status).label.slice(0, 2) }}
                  </span>
                </div>
              </button>
            </div>
          </div>

          <RouterLink to="/library" class="view-all-link">
            查看全部任务
            <PhArrowRight :size="14" />
          </RouterLink>
        </section>
      </section>
    </div>

    <ConfirmModal
      :open="replaceModalOpen"
      title="替换为示例描述？"
      message="当前输入框已有你编写的内容，插入示例将覆盖现有文字。确定要替换吗？"
      confirm-label="确认替换"
      cancel-label="保留原文"
      @confirm="confirmReplaceExample"
      @cancel="replaceModalOpen = false"
    />

    <Teleport to="body">
      <div
        v-if="ideasOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="找灵感"
        @click.self="ideasOpen = false"
      >
        <div class="modal-card ideas-modal">
          <div class="lightbox-head">
            <h3>找灵感 · {{ creationStore.currentApp.title }}</h3>
            <button type="button" class="stage-ico-btn" aria-label="关闭找灵感" @click="ideasOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="ideas-body">
            <p class="ideas-sub">点击任一参考画面即可带入提示词，留在当前画布继续微调。</p>
            <div class="ideas-grid">
              <button
                v-for="item in quickInspirationItems"
                :key="item.id"
                type="button"
                class="idea-card"
                @click="applyInspirationReference(item)"
              >
                <img :src="referenceImage(item)" :alt="item.title" />
                <strong>{{ item.title }}</strong>
                <span>{{ item.prompt }}</span>
              </button>
            </div>
            <div class="ideas-foot">
              <RouterLink to="/explore?tab=inspiration" class="btn btn-secondary btn-sm" @click="ideasOpen = false">
                浏览完整灵感图库 →
              </RouterLink>
            </div>
          </div>
        </div>
      </div>

      <div
        v-if="lightboxOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="全图预览"
        @click.self="lightboxOpen = false"
        @keydown.esc="lightboxOpen = false"
      >
        <div class="modal-card lightbox-card">
          <div class="lightbox-head">
            <h3>{{ activeTask ? formatTaskDisplayTitle(activeTask) : reference?.title ?? creationStore.currentApp.title }}</h3>
            <button type="button" class="stage-ico-btn" aria-label="关闭全图预览" @click="lightboxOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="lightbox-body">
            <PrivateImage
              v-if="activeTask?.status === 'SUCCEEDED' && activeAssetId"
              :asset-id="activeAssetId"
              alt="全图作品预览"
              fit="contain"
            />
            <img v-else-if="cover" :src="cover" :alt="reference?.title ?? creationStore.currentApp.title" class="lightbox-img" />
          </div>
        </div>
      </div>
    </Teleport>
  </main>
</template>

<style scoped>
.workbench-page {
  max-width: none;
  padding: 0;
  min-width: 0;
  overflow-x: clip;
}

.bg-complete-bar {
  margin: 12px 20px 0;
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

/* Proposal 1 Screen 03: Recraft Light Studio Split (Left dot canvas, Right crisp white inspector) */
.workbench-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 372px;
  grid-template-areas: 'stage inspector';
  height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
  min-height: 600px;
  align-items: stretch;
  overflow: hidden;
  max-width: 100%;
}

/* Right White Inspector */
.editor-column {
  grid-area: inspector;
  background: var(--bg-surface);
  box-shadow: inset 1px 0 0 var(--border-default);
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
  min-width: 0;
}

@media (prefers-reduced-motion: no-preference) {
  .editor-column {
    animation: inspector-slide-in 260ms var(--ease-out) both;
  }

  .stage-square {
    animation: stage-art-in 280ms var(--ease-out) both;
  }
}

@keyframes inspector-slide-in {
  from {
    opacity: 0;
    transform: translateX(14px);
  }
  to {
    opacity: 1;
    transform: translateX(0);
  }
}

@keyframes stage-art-in {
  from {
    opacity: 0;
    transform: translateY(8px) scale(0.985);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}

.editor-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 20px 18px;
  display: flex;
  flex-direction: column;
  gap: 15px;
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

.mode-picker {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 3px;
  padding: 3px;
  background: #f1f1ef;
  border: 1px solid rgba(24, 24, 27, 0.05);
  box-shadow: inset 0 1px 2px rgba(15, 23, 42, 0.045);
  border-radius: 11px;
  text-align: center;
  font-size: 13px;
}

.mode-tab {
  min-height: 32px;
  border-radius: 8.5px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 540;
  color: #60626a;
  transition: color 150ms var(--ease-out), background-color 150ms var(--ease-out), box-shadow 150ms var(--ease-out);
}

.mode-tab:hover {
  color: var(--text-primary);
}

.mode-tab.active {
  color: var(--text-primary);
  background: #ffffff;
  font-weight: 620;
  box-shadow:
    0 1px 3px rgba(15, 23, 42, 0.1),
    0 0 0 0.5px rgba(24, 24, 27, 0.06);
}

.editor-top {
  display: flex;
  flex-direction: column;
  gap: 12px;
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
  gap: 4px;
  min-height: 26px;
  padding: 0 8px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 560;
  transition: color 140ms var(--ease-out), background-color 140ms var(--ease-out), border-color 140ms var(--ease-out);
}

.text-action-btn:hover {
  color: var(--text-primary);
  background: rgba(24, 24, 27, 0.05);
  border-color: rgba(24, 24, 27, 0.07);
}

.text-action-btn.muted {
  color: var(--text-muted);
}

.prompt-textarea {
  min-height: 140px;
  resize: none;
}

.prompt-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.prompt-foot-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.browse-inspiration {
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
}

.browse-inspiration:hover {
  color: var(--text-primary);
  text-decoration: underline;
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

.status-hint {
  font-size: 12px;
  color: var(--text-muted);
}

.starter-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.starter-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.starter-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
}

.starter-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.starter-chip {
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  border-radius: var(--radius-pill);
  padding: 5px 12px;
  font-size: 12px;
  font-weight: 550;
  box-shadow: var(--btn-surface-shadow);
  transition:
    background 150ms var(--ease-out),
    color 150ms var(--ease-out),
    border-color 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

.starter-chip:hover {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  color: var(--text-primary);
  box-shadow: var(--btn-surface-shadow-hover);
  transform: translateY(-0.5px);
}

.starter-chip:active {
  transform: translateY(0.5px) scale(0.98);
}

.ideas-modal {
  max-width: min(640px, 94vw);
  max-height: 86dvh;
  display: flex;
  flex-direction: column;
}

.ideas-body {
  padding: 14px 20px 18px;
  overflow-y: auto;
  display: grid;
  gap: 12px;
}

.ideas-sub {
  margin: 0;
  font-size: 13px;
  color: var(--text-muted);
}

.ideas-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.idea-card {
  display: grid;
  gap: 6px;
  padding: 9px;
  border-radius: 12px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  text-align: left;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.idea-card:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-card-hover);
}

.idea-card img {
  width: 100%;
  aspect-ratio: 1.4;
  border-radius: 8px;
  object-fit: cover;
  background: var(--bg-subtle);
}

.idea-card strong {
  font-size: 13px;
  font-weight: 650;
  color: var(--text-primary);
}

.idea-card span {
  font-size: 12px;
  color: var(--text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  line-height: 1.45;
}

.ideas-foot {
  display: flex;
  justify-content: flex-end;
  padding-top: 4px;
}

/* Light Model Engine Card */
.spec-summary {
  padding: 12px 14px;
  border-radius: 12px;
  background: var(--bg-canvas);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.spec-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.spec-name {
  font-size: 13.5px;
  font-weight: 650;
  color: var(--text-primary);
}

.spec-badge {
  font-size: 11px;
  font-weight: 600;
  color: var(--tone-success-text);
  background: var(--tone-success-bg);
  border: 1px solid var(--tone-success-border);
  padding: 2px 8px;
  border-radius: var(--radius-pill);
}

.spec-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.spec-pill {
  font-size: 11.5px;
  font-weight: 550;
  color: var(--text-secondary);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  padding: 3px 8px;
  border-radius: 6px;
  white-space: nowrap;
}

.quote-error-banner {
  align-items: center;
}

.price-diff {
  margin-top: 4px;
  font-size: 13px;
}

/* Pinned Bottom Quote & Primary Charcoal CTA */
.submit-section {
  flex-shrink: 0;
  padding: 14px 20px 18px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.quote-summary-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
}

.quote-summary-label {
  font-size: 13px;
  font-weight: 550;
  color: var(--text-secondary);
}

.quote-summary-cost {
  font-size: 20px;
  font-weight: 700;
  color: var(--text-primary);
  letter-spacing: -0.02em;
}

.cost-hint {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.5;
}

.shortfall-text {
  color: var(--tone-warning-text);
  font-weight: 550;
}

/* Left Light Micro-Dot Canvas Stage */
.preview-column {
  grid-area: stage;
  display: flex;
  flex-direction: column;
  height: 100%;
  min-width: 0;
  overflow: hidden;
}

.preview-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px 12px;
  padding: 14px 24px 8px;
}

.preview-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1 1 auto;
}

.stage-head-icon {
  color: var(--text-secondary);
  flex-shrink: 0;
}

.stage-title {
  margin: 0;
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.015em;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.preview-ratio {
  font-size: 12.5px;
  color: var(--text-muted);
  white-space: nowrap;
  flex-shrink: 0;
}

.stage-ref-tag {
  font-size: 11.5px;
  font-weight: 550;
  color: var(--text-secondary);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  padding: 2px 9px;
  border-radius: var(--radius-pill);
  white-space: nowrap;
  flex-shrink: 0;
}

.preview-title-wrap .status-badge {
  flex-shrink: 0;
}

/* Floating White Capsule Zoom Bar */
.stage-zoom-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.zoom-capsule {
  display: inline-flex;
  align-items: center;
  padding: 3px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border: 1px solid rgba(24, 24, 27, 0.09);
  border-radius: 11px;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.9),
    0 2px 10px rgba(15, 23, 42, 0.07);
}

.zoom-cap-btn,
.zoom-cap-scale {
  min-height: 29px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color 140ms var(--ease-out), color 140ms var(--ease-out), transform 120ms var(--ease-out);
}

.zoom-cap-btn {
  width: 30px;
}

.zoom-cap-scale {
  padding: 0 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}

.zoom-cap-btn:hover:not(:disabled),
.zoom-cap-scale:hover {
  background: rgba(24, 24, 27, 0.06);
  color: var(--text-primary);
}

.zoom-cap-btn:active:not(:disabled),
.zoom-cap-scale:active {
  transform: scale(0.95);
}

.zoom-cap-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.stage-expand-btn,
.stage-ico-btn {
  width: 35px;
  min-height: 35px;
  border-radius: 10px;
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  box-shadow: var(--btn-surface-shadow);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background 150ms var(--ease-out), border-color 150ms var(--ease-out), color 150ms var(--ease-out), box-shadow 150ms var(--ease-out), transform 130ms var(--ease-out);
}

.stage-expand-btn:hover,
.stage-ico-btn:hover {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  color: var(--text-primary);
  box-shadow: var(--btn-surface-shadow-hover);
  transform: translateY(-0.5px);
}

.stage-expand-btn:active,
.stage-ico-btn:active {
  transform: translateY(0.5px) scale(0.96);
}

.stage-progress-wrap {
  padding: 4px 24px 0;
}

.stage-frame {
  flex: 1;
  display: grid;
  place-items: center;
  padding: 14px 24px;
  min-height: 0;
  overflow: hidden;
}

.stage-square {
  position: relative;
  width: min(78%, 490px, calc(100dvh - 300px));
  max-height: 100%;
  aspect-ratio: 1 / 1;
  border-radius: 16px;
  background: var(--bg-surface);
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 22px 48px rgba(24, 24, 27, 0.13), 0 2px 6px rgba(24, 24, 27, 0.05);
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-square.state-surface {
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-md);
}

.zoom-canvas-inner {
  width: 100%;
  height: 100%;
  transition: transform 200ms var(--ease-out);
}

.stage-image {
  width: 100%;
  height: 100%;
  object-fit: cover;
  background: var(--bg-subtle);
  transition: transform 200ms var(--ease-out);
}

.stage-empty-placeholder {
  color: var(--text-muted);
  font-size: 14px;
}

.stage-overlay-pill {
  position: absolute;
  left: 14px;
  bottom: 14px;
  padding: 5px 11px;
  border-radius: 8px;
  background: rgba(24, 24, 27, 0.72);
  backdrop-filter: blur(8px);
  font-size: 11.5px;
  font-weight: 550;
  color: #ffffff;
}

.stage-overlay-pill.delivered {
  background: rgba(4, 120, 87, 0.88);
  color: #ffffff;
}

.stage-state-box {
  padding: var(--space-6);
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
  font-weight: 650;
  color: var(--text-primary);
}

.stage-state-box p {
  margin: 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.6;
}

.state-icon.info { color: var(--tone-info-text); }
.state-icon.warning { color: var(--tone-warning-text); }
.state-icon.danger { color: var(--tone-danger-text); }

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

.stage-caption-line {
  padding: 0 24px 10px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

.preview-footer {
  padding: 10px 24px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.preview-footer-info {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-secondary);
}

.preview-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

/* Post-Generation Reveal Animation, Before/After Compare & Floating Edit Dock */
.processing-stage {
  padding: 0;
  border-color: rgba(24, 24, 27, 0.08);
}

.image-materialize {
  animation: art-materialize 480ms var(--ease-out) both;
}

@keyframes art-materialize {
  from {
    opacity: 0.4;
    filter: blur(10px);
    transform: scale(1.028);
  }
  to {
    opacity: 1;
  }
}

.compare-stage {
  position: relative;
  width: 100%;
  height: 100%;
  overflow: hidden;
  user-select: none;
}

.compare-layer {
  position: absolute;
  inset: 0;
}

.compare-before {
  clip-path: inset(0 calc(100% - var(--split, 50%)) 0 0);
}

.compare-divider {
  position: absolute;
  top: 0;
  bottom: 0;
  left: var(--split, 50%);
  width: 2px;
  background: rgba(255, 255, 255, 0.95);
  box-shadow: 0 0 10px rgba(0, 0, 0, 0.28);
  transform: translateX(-50%);
  pointer-events: none;
}

.compare-knob {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 30px;
  height: 30px;
  border-radius: 50%;
  background: #ffffff;
  color: var(--text-primary);
  border: 1px solid rgba(24, 24, 27, 0.14);
  box-shadow: 0 4px 12px rgba(15, 23, 42, 0.22);
  display: grid;
  place-items: center;
}

.compare-badge {
  position: absolute;
  top: 12px;
  padding: 3px 9px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.72);
  backdrop-filter: blur(8px);
  color: #ffffff;
  font-size: 11px;
  font-weight: 560;
  pointer-events: none;
}

.compare-badge.left { left: 12px; }
.compare-badge.right { right: 12px; }

.compare-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  opacity: 0;
  cursor: ew-resize;
  margin: 0;
}

.post-edit-dock-wrap {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 0 20px 10px;
}

.post-edit-dock {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  justify-content: center;
  gap: 5px;
  padding: 5px;
  border-radius: 13px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(14px);
  -webkit-backdrop-filter: blur(14px);
  border: 1px solid rgba(24, 24, 27, 0.09);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.92),
    0 6px 20px rgba(15, 23, 42, 0.09);
}

.dock-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  padding: 0 12px;
  border-radius: 9px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 560;
  transition: background 150ms var(--ease-out), border-color 150ms var(--ease-out), color 150ms var(--ease-out), box-shadow 150ms var(--ease-out), transform 130ms var(--ease-out);
}

.dock-btn:hover:not(:disabled) {
  background: rgba(24, 24, 27, 0.055);
  color: var(--text-primary);
}

.dock-btn:active:not(:disabled) {
  transform: scale(0.975);
}

.dock-btn.active {
  background: var(--btn-primary-bg);
  border-color: #161619;
  color: #ffffff;
  box-shadow: var(--btn-primary-shadow);
}

.dock-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.edit-tray {
  position: absolute;
  bottom: calc(100% + 6px);
  left: 50%;
  transform: translateX(-50%);
  z-index: 22;
  width: min(calc(100% - 28px), 520px);
  padding: 12px 14px;
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.96);
  backdrop-filter: blur(16px);
  -webkit-backdrop-filter: blur(16px);
  border: 1px solid rgba(24, 24, 27, 0.1);
  box-shadow: 0 14px 36px rgba(15, 23, 42, 0.16);
  display: grid;
  gap: 10px;
}

.edit-tray-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.edit-tray-head strong {
  font-size: 13px;
  font-weight: 620;
  color: var(--text-primary);
}

.tray-head-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tray-close-btn {
  width: 26px;
  height: 26px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.tray-close-btn:hover {
  background: rgba(24, 24, 27, 0.06);
  color: var(--text-primary);
}

.vary-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.vary-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 29px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 550;
  box-shadow: var(--btn-surface-shadow);
  transition: background 140ms ease, border-color 140ms ease, color 140ms ease;
}

.vary-chip:hover:not(:disabled) {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  color: var(--text-primary);
}

.vary-chip.active {
  background: var(--btn-primary-bg);
  border-color: #161619;
  color: #ffffff;
}

.vary-custom-form {
  display: flex;
  align-items: center;
  gap: 8px;
}

.vary-input {
  flex: 1;
  min-width: 0;
  height: 34px;
  padding: 0 11px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-primary);
  font-size: 12.5px;
}

.vary-input:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.grade-sliders {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.grade-slider {
  display: grid;
  gap: 5px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.grade-slider span {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.grade-slider b {
  font-weight: 600;
  color: var(--text-primary);
}

.grade-slider input[type='range'] {
  width: 100%;
  accent-color: var(--brand-primary);
  cursor: pointer;
}

@media (max-width: 640px) {
  .grade-sliders {
    grid-template-columns: 1fr;
  }
}

/* Docked White Bottom Recent Creations Bar (Proposal 1 Screen 03) */
.recent-section {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 24px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface);
}

.recent-bar-left {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
  flex: 1;
}

.recent-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-secondary);
  white-space: nowrap;
  flex-shrink: 0;
}

.recent-inline-empty {
  font-size: 12.5px;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.recent-strip {
  display: flex;
  align-items: center;
  gap: 8px;
  overflow-x: auto;
  padding: 2px 0;
}

.recent-tile {
  width: 48px;
  height: 48px;
  padding: 2px;
  border: 1.5px solid var(--border-default);
  border-radius: 10px;
  background: var(--bg-surface);
  flex-shrink: 0;
  overflow: hidden;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.recent-tile:hover {
  border-color: var(--border-strong);
}

.recent-tile.selected {
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 1px var(--brand-primary);
}

.recent-thumb {
  width: 100%;
  height: 100%;
  border-radius: 7px;
  background: var(--bg-subtle);
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
}

.recent-status-dot {
  font-size: 10px;
  font-weight: 650;
  padding: 2px 4px;
  border-radius: 4px;
  color: var(--text-secondary);
}

.recent-status-dot.warning { background: var(--tone-warning-bg); color: var(--tone-warning-text); }
.recent-status-dot.info { background: var(--tone-info-bg); color: var(--tone-info-text); }
.recent-status-dot.danger { background: var(--tone-danger-bg); color: var(--tone-danger-text); }
.recent-status-dot.success { background: var(--tone-success-bg); color: var(--tone-success-text); }

.view-all-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-secondary);
  white-space: nowrap;
  flex-shrink: 0;
}

.view-all-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

.history {
  display: grid;
  gap: 6px;
  min-width: 0;
}

.history button:not(.text-action-btn) {
  font: inherit;
  font-size: 12.5px;
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  background: var(--bg-subtle);
  border-radius: 8px;
  padding: 7px 9px;
  text-align: left;
  overflow-wrap: anywhere;
}

.lightbox-card {
  max-width: min(820px, 92vw);
}

.lightbox-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px;
  border-bottom: 1px solid var(--border-subtle);
}

.lightbox-head h3 {
  margin: 0;
  font-size: 16px;
}

.lightbox-body {
  padding: 18px 20px 20px;
}

.lightbox-img {
  width: 100%;
  max-height: 70dvh;
  object-fit: contain;
  border-radius: 10px;
  background: var(--bg-subtle);
}

@media (max-width: 1040px) {
  .workbench-grid {
    grid-template-columns: minmax(0, 1fr) 332px;
  }
}

@media (max-width: 820px) {
  .workbench-grid {
    grid-template-columns: 1fr;
    grid-template-areas:
      'stage'
      'inspector';
    height: auto;
    min-height: auto;
    overflow: visible;
  }

  .preview-column {
    height: auto;
    overflow: visible;
    grid-template-rows: auto auto auto auto auto;
  }

  .preview-header {
    padding: 12px 14px 6px;
    flex-wrap: nowrap;
  }

  .stage-ref-tag {
    display: none;
  }

  .stage-frame {
    padding: 12px 14px;
  }

  .stage-square {
    width: min(92%, 320px);
  }

  .recent-section {
    padding: 10px 14px;
    flex-wrap: wrap;
    gap: 8px 12px;
  }

  .editor-column {
    height: auto;
    overflow: visible;
    box-shadow: none;
    border-top: 1px solid var(--border-default);
    padding-bottom: calc(var(--mobile-tab-height) + 12px);
  }

  .editor-scroll {
    overflow: visible;
    padding: 16px 14px 12px;
  }

  .submit-section {
    padding: 12px 14px 18px;
  }

  .preview-footer {
    padding: 10px 14px;
  }

  .preview-footer-actions {
    width: 100%;
  }

  .preview-footer-actions .btn {
    flex: 1;
  }
}

@media (max-width: 520px) {
  .recent-bar-left {
    flex-wrap: wrap;
    gap: 4px 10px;
  }

  .recent-inline-empty {
    white-space: normal;
  }

  .preview-ratio {
    display: none;
  }

  .zoom-cap-btn {
    width: 28px;
    min-height: 30px;
  }

  .zoom-cap-scale {
    min-height: 30px;
    padding: 0 6px;
    font-size: 12px;
  }

  .stage-expand-btn {
    width: 30px;
    min-height: 30px;
  }

  .prompt-foot {
    gap: 6px;
    flex-wrap: wrap;
  }
}
</style>
