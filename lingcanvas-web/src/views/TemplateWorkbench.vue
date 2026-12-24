<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsOutSimple,
  PhCaretDown,
  PhCheck,
  PhImageSquare,
  PhMinus,
  PhPaintBrushBroad,
  PhPlus,
  PhShuffle,
  PhSparkle,
  PhX
} from '@phosphor-icons/vue'
import StylePresets from '@/components/StylePresets.vue'
import { findBatchByRequest, listBatches, listTemplates, listTemplateModels, previewBatch, submitBatch } from '@/api/templates'
import { ApiError, retryDeadline } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCreditsStore } from '@/stores/credits'
import type {
  BatchAccepted,
  BatchPreview,
  BatchPreviewInput,
  BatchSummary,
  CreationTemplate,
  TemplateModel
} from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { createIdempotencyKey, formatBatchDisplayTitle } from '@/utils/format'
import ConfirmModal from '@/components/ConfirmModal.vue'
import RoutingPolicyField from '@/components/RoutingPolicyField.vue'
import type { RoutingPolicy } from '@/types/api'
import { availableRoutingPolicy, routingLabels, routingSelection } from '@/utils/routing'

const props = defineProps<{ templateId: string }>()
const auth = useAuthStore()
const ui = useUiStore()
const route = useRoute()
const router = useRouter()
const batchDraft = useBatchDraftStore()
const credits = useCreditsStore()

const allTemplates = ref<CreationTemplate[]>([])
const template = ref<CreationTemplate>()
const templateLoading = ref(false)
const templateError = ref('')
const models = ref<TemplateModel[]>([])
const modelsLoading = ref(false)
const modelsError = ref('')
const fields = ref<Record<string, string>>({})
const styles = ref<string[]>([])
const modelId = ref('')
const chosenPolicy = ref<RoutingPolicy>('FIXED')
const preview = ref<BatchPreview>()
const previewInput = ref<BatchPreviewInput>()
const previewLoading = ref(false)
const previewError = ref('')
const errorField = ref('')
const errorIndex = ref<number>()
const templateChanged = ref(false)
const confirmOpen = ref(false)
const submitting = ref(false)
const canResend = ref(false)
const submitError = ref('')
const insufficientCredits = ref(false)
const retryAt = ref(0)

// V2 Canvas stage preview & inspector ergonomic state
const previewStyleKey = ref<string>('')
const zoom = ref(100)
const lightboxOpen = ref(false)
const themeMenuOpen = ref(false)
const themeMenuRef = ref<HTMLElement | null>(null)
const extrasOpen = ref(false)

// Topbar studio modals ("找灵感" & "最近创作")
const ideasSelectedId = ref<string>('')
const recentTab = ref<'drafts' | 'submitted'>('drafts')
const recentBatches = ref<BatchSummary[]>([])
const recentBatchesLoading = ref(false)
let suppressDraftSave = false

const pending = computed(() => (batchDraft.pending?.userId === auth.session?.userId ? batchDraft.pending : null))
const selectedModel = computed(() => models.value.find((model) => model.modelId === modelId.value))
const currentRouting = computed(() => routingSelection(selectedModel.value, chosenPolicy.value))
const demoUnit = ref<number | null>()
const demoLimit = ref<number>()
const unit = computed(() => (selectedModel.value ? selectedModel.value.unitCredits : demoUnit.value))
const maxStyles = computed(() =>
  Math.min(selectedModel.value?.maxBatchSize ?? demoLimit.value ?? Infinity, template.value?.styles.length ?? 0)
)
const recommended = computed(
  () =>
    template.value?.recommended
      ?.filter((key) => template.value?.styles.some((style) => style.key === key))
      .slice(0, maxStyles.value) ?? []
)
const selectedStyles = computed(
  () => styles.value.flatMap((key) => template.value?.styles.filter((s) => s.key === key && s.image) ?? [])
)
const styleLabel = computed(() => new Map(template.value?.styles.map((style) => [style.key, style.label])))

const primaryField = computed(() => {
  const list = template.value?.fields ?? []
  return list.find((f) => f.required) ?? list[0] ?? null
})

const secondaryFields = computed(() => {
  const list = template.value?.fields ?? []
  const primaryKey = primaryField.value?.key
  return list.filter((f) => f.key !== primaryKey)
})

const filledSecondaryCount = computed(() =>
  secondaryFields.value.filter((f) => (fields.value[f.key] ?? '').trim().length > 0).length
)

const secondarySummaryLabel = computed(() => {
  const names = secondaryFields.value.map((f) => f.label).join('、')
  return filledSecondaryCount.value > 0 ? `补充${names} · 已填 ${filledSecondaryCount.value} 项` : `补充${names}`
})

const overLengthFields = computed(() =>
  (template.value?.fields ?? []).filter((f) => (fields.value[f.key]?.length ?? 0) > f.maxLength)
)

const hasFieldLengthError = computed(() => overLengthFields.value.length > 0)

const activeStageStyle = computed(() => {
  const list = template.value?.styles ?? []
  if (!list.length) return null
  return list.find((s) => s.key === previewStyleKey.value) ?? list[0]
})

const stageImageSrc = computed(() => activeStageStyle.value?.image || template.value?.cover || '')
const isStageStyleSelected = computed(() =>
  Boolean(activeStageStyle.value && styles.value.includes(activeStageStyle.value.key))
)
const stageCaption = computed(() => {
  if (!activeStageStyle.value) return template.value?.example?.description || '构图参考'
  return `${activeStageStyle.value.label} · ${isStageStyleSelected.value ? '已选' : '仅预览'}`
})

const estimatedCost = computed(() => (unit.value != null ? styles.value.length * unit.value : null))
const postFreezeAvailable = computed(() => {
  if (!auth.isLoggedIn || credits.balance == null || estimatedCost.value == null) return null
  return credits.balance.available - estimatedCost.value
})

const ideasPreviewTemplate = computed(
  () => allTemplates.value.find((t) => t.templateId === ideasSelectedId.value) ?? template.value ?? allTemplates.value[0]
)

const otherSavedDrafts = computed(() =>
  batchDraft.recentTemplateDrafts.filter((item) => item.templateId !== template.value?.templateId)
)

let templateRequest: AbortController | undefined
let modelsRequest: AbortController | undefined
let previewRequest: AbortController | undefined
let submissionRequest: AbortController | undefined
let batchesRequest: AbortController | undefined

function stepZoom(delta: number): void {
  zoom.value = Math.min(200, Math.max(75, zoom.value + delta))
}

function resetZoom(): void {
  zoom.value = 100
}

function previewStyleOnly(key: string): void {
  previewStyleKey.value = key
  zoom.value = 100
}

function clearPreview(): void {
  previewRequest?.abort()
  preview.value = undefined
  previewInput.value = undefined
  confirmOpen.value = false
  previewLoading.value = false
  previewError.value = ''
  errorField.value = ''
  errorIndex.value = undefined
}

function resetDraft(): void {
  suppressDraftSave = true
  fields.value = {}
  styles.value = []
  modelId.value = ''
  chosenPolicy.value = 'FIXED'
  extrasOpen.value = false
  clearPreview()
  suppressDraftSave = false
}

function persistCurrentTemplateDraft(): void {
  if (suppressDraftSave || !template.value) return
  batchDraft.saveTemplateDraft({
    templateId: template.value.templateId,
    templateTitle: template.value.title,
    fields: fields.value,
    styles: styles.value,
    previewStyleKey: previewStyleKey.value,
    cover: activeStageStyle.value?.image || template.value.cover
  })
}

function switchTemplate(targetId: string): void {
  themeMenuOpen.value = false
  if (targetId === props.templateId) return
  persistCurrentTemplateDraft()
  void router.push({ path: '/create', query: { templateId: targetId } })
}

async function loadTemplate(preserveDraft = false): Promise<void> {
  templateRequest?.abort()
  modelsRequest?.abort()
  const current = new AbortController()
  templateRequest = current
  templateLoading.value = true
  templateError.value = ''
  templateChanged.value = false
  if (!preserveDraft) {
    template.value = undefined
    resetDraft()
  }
  models.value = []
  modelsLoading.value = false
  modelsError.value = ''
  clearPreview()
  try {
    const result = await listTemplates(current.signal)
    if (current.signal.aborted) return
    allTemplates.value = result.items
    demoUnit.value = result.demoUnitCredits
    demoLimit.value = result.demoBatchLimit
    const next = result.items.find((item) => item.templateId === props.templateId)
    template.value = next
    if (next) {
      previewStyleKey.value = next.styles[0]?.key ?? ''
      ideasSelectedId.value = next.templateId
    }
    suppressDraftSave = true
    if (next && preserveDraft) {
      fields.value = Object.fromEntries(next.fields.map((field) => [field.key, fields.value[field.key] ?? '']))
      styles.value = styles.value.filter((key) => next.styles.some((style) => style.key === key))
    }
    const saved = batchDraft.draft
    if (next && saved && saved.userId === auth.session?.userId && saved.input.templateId === next.templateId) {
      fields.value = Object.fromEntries(next.fields.map((field) => [field.key, saved.input.fields[field.key] ?? '']))
      styles.value = saved.input.styles.filter((key) => next.styles.some((style) => style.key === key))
      modelId.value = saved.input.modelId
      chosenPolicy.value = saved.input.routingPolicy ?? 'FIXED'
      batchDraft.discardDraft()
    } else if (next && !preserveDraft) {
      const handoff = batchDraft.consumeComposerHandoff(next.templateId, auth.session?.userId ?? '')
      const qDraft = typeof route.query.draft === 'string' ? route.query.draft.trim() : ''
      const qStyle = typeof route.query.style === 'string' ? route.query.style.trim() : ''
      const incomingText = handoff?.text ?? qDraft
      const incomingStyle = handoff?.styleKey ?? qStyle

      if (incomingText) {
        const primary = next.fields.find((f) => f.key === 'subject') ?? next.fields[0]
        if (primary) {
          // NEVER silently truncate user input; preserve full text & show inline warning if > maxLength
          fields.value = { ...(handoff?.extras ?? {}), [primary.key]: incomingText }
        }
        if (incomingStyle && next.styles.some((s) => s.key === incomingStyle)) {
          styles.value = [incomingStyle]
          previewStyleKey.value = incomingStyle
        } else if (next.recommended?.length) {
          const validRec = next.recommended.filter((key) => next.styles.some((s) => s.key === key)).slice(0, demoLimit.value ?? 6)
          if (validRec.length) {
            styles.value = validRec
            previewStyleKey.value = validRec[0]
          }
        }
      } else {
        const restored = batchDraft.getTemplateDraft(next.templateId)
        if (restored) {
          fields.value = Object.fromEntries(next.fields.map((field) => [field.key, restored.fields[field.key] ?? '']))
          styles.value = restored.styles.filter((key) => next.styles.some((style) => style.key === key))
          if (restored.previewStyleKey && next.styles.some((s) => s.key === restored.previewStyleKey)) {
            previewStyleKey.value = restored.previewStyleKey
          }
        }
        if (incomingStyle && next.styles.some((s) => s.key === incomingStyle) && !styles.value.includes(incomingStyle)) {
          styles.value = [incomingStyle]
          previewStyleKey.value = incomingStyle
        }
      }
    }
    if (next) {
      const secondaryHasError = next.fields
        .filter((f) => f.key !== (next.fields.find((x) => x.required) ?? next.fields[0])?.key)
        .some((f) => (fields.value[f.key]?.length ?? 0) > f.maxLength)
      if (secondaryHasError) extrasOpen.value = true
    }
    suppressDraftSave = false
    if (next && auth.isLoggedIn) void loadModels(!preserveDraft)
  } catch (err) {
    suppressDraftSave = false
    if (!current.signal.aborted) templateError.value = formatApiErrorMessage(err, '暂时无法加载这个模板。')
  } finally {
    if (!current.signal.aborted) templateLoading.value = false
  }
}

async function loadModels(chooseDemo = false): Promise<void> {
  modelsRequest?.abort()
  models.value = []
  modelsError.value = ''
  const currentTemplate = template.value
  if (!currentTemplate || !auth.isLoggedIn) {
    modelsLoading.value = false
    return
  }
  const current = new AbortController()
  modelsRequest = current
  modelsLoading.value = true
  try {
    const result = await listTemplateModels(currentTemplate.templateId, currentTemplate.version, current.signal)
    if (!current.signal.aborted) {
      models.value = result.items
      if (chooseDemo && !modelId.value && models.value.length === 1 && models.value[0].mode === 'DEMO') {
        modelId.value = models.value[0].modelId
      }
      chosenPolicy.value = availableRoutingPolicy(selectedModel.value?.strategies, chosenPolicy.value)
    }
  } catch (err) {
    if (!current.signal.aborted) {
      templateChanged.value = err instanceof ApiError && err.code === 'TEMPLATE_CHANGED'
      modelsError.value = formatApiErrorMessage(err, '暂时无法获取可用模型。')
    }
  } finally {
    if (!current.signal.aborted) modelsLoading.value = false
  }
}

async function requestPreview(): Promise<void> {
  const currentTemplate = template.value
  if (
    !currentTemplate ||
    !auth.isLoggedIn ||
    !selectedModel.value ||
    !styles.value.length ||
    styles.value.length > maxStyles.value ||
    hasFieldLengthError.value ||
    templateChanged.value ||
    pending.value
  )
    return
  clearPreview()
  submitError.value = ''
  insufficientCredits.value = false
  const current = new AbortController()
  previewRequest = current
  previewLoading.value = true
  try {
    const input = {
      templateId: currentTemplate.templateId,
      templateVersion: currentTemplate.version,
      modelId: modelId.value,
      fields: { ...fields.value },
      styles: [...styles.value],
      ...currentRouting.value
    }
    const result = await previewBatch(input, current.signal)
    if (!current.signal.aborted) {
      previewInput.value = input
      preview.value = result
    }
  } catch (err) {
    if (current.signal.aborted) return
    previewError.value = formatApiErrorMessage(err, '无法计算报价，请稍后重试。')
    if (err instanceof ApiError) {
      const detail = err.details
      if (typeof detail?.field === 'string') {
        errorField.value = detail.field
        if (secondaryFields.value.some((f) => f.key === detail.field)) {
          extrasOpen.value = true
        }
      }
      if (typeof detail?.itemIndex === 'number') errorIndex.value = detail.itemIndex
      if (err.code === 'TEMPLATE_CHANGED') templateChanged.value = true
      if (['MODEL_UNAVAILABLE', 'TRIAL_LIMIT', 'CAPABILITY_CHANGED'].includes(err.code)) {
        submitError.value = previewError.value
        previewError.value = ''
        void loadModels()
      }
    }
  } finally {
    if (!current.signal.aborted) previewLoading.value = false
  }
}

function applyExample(): void {
  if (template.value) fields.value = { ...fields.value, ...template.value.example.fields }
}

function randomIdea(): void {
  if (!template.value) return
  const choices = [template.value.example.fields, ...(template.value.ideas ?? [])].filter((idea) =>
    Object.keys(idea).some((key) => idea[key] !== fields.value[key])
  )
  if (choices.length) fields.value = { ...fields.value, ...choices[Math.floor(Math.random() * choices.length)] }
}

function applyIdeaFromModal(keepMyPrompt: boolean): void {
  const chosen = ideasPreviewTemplate.value
  if (!chosen) return
  ui.closeStudioModal()
  if (chosen.templateId === template.value?.templateId && keepMyPrompt) {
    ui.pushToast('已在当前主题，保留原有选择', 'neutral')
    return
  }
  persistCurrentTemplateDraft()
  const myPrimaryText = primaryField.value ? (fields.value[primaryField.value.key] ?? '').trim() : ''
  if (keepMyPrompt && myPrimaryText) {
    batchDraft.setComposerHandoff(
      { templateId: chosen.templateId, text: myPrimaryText },
      auth.session?.userId ?? ''
    )
    ui.pushToast('已保留描述，画风已更新', 'neutral')
  } else {
    const targetPrimary = chosen.fields.find((f) => f.required) ?? chosen.fields[0]
    const sampleSubject = (targetPrimary && chosen.example.fields[targetPrimary.key]) || chosen.example.description
    batchDraft.setComposerHandoff(
      {
        templateId: chosen.templateId,
        text: sampleSubject,
        extras: chosen.example.fields
      },
      auth.session?.userId ?? ''
    )
    ui.pushToast('已带入示例，原草稿可在「最近创作」中找回', 'neutral')
  }
  if (chosen.templateId === props.templateId) {
    void loadTemplate(false)
  } else {
    void router.push({ path: '/create', query: { templateId: chosen.templateId } })
  }
}

async function loadRecentBatches(): Promise<void> {
  if (!auth.isLoggedIn) {
    recentBatches.value = []
    return
  }
  batchesRequest?.abort()
  const current = new AbortController()
  batchesRequest = current
  recentBatchesLoading.value = true
  try {
    const page = await listBatches(null, current.signal)
    if (!current.signal.aborted) {
      recentBatches.value = page.items.slice(0, 8)
    }
  } catch {
    // Keep drawer open even if recent batches fetch fails.
  } finally {
    if (!current.signal.aborted) recentBatchesLoading.value = false
  }
}

function accepted(result: BatchAccepted): void {
  batchDraft.setPending(null)
  batchDraft.discardDraft()
  void credits.refreshBalance()
  void router.push({ name: 'batch-detail', params: { batchId: result.batchId } })
}

function waitForRetry(deadline: number): boolean {
  const seconds = Math.ceil((deadline - Date.now()) / 1000)
  if (seconds <= 0) return false
  submitError.value = `服务暂时繁忙，请在 ${seconds} 秒后重试。`
  return true
}

function deferPending(error: ApiError): void {
  if (!pending.value) return
  const deadline = retryDeadline(error.retryAfter)
  batchDraft.setPending({ ...pending.value, retryAt: deadline })
  if (!waitForRetry(deadline)) submitError.value = formatApiErrorMessage(error)
}

async function checkPending(): Promise<void> {
  if (!pending.value || submitting.value) return
  if (waitForRetry(pending.value.retryAt ?? 0)) return
  const { requestId } = pending.value
  const controller = new AbortController()
  submissionRequest = controller
  submitting.value = true
  canResend.value = false
  try {
    const found = await findBatchByRequest(requestId, AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]))
    if (!controller.signal.aborted) accepted(found)
  } catch (error) {
    if (controller.signal.aborted) return
    if (error instanceof ApiError && error.status === 429) {
      deferPending(error)
      return
    }
    canResend.value = error instanceof ApiError && error.status === 404
    submitError.value = canResend.value
      ? '暂未查到受理结果。你可以再次核对，或按原请求重发。'
      : formatApiErrorMessage(error, '暂时无法核对，请稍后再试。')
  } finally {
    if (!controller.signal.aborted) submitting.value = false
  }
}

async function sendPending(resending = true): Promise<void> {
  const snapshot = pending.value
  if (!snapshot || submitting.value) return
  if (waitForRetry(snapshot.retryAt ?? 0)) return
  const controller = new AbortController()
  submissionRequest = controller
  submitting.value = true
  canResend.value = false
  submitError.value = ''
  let verify = false
  try {
    const result = await submitBatch(
      snapshot.input,
      snapshot.requestId,
      AbortSignal.any([controller.signal, AbortSignal.timeout(12000)])
    )
    if (!controller.signal.aborted) accepted(result)
  } catch (error) {
    if (controller.signal.aborted) return
    if (resending) {
      if (error instanceof ApiError && error.status === 429) deferPending(error)
      else {
        submitError.value = '重发未确认原请求的结果，请继续核对。'
        verify = true
      }
    } else if (
      error instanceof ApiError &&
      ((error.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 401) ||
        error.code === 'BATCH_DISABLED')
    ) {
      batchDraft.setPending(null)
      submitError.value = formatApiErrorMessage(error, '批次提交失败，请检查后再试。')
      if (error.code === 'TEMPLATE_CHANGED') templateChanged.value = true
      if (
        ['PRICE_CHANGED', 'TEMPLATE_CHANGED', 'PREVIEW_CHANGED', 'TRIAL_LIMIT', 'MODEL_UNAVAILABLE', 'CAPABILITY_CHANGED'].includes(
          error.code
        )
      ) {
        clearPreview()
      }
      if (['TRIAL_LIMIT', 'MODEL_UNAVAILABLE', 'CAPABILITY_CHANGED'].includes(error.code)) void loadModels()
      if (error.status === 429) {
        retryAt.value = retryDeadline(error.retryAfter)
        if (typeof error.details?.current === 'number' && typeof error.details.limit === 'number') {
          submitError.value += ` 当前 ${error.details.current}，上限 ${error.details.limit}。`
        }
      }
      insufficientCredits.value = error.code === 'INSUFFICIENT_CREDITS'
      if (insufficientCredits.value) batchDraft.saveDraft(snapshot.userId, snapshot.input)
    } else {
      submitError.value = '暂时无法确认是否已受理。'
      verify = true
    }
  } finally {
    if (!controller.signal.aborted) submitting.value = false
  }
  if (verify) await checkPending()
}

function confirmBatch(): void {
  confirmOpen.value = false
  if (!preview.value || !previewInput.value || !auth.session || pending.value || submitting.value) return
  if (retryAt.value > Date.now()) {
    submitError.value = `请在 ${Math.ceil((retryAt.value - Date.now()) / 1000)} 秒后重试。`
    return
  }
  const { pricingVersion, previewHash } = preview.value
  batchDraft.setPending({
    userId: auth.session.userId,
    requestId: createIdempotencyKey('BATCH'),
    input: { ...previewInput.value, pricingVersion, previewHash },
    submittedAt: Date.now()
  })
  void sendPending(false)
}

function onOutsideClick(event: MouseEvent): void {
  if (themeMenuRef.value && !themeMenuRef.value.contains(event.target as Node)) {
    themeMenuOpen.value = false
  }
}

watch(styles, (next, prev) => {
  const added = next.find((key) => !prev?.includes(key))
  if (added) previewStyleKey.value = added
})

watch(
  () => ui.studioModal,
  (modal) => {
    if (modal === 'ideas' && template.value) {
      ideasSelectedId.value = template.value.templateId
    }
    if (modal === 'recent') {
      void loadRecentBatches()
    }
  }
)

watch(() => props.templateId, () => void loadTemplate(), { immediate: true })
watch(
  () => auth.session,
  (session, previous) => {
    modelsRequest?.abort()
    submissionRequest?.abort()
    batchesRequest?.abort()
    submitting.value = false
    submitError.value = ''
    insufficientCredits.value = false
    retryAt.value = 0
    clearPreview()
    if (previous && previous.userId !== session?.userId) resetDraft()
    if (session && batchDraft.pending && batchDraft.pending.userId !== session.userId) batchDraft.reset()
    void loadModels(!previous)
    void checkPending()
  },
  { flush: 'sync' }
)
watch(
  modelId,
  () => {
    chosenPolicy.value = availableRoutingPolicy(selectedModel.value?.strategies, 'FIXED')
  },
  { flush: 'sync' }
)
watch(
  [fields, styles, modelId, chosenPolicy],
  () => {
    clearPreview()
    persistCurrentTemplateDraft()
  },
  { deep: true, flush: 'sync' }
)

onMounted(() => {
  auth.init()
  document.addEventListener('click', onOutsideClick)
  void checkPending()
})
onBeforeUnmount(() => {
  document.removeEventListener('click', onOutsideClick)
})
onScopeDispose(() => {
  templateRequest?.abort()
  modelsRequest?.abort()
  previewRequest?.abort()
  submissionRequest?.abort()
  batchesRequest?.abort()
})
</script>

<template>
  <main class="studio-workbench">
    <div v-if="templateLoading" class="page-container">
      <p class="panel state" role="status">正在加载模板…</p>
    </div>
    <div v-else-if="templateError" class="page-container">
      <div class="notice-banner danger state" role="alert">
        <span>{{ templateError }}</span>
        <button class="btn btn-secondary btn-sm" type="button" @click="loadTemplate(true)">重新加载</button>
      </div>
    </div>
    <div v-else-if="!template" class="page-container">
      <div class="panel state">
        <h1 class="page-title">该模板当前不可用</h1>
        <RouterLink to="/templates" class="btn btn-secondary btn-sm">返回模板列表</RouterLink>
      </div>
    </div>

    <form v-else class="studio-split" @submit.prevent="requestPreview">
      <!-- Left: V2 Light Micro-Dot Canvas Stage -->
      <section class="studio-stage studio-dot-canvas" aria-label="画风参考预览画布">
        <div class="stage-bar">
          <div class="stage-title-group">
            <PhImageSquare :size="17" class="stage-icon" aria-hidden="true" />
            <h1>{{ template.title }}</h1>
            <small class="stage-dim">/ 参考图</small>
          </div>

          <div class="stage-controls" role="group" aria-label="画布缩放">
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
              <button
                v-if="stageImageSrc"
                type="button"
                class="zoom-cap-btn"
                aria-label="全图预览"
                @click="lightboxOpen = true"
              >
                <PhArrowsOutSimple :size="15" />
              </button>
            </div>
          </div>
        </div>

        <div class="stage-canvas-wrap">
          <div v-if="stageImageSrc" class="stage-picture">
            <img
              :src="stageImageSrc"
              :alt="activeStageStyle?.description || template.example.description"
              :style="{ transform: `scale(${zoom / 100})` }"
            />
            <span class="stage-badge">{{ stageCaption }}</span>
          </div>
          <div v-else class="stage-picture stage-empty">
            <span>{{ template.title }}</span>
          </div>
        </div>

        <!-- Selected Styles Strip (keeps figcaption test contract) & Filmstrip -->
        <div class="stage-bottom">
          <div v-if="!preview && selectedStyles.length" class="references" aria-label="风格参考对比">
            <figure v-for="s in selectedStyles" :key="s.key" class="selected-ref-chip" @click="previewStyleOnly(s.key)">
              <img :src="s.image" :alt="s.description" />
              <figcaption>{{ s.label }}</figcaption>
            </figure>
          </div>

          <div class="filmstrip" role="group" aria-label="点按胶片仅切换预览参考图，不计入报价">
            <button
              v-for="style in template.styles"
              :key="style.key"
              type="button"
              class="film-thumb"
              :aria-pressed="activeStageStyle?.key === style.key"
              :title="`仅预览 · ${style.label}`"
              :aria-label="`预览 ${style.label}`"
              @click="previewStyleOnly(style.key)"
            >
              <img v-if="style.image" :src="style.image" :alt="style.label" loading="lazy" />
              <span v-else class="film-text">{{ style.label }}</span>
              <span v-if="styles.includes(style.key)" class="film-checked-dot" aria-hidden="true" />
            </button>
          </div>
        </div>
      </section>

      <!-- Right: V2 Compact 720p-Ready Studio Inspector -->
      <aside class="studio-inspector">
        <div class="inspector-scroll">
          <nav class="mode-tabs" aria-label="创作方式">
            <RouterLink to="/create" class="mode-tab">单图</RouterLink>
            <strong class="mode-tab active">多风格</strong>
          </nav>

          <!-- Compact Single-Row Theme Dropdown (replaces tall 8-pill wall; avoids native <select> before #template-model) -->
          <div v-if="allTemplates.length > 1" ref="themeMenuRef" class="theme-row">
            <span class="theme-label">创作主题</span>
            <div class="theme-dropdown-wrap">
              <button
                type="button"
                class="theme-trigger"
                aria-haspopup="listbox"
                :aria-expanded="themeMenuOpen"
                @click="themeMenuOpen = !themeMenuOpen"
              >
                <span>{{ template.title }}</span>
                <PhCaretDown :size="13" aria-hidden="true" />
              </button>
              <div v-if="themeMenuOpen" class="theme-menu" role="listbox" aria-label="切换模板主题">
                <button
                  v-for="item in allTemplates"
                  :key="item.templateId"
                  type="button"
                  role="option"
                  class="theme-option"
                  :aria-selected="item.templateId === template.templateId"
                  @click="switchTemplate(item.templateId)"
                >
                  <span>{{ item.title }}</span>
                  <PhCheck v-if="item.templateId === template.templateId" :size="14" weight="bold" />
                </button>
              </div>
            </div>
          </div>

          <!-- Primary Prompt Field + Collapsed Optional Secondary Fields -->
          <section class="inspector-section settings" aria-label="模板参数">
            <div v-if="primaryField" class="field primary-prompt-field">
              <div class="field-top-bar">
                <label :for="`template-field-${primaryField.key}`">画面描述</label>
                <div class="field-right-tools">
                  <button class="text-link" type="button" @click="applyExample">填示例</button>
                  <button v-if="template.ideas?.length" class="text-link" type="button" @click="randomIdea">
                    <PhShuffle :size="13" />换灵感
                  </button>
                  <small
                    :id="`template-length-${primaryField.key}`"
                    class="tabular-nums"
                    :class="{ over: (fields[primaryField.key]?.length ?? 0) > primaryField.maxLength }"
                  >
                    {{ fields[primaryField.key]?.length ?? 0 }} / {{ primaryField.maxLength }}
                  </small>
                </div>
              </div>
              <textarea
                :id="`template-field-${primaryField.key}`"
                v-model="fields[primaryField.key]"
                rows="2"
                :placeholder="template.example?.fields[primaryField.key] || template.example?.description"
                :aria-describedby="`template-length-${primaryField.key}`"
                :aria-invalid="errorField === primaryField.key || (fields[primaryField.key]?.length ?? 0) > primaryField.maxLength"
                :required="primaryField.required"
              />
              <p
                v-if="(fields[primaryField.key]?.length ?? 0) > primaryField.maxLength"
                class="field-over-warn"
                role="alert"
              >
                超过 {{ primaryField.maxLength }} 字，原文已保留，请缩短后再预览报价。
              </p>
            </div>

            <!-- Collapsible Optional Secondary Fields (keeps 720p above-the-fold clean!) -->
            <details
              v-if="secondaryFields.length"
              class="extras-disclosure"
              :open="extrasOpen"
              @toggle="extrasOpen = ($event.target as HTMLDetailsElement).open"
            >
              <summary>{{ secondarySummaryLabel }}</summary>
              <div class="extras-list">
                <div v-for="field in secondaryFields" :key="field.key" class="extra-field">
                  <div class="extra-label-row">
                    <label :for="`template-field-${field.key}`">{{ field.label }}</label>
                    <small
                      :id="`template-length-${field.key}`"
                      class="tabular-nums"
                      :class="{ over: (fields[field.key]?.length ?? 0) > field.maxLength }"
                    >
                      {{ fields[field.key]?.length ?? 0 }} / {{ field.maxLength }}
                    </small>
                  </div>
                  <input
                    :id="`template-field-${field.key}`"
                    v-model="fields[field.key]"
                    type="text"
                    :placeholder="template.example?.fields[field.key] || (field.key === 'avoid' ? '如文字、水印、杂乱背景' : '选填')"
                    :aria-describedby="`template-length-${field.key}`"
                    :aria-invalid="errorField === field.key || (fields[field.key]?.length ?? 0) > field.maxLength"
                  />
                  <p
                    v-if="(fields[field.key]?.length ?? 0) > field.maxLength"
                    class="field-over-warn"
                    role="alert"
                  >
                    {{ field.label }}超过 {{ field.maxLength }} 字，原文已保留，请缩短。
                  </p>
                </div>
              </div>
            </details>

            <!-- Style Checkboxes (4×2 compact V2 grid) -->
            <fieldset class="styles">
              <div class="section-heading">
                <legend>
                  选择画风
                  <span class="selection-limit tabular-nums">{{ styles.length }} / {{ maxStyles }}</span>
                </legend>
                <div class="shortcuts">
                  <button v-if="styles.length" type="button" class="text-link muted" @click="styles = []">清空</button>
                  <button v-if="recommended.length" type="button" class="text-link" @click="styles = [...recommended]">
                    <PhSparkle :size="14" weight="fill" />推荐组合
                  </button>
                </div>
              </div>

              <div class="style-grid">
                <label
                  v-for="style in template.styles"
                  :key="style.key"
                  class="style-choice"
                  :title="style.description"
                >
                  <input
                    v-model="styles"
                    type="checkbox"
                    :value="style.key"
                    :disabled="!styles.includes(style.key) && styles.length >= maxStyles"
                  />
                  <img v-if="style.image" :src="style.image" alt="" loading="lazy" />
                  <strong>{{ style.label }}</strong>
                </label>
              </div>

              <StylePresets
                v-model="styles"
                v-model:fields="fields"
                :template="template"
                :limit="maxStyles"
                :owner="auth.session?.userId"
              />
              <p v-if="styles.length > maxStyles" class="selection-limit warn" role="alert">
                请减少风格数量后重新预览。
              </p>
            </fieldset>

            <!-- Model & Routing (kept as first <select> for batch.spec.ts contract) -->
            <div v-if="auth.isLoggedIn" class="field model-field">
              <label for="template-model">生成模型</label>
              <p v-if="modelsLoading" role="status" class="status-text">正在查询账号可用模型…</p>
              <div v-else-if="modelsError" class="notice-banner danger state" role="alert">
                <span>{{ modelsError }}</span>
                <button v-if="!templateChanged" class="btn btn-secondary btn-sm" type="button" @click="loadModels()">
                  重新查询
                </button>
              </div>
              <p v-else-if="!models.length" role="status" class="status-text">当前没有可用模型。</p>
              <select v-else id="template-model" v-model="modelId" required>
                <option value="" disabled>请选择生成模型</option>
                <option v-if="modelId && !selectedModel" :value="modelId" disabled>所选模型已失效</option>
                <option v-for="model in models" :key="model.modelId" :value="model.modelId">
                  {{ model.mode === 'DEMO' ? '本地演示' : '万相试用' }} · 最多 {{ model.maxBatchSize }} 张
                </option>
              </select>
            </div>

            <RoutingPolicyField
              v-if="currentRouting.routingPolicy && selectedModel?.strategies && selectedModel.strategies.length > 1"
              id="batch-routing-policy"
              v-model="chosenPolicy"
              :strategies="selectedModel.strategies"
              :disabled="!!pending || submitting"
            />

            <p class="dim-note">
              画布胶片仅预览，勾选画风才计入报价 · 768 × 768 PNG
            </p>
          </section>
        </div>

        <!-- Pinned Quote & Submission Bar -->
        <section class="inspector-section quote-panel" aria-label="预览报价">
          <div v-if="pending || submitError" class="notice-banner warning state" role="status">
            <div class="banner-stack">
              <p>{{ submitError || '正在核对提交结果…' }}</p>
              <p v-if="pending && !batchDraft.persisted">
                当前浏览器无法保存请求。请在关闭页面前核对，或记下请求号 {{ pending.requestId }}。
              </p>
              <div class="banner-actions">
                <button v-if="pending" type="button" class="btn btn-secondary btn-sm" :disabled="submitting" @click="checkPending">
                  核对提交
                </button>
                <button
                  v-if="pending && canResend"
                  type="button"
                  class="btn btn-secondary btn-sm"
                  :disabled="submitting"
                  @click="sendPending()"
                >
                  按原请求重发
                </button>
                <RouterLink
                  v-if="insufficientCredits"
                  class="btn btn-secondary btn-sm"
                  :to="{ name: 'credits', query: { templateId: props.templateId } }"
                >
                  前往算力中心
                </RouterLink>
              </div>
            </div>
          </div>

          <div v-if="templateChanged" class="notice-banner warning state" role="alert">
            <span>模板已更新。加载最新版本后，请检查保留下来的参数。</span>
            <button class="btn btn-secondary btn-sm" type="button" @click="loadTemplate(true)">加载最新模板</button>
          </div>
          <div v-else-if="previewError" class="notice-banner danger state" role="alert">
            {{ errorIndex === undefined ? '' : `第 ${errorIndex + 1} 张 · ` }}{{ previewError }}
          </div>

          <div v-if="preview" class="verified-quote" role="status">
            <div class="quote-total">
              <span>预计总价</span>
              <strong class="tabular-nums">{{ preview.totalCredits }} 点</strong>
            </div>
            <p class="quote-caption tabular-nums">
              {{ preview.items.length }} 张 · {{ preview.unitCredits }} 点/张 · {{ preview.width }} × {{ preview.height }}
            </p>
            <p v-if="previewInput?.routingPolicy" class="quote-caption">
              {{ routingLabels[previewInput.routingPolicy] }}
            </p>
            <ol class="preview-items">
              <li v-for="item in preview.items" :key="item.index">
                <strong>{{ styleLabel.get(item.style) ?? item.style }}</strong>
                <p>{{ item.prompt }}</p>
              </li>
            </ol>
          </div>

          <template v-else-if="!previewError && !templateChanged">
            <div v-if="styles.length && unit != null && styles.length <= maxStyles" class="quote-total estimate" role="status">
              <div class="estimate-meta">
                <span>{{ selectedModel ? '预计冻结' : '演示估算' }} · {{ styles.length }} 张 × {{ unit }} 点</span>
                <small v-if="postFreezeAvailable !== null" class="tabular-nums">
                  {{ postFreezeAvailable >= 0 ? `冻结后可用 ${postFreezeAvailable} 点` : `余额不足，差 ${Math.abs(postFreezeAvailable)} 点` }}
                </small>
              </div>
              <strong class="tabular-nums">{{ styles.length * unit }} 点</strong>
            </div>
          </template>

          <div class="quote-actions">
            <button
              v-if="!auth.isLoggedIn"
              type="button"
              class="btn btn-primary btn-lg btn-block"
              @click="ui.openLoginModal('登录后查看账号可用模型和报价。', undefined, { keepRoute: true })"
            >
              登录后预览
            </button>
            <template v-else>
              <button
                type="submit"
                class="btn btn-lg btn-block"
                :class="preview ? 'btn-secondary' : 'btn-primary'"
                :disabled="
                  previewLoading ||
                  modelsLoading ||
                  !selectedModel ||
                  !styles.length ||
                  styles.length > maxStyles ||
                  hasFieldLengthError ||
                  templateChanged ||
                  !!pending ||
                  submitting
                "
              >
                {{ previewLoading ? '正在计算报价…' : preview ? '重新获取报价' : '预览报价' }}
              </button>
              <button
                v-if="preview && !pending"
                type="button"
                class="btn btn-primary btn-lg btn-block batch-confirm"
                :disabled="submitting"
                @click="confirmOpen = true"
              >
                确认生成 {{ preview.items.length }} 张
              </button>
            </template>
          </div>
        </section>
      </aside>
    </form>

    <ConfirmModal
      :open="confirmOpen && !!preview"
      title="确认批量创作"
      :message="`${previewInput?.routingPolicy ? routingLabels[previewInput.routingPolicy] + '。' : ''}最多冻结 ${preview?.totalCredits ?? 0} 点，按成功张数结算。`"
      confirm-label="确认冻结并生成"
      @confirm="confirmBatch"
      @cancel="confirmOpen = false"
    />

    <!-- Fullscreen Reference Lightbox -->
    <Teleport to="body">
      <div
        v-if="lightboxOpen && stageImageSrc"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="全图参考预览"
        @click.self="lightboxOpen = false"
        @keydown.esc="lightboxOpen = false"
      >
        <div class="modal-card lightbox-card">
          <div class="lightbox-head">
            <h3>{{ template?.title }} · {{ activeStageStyle?.label || '参考图' }}</h3>
            <button type="button" class="stage-btn" aria-label="关闭全图预览" @click="lightboxOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="lightbox-body">
            <img :src="stageImageSrc" :alt="activeStageStyle?.description || template?.title" class="lightbox-img" />
            <p class="lightbox-note">内置风格参考图 · 尚未调用生成模型</p>
          </div>
        </div>
      </div>

      <!-- V2 TopBar "找灵感" In-Canvas Modal (browse without losing draft) -->
      <div
        v-if="ui.studioModal === 'ideas' && allTemplates.length"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="找灵感"
        @click.self="ui.closeStudioModal()"
        @keydown.esc="ui.closeStudioModal()"
      >
        <div class="modal-card idea-dialog">
          <div class="lightbox-head">
            <h3>找灵感</h3>
            <button type="button" class="stage-btn" aria-label="关闭" @click="ui.closeStudioModal()">
              <PhX :size="18" />
            </button>
          </div>
          <div class="idea-body">
            <p class="idea-hint">先看看，再决定是否带入画布。浏览不会改变当前草稿。</p>
            <div class="idea-grid">
              <button
                v-for="item in allTemplates"
                :key="item.templateId"
                type="button"
                class="idea-tile"
                :aria-pressed="ideasPreviewTemplate?.templateId === item.templateId"
                @click="ideasSelectedId = item.templateId"
              >
                <img :src="item.cover" :alt="item.title" loading="lazy" />
                <span>{{ item.title }}</span>
              </button>
            </div>
            <div v-if="ideasPreviewTemplate" class="idea-sample">
              <img :src="ideasPreviewTemplate.cover" :alt="ideasPreviewTemplate.title" />
              <div class="idea-sample-copy">
                <strong>{{ ideasPreviewTemplate.title }}</strong>
                <p>{{ ideasPreviewTemplate.example.description }}</p>
                <small>{{ ideasPreviewTemplate.styles.slice(0, 4).map((s) => s.label).join(' · ') }}</small>
              </div>
            </div>
            <div class="idea-actions">
              <button type="button" class="btn btn-primary" @click="applyIdeaFromModal(true)">
                用我的描述
              </button>
              <button type="button" class="btn btn-secondary" @click="applyIdeaFromModal(false)">
                用示例开始
              </button>
            </div>
            <small class="idea-foot-note">切换后原草稿会保留，可随时在「最近创作」中找回。</small>
          </div>
        </div>
      </div>

      <!-- V2 TopBar "最近创作" Slide-Over Drawer -->
      <div
        v-if="ui.studioModal === 'recent'"
        class="modal-backdrop drawer-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="最近创作"
        @click.self="ui.closeStudioModal()"
        @keydown.esc="ui.closeStudioModal()"
      >
        <div class="drawer-sheet">
          <div class="lightbox-head">
            <h3>最近创作</h3>
            <button type="button" class="stage-btn" aria-label="关闭" @click="ui.closeStudioModal()">
              <PhX :size="18" />
            </button>
          </div>
          <div class="drawer-body">
            <div class="drawer-tabs" role="tablist">
              <button
                type="button"
                role="tab"
                :aria-selected="recentTab === 'drafts'"
                @click="recentTab = 'drafts'"
              >
                草稿
              </button>
              <button
                type="button"
                role="tab"
                :aria-selected="recentTab === 'submitted'"
                @click="recentTab = 'submitted'"
              >
                已提交
              </button>
            </div>

            <div v-if="recentTab === 'drafts'" class="recent-list">
              <button v-if="template" type="button" class="recent-one" @click="ui.closeStudioModal()">
                <img :src="stageImageSrc || template.cover" :alt="template.title" />
                <span class="recent-copy">
                  <strong>{{ template.title }} · 当前画布</strong>
                  <small>{{ (primaryField && fields[primaryField.key]) || '空白画布' }}</small>
                </span>
                <PhPaintBrushBroad :size="16" />
              </button>

              <button
                v-for="item in otherSavedDrafts"
                :key="item.templateId"
                type="button"
                class="recent-one"
                @click="ui.closeStudioModal(); switchTemplate(item.templateId)"
              >
                <img v-if="item.cover" :src="item.cover" :alt="item.templateTitle" />
                <span class="recent-copy">
                  <strong>{{ item.templateTitle }} · 上次草稿</strong>
                  <small>{{ Object.values(item.fields).find((v) => v.trim()) || `已选 ${item.styles.length} 种画风` }}</small>
                </span>
                <PhArrowRight :size="15" />
              </button>

              <p class="drawer-note">保留本次会话中各主题最近一份草稿，切换账号或退出时自动清空。</p>
            </div>

            <div v-else class="recent-list">
              <p v-if="!auth.isLoggedIn" class="drawer-note">登录后可查看最近提交的批次记录。</p>
              <p v-else-if="recentBatchesLoading" class="drawer-note">正在读取最近提交…</p>
              <p v-else-if="!recentBatches.length" class="drawer-note">还没有已提交的批次创作。</p>
              <RouterLink
                v-for="b in recentBatches"
                :key="b.batchId"
                :to="{ name: 'batch-detail', params: { batchId: b.batchId } }"
                class="recent-one"
                @click="ui.closeStudioModal()"
              >
                <span class="recent-copy">
                  <strong>{{ formatBatchDisplayTitle(b) }}</strong>
                  <small>{{ b.succeeded }} / {{ b.total }} 张已交付 · {{ b.templateTitle || '多风格批次' }}</small>
                </span>
                <PhArrowRight :size="15" />
              </RouterLink>
            </div>

            <button
              type="button"
              class="btn btn-secondary btn-block drawer-new-btn"
              @click="ui.openStudioModal('new-creation')"
            >
              <PhPlus :size="15" />
              <span>新建创作</span>
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </main>
</template>

<style scoped>
.studio-workbench {
  min-width: 0;
  overflow-x: clip;
}

.state {
  padding: 16px;
}

.studio-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(352px, 30vw, 430px);
  height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
  min-height: 580px;
  align-items: stretch;
  overflow: hidden;
}

/* Left V2 Micro-Dot Canvas Stage */
.studio-stage {
  display: grid;
  grid-template-rows: auto minmax(0, 1fr) auto;
  height: 100%;
  min-width: 0;
  overflow: hidden;
  background-color: #f4f5f5;
  background-image: radial-gradient(rgba(34, 37, 52, 0.09) 0.9px, transparent 0.95px);
  background-size: 18px 18px;
}

.stage-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 24px 8px;
}

.stage-title-group {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.stage-icon {
  color: var(--text-secondary);
  flex-shrink: 0;
}

.stage-title-group h1 {
  margin: 0;
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.015em;
  color: var(--text-primary);
  white-space: nowrap;
}

.stage-dim {
  font-size: 12.5px;
  color: var(--text-muted);
  white-space: nowrap;
}

.stage-controls {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.zoom-capsule {
  display: inline-flex;
  align-items: center;
  padding: 3px;
  background: var(--bg-surface);
  border-radius: 12px;
  box-shadow: 0 2px 8px rgba(24, 33, 24, 0.06);
}

.zoom-cap-btn,
.zoom-cap-scale {
  min-height: 31px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color var(--transition-fast);
}

.zoom-cap-btn {
  width: 32px;
}

.zoom-cap-scale {
  padding: 0 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.zoom-cap-btn:hover:not(:disabled),
.zoom-cap-scale:hover {
  background: #eeefef;
}

.zoom-cap-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.stage-btn {
  width: 34px;
  min-height: 34px;
  border-radius: 10px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.stage-btn:hover {
  background: var(--bg-subtle);
}

.stage-canvas-wrap {
  display: grid;
  place-items: center;
  padding: 10px 24px;
  min-height: 0;
  overflow: hidden;
}

.stage-picture {
  position: relative;
  width: min(76%, 470px, calc(100dvh - 300px));
  max-height: 100%;
  aspect-ratio: 1;
  border-radius: 14px;
  overflow: hidden;
  background: var(--bg-surface);
  box-shadow: 0 18px 40px rgba(33, 40, 43, 0.14);
}

.stage-picture img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform 200ms var(--ease-out);
}

.stage-empty {
  display: grid;
  place-items: center;
  color: var(--text-muted);
}

/* V2 Bottom-Center Frosted Stage Pill */
.stage-badge {
  position: absolute;
  left: 50%;
  bottom: 14px;
  transform: translateX(-50%);
  padding: 6px 13px;
  border-radius: 30px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(12px);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
  box-shadow: 0 2px 10px rgba(24, 24, 27, 0.1);
}

/* Bottom Filmstrip */
.stage-bottom {
  padding: 8px 20px 14px;
  display: grid;
  gap: 8px;
  justify-items: center;
}

.references {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex-wrap: wrap;
}

.selected-ref-chip {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px 2px 3px;
  border-radius: var(--radius-pill);
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid var(--border-default);
  cursor: pointer;
}

.selected-ref-chip img {
  width: 20px;
  height: 20px;
  border-radius: 50%;
  object-fit: cover;
}

.selected-ref-chip figcaption {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.filmstrip {
  display: flex;
  justify-content: center;
  align-items: center;
  gap: 9px;
  flex-wrap: wrap;
}

.film-thumb {
  position: relative;
  width: 58px;
  height: 58px;
  padding: 3px;
  border-radius: 10px;
  border: 0;
  background: transparent;
  opacity: 0.88;
  transition: opacity var(--transition-fast), outline-color var(--transition-fast);
}

.film-thumb:hover {
  opacity: 1;
}

.film-thumb[aria-pressed='true'] {
  opacity: 1;
  outline: 2px solid var(--brand-primary);
}

.film-thumb img {
  width: 100%;
  height: 100%;
  border-radius: 7px;
  object-fit: cover;
}

.film-text {
  font-size: 11px;
  color: var(--text-secondary);
}

.film-checked-dot {
  position: absolute;
  top: 5px;
  right: 5px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--brand-primary);
  box-shadow: 0 0 0 2px #ffffff;
}

/* Right V2 Compact Studio Inspector */
.studio-inspector {
  background: var(--bg-surface);
  border-left: 1px solid var(--border-default);
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
  min-width: 0;
}

.inspector-scroll {
  padding: 16px 20px 14px;
  display: flex;
  flex-direction: column;
  gap: 13px;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  scrollbar-width: thin;
}

.mode-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 3px;
  padding: 4px;
  border-radius: 12px;
  background: #f2f2f2;
}

.mode-tab {
  min-height: 32px;
  border-radius: 9px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 550;
  color: #60626a;
  transition: color var(--transition-fast), background-color var(--transition-fast);
}

.mode-tab:hover {
  color: var(--text-primary);
}

.mode-tab.active {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 4px rgba(24, 24, 27, 0.1);
}

/* Compact Single-Row Theme Selector */
.theme-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.theme-label {
  font-size: 13.5px;
  font-weight: 650;
  color: var(--text-primary);
}

.theme-dropdown-wrap {
  position: relative;
}

.theme-trigger {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 34px;
  padding: 0 12px;
  border-radius: 10px;
  border: 1px solid #dedede;
  background: #ffffff;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 550;
}

.theme-trigger:hover {
  border-color: var(--border-strong);
  background: #fafafa;
}

.theme-menu {
  position: absolute;
  top: calc(100% + 6px);
  right: 0;
  width: 176px;
  padding: 5px;
  border-radius: 12px;
  background: #ffffff;
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
  z-index: 25;
  display: grid;
  gap: 2px;
}

.theme-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  text-align: left;
}

.theme-option:hover {
  background: var(--bg-subtle);
  color: var(--text-primary);
}

.theme-option[aria-selected='true'] {
  background: #f2f2f1;
  color: var(--text-primary);
  font-weight: 650;
}

.inspector-section {
  display: grid;
  gap: 12px;
}

.field {
  display: grid;
  gap: 6px;
  font-size: 13px;
}

.field-top-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.field label {
  font-weight: 650;
  color: var(--text-primary);
}

.field-right-tools {
  display: inline-flex;
  align-items: center;
  gap: 9px;
}

.field small {
  color: var(--text-muted);
  font-size: 12px;
}

.field small.over {
  color: var(--tone-warn);
  font-weight: 700;
}

.field textarea,
.field select {
  width: 100%;
  min-width: 0;
  border: 1px solid #dedede;
  border-radius: 11px;
  padding: 9px 11px;
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 13.5px;
  line-height: 1.5;
  resize: vertical;
}

.field textarea:focus,
.field select:focus,
.extra-field input:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.field textarea[aria-invalid='true'],
.extra-field input[aria-invalid='true'] {
  border-color: var(--tone-warn);
}

.field-over-warn {
  margin: 0;
  font-size: 12px;
  color: var(--tone-warn);
  font-weight: 550;
}

/* Collapsible Optional Fields */
.extras-disclosure {
  font-size: 13px;
}

.extras-disclosure summary {
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 550;
  cursor: pointer;
  user-select: none;
}

.extras-disclosure summary:hover {
  color: var(--text-primary);
}

.extras-list {
  display: grid;
  gap: 8px;
  margin-top: 8px;
}

.extra-field {
  display: grid;
  gap: 4px;
}

.extra-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--text-secondary);
}

.extra-field input {
  width: 100%;
  border: 1px solid #dedede;
  border-radius: 9px;
  padding: 7px 10px;
  font-size: 13px;
  background: #ffffff;
}

.section-heading,
.shortcuts {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.text-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  background: transparent;
  padding: 2px 3px;
  color: #565961;
  font-size: 12.5px;
  font-weight: 550;
}

.text-link.muted {
  color: var(--text-muted);
}

.text-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
  text-underline-offset: 3px;
}

.styles {
  border: 0;
  padding: 0;
  margin: 2px 0 0;
  min-width: 0;
  display: grid;
  gap: 9px;
}

.styles legend {
  font-weight: 650;
  font-size: 13.5px;
  padding: 0;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--text-primary);
}

.selection-limit {
  margin: 0;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--text-muted);
}

.selection-limit.warn {
  color: var(--tone-warn);
}

/* V2 4×2 Style Grid */
.style-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.style-choice {
  display: grid;
  position: relative;
  overflow: hidden;
  border: 1px solid #ececec;
  border-radius: 9px;
  background: var(--bg-surface);
  cursor: pointer;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.style-choice:hover {
  border-color: var(--border-strong);
}

.style-choice:has(:checked) {
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 1px var(--brand-primary);
}

.style-choice:has(:disabled) {
  opacity: 0.45;
  cursor: not-allowed;
}

.style-choice img {
  width: 100%;
  aspect-ratio: 1.2;
  object-fit: cover;
}

.style-choice strong {
  font-size: 11.5px;
  font-weight: 550;
  text-align: center;
  padding: 4px 3px;
  color: #46484a;
  background: var(--bg-surface);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.style-choice:has(:checked) strong {
  color: var(--text-primary);
  font-weight: 650;
}

.style-choice input {
  position: absolute;
  top: 4px;
  right: 4px;
  margin: 0;
  width: 16px;
  height: 16px;
  accent-color: var(--brand-primary);
  cursor: pointer;
}

.dim-note {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.5;
}

.status-text {
  margin: 0;
  color: var(--text-muted);
  font-size: 13px;
}

/* Pinned Bottom Quote Bar */
.quote-panel {
  flex-shrink: 0;
  padding: 13px 20px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  box-shadow: 0 -8px 24px rgba(25, 25, 57, 0.025);
  gap: 8px;
}

.banner-stack {
  display: grid;
  gap: 8px;
  width: 100%;
}

.banner-stack p {
  margin: 0;
}

.banner-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.quote-total {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.quote-total strong {
  font-size: 20px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.estimate-meta {
  display: grid;
  gap: 1px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}

.estimate-meta small {
  font-size: 12px;
  font-weight: 450;
  color: var(--text-muted);
}

.quote-caption {
  margin: 3px 0 0;
  font-size: 12px;
  color: var(--text-muted);
}

.preview-items {
  margin: 8px 0 0;
  padding-inline-start: 18px;
  max-height: 140px;
  overflow-y: auto;
  display: grid;
  gap: 6px;
}

.preview-items li {
  font-size: 12px;
  border-top: 1px solid var(--border-subtle);
  padding-top: 6px;
}

.preview-items p {
  margin: 2px 0 0;
  color: var(--text-secondary);
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.quote-actions {
  display: grid;
  gap: 7px;
}

/* Lightbox & Studio Modals */
.lightbox-card {
  max-width: min(820px, 92vw);
}

.idea-dialog {
  max-width: min(600px, 94vw);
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
  display: grid;
  gap: 10px;
}

.lightbox-img {
  width: 100%;
  max-height: 70dvh;
  object-fit: contain;
  border-radius: 10px;
  background: var(--bg-subtle);
}

.lightbox-note {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.idea-body {
  padding: 18px 20px 20px;
  display: grid;
  gap: 14px;
}

.idea-hint,
.idea-foot-note {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.idea-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 9px;
}

.idea-tile {
  border: 1px solid #ededed;
  border-radius: 11px;
  overflow: hidden;
  background: #ffffff;
  padding: 0;
  text-align: center;
  font-size: 12.5px;
  line-height: 2.2;
  color: var(--text-primary);
}

.idea-tile[aria-pressed='true'] {
  outline: 2px solid var(--brand-primary);
  font-weight: 650;
}

.idea-tile img {
  width: 100%;
  aspect-ratio: 1.55;
  object-fit: cover;
}

.idea-sample {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 12px;
  border-radius: 13px;
  background: #f6f6f3;
}

.idea-sample img {
  width: 78px;
  height: 78px;
  border-radius: 10px;
  object-fit: cover;
  flex-shrink: 0;
}

.idea-sample-copy {
  min-width: 0;
}

.idea-sample-copy p {
  margin: 4px 0;
  font-size: 13.5px;
  color: var(--text-primary);
}

.idea-sample-copy small {
  font-size: 12px;
  color: var(--text-muted);
}

.idea-actions {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

/* Recent Drawer */
.drawer-backdrop {
  justify-content: flex-end;
  padding: 0;
}

.drawer-sheet {
  width: min(400px, 96vw);
  height: 100%;
  background: var(--bg-surface);
  border-left: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
  display: flex;
  flex-direction: column;
}

.drawer-body {
  padding: 16px 20px 20px;
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.drawer-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 3px;
  padding: 4px;
  border-radius: 11px;
  background: #f2f2f2;
}

.drawer-tabs button {
  padding: 7px 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #60626a;
  font-size: 13px;
  font-weight: 550;
}

.drawer-tabs button[aria-selected='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 4px rgba(24, 24, 27, 0.1);
}

.recent-list {
  display: grid;
  gap: 6px;
}

.recent-one {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 9px 10px;
  border: 0;
  border-radius: 12px;
  background: transparent;
  text-align: left;
  color: var(--text-primary);
}

.recent-one:hover {
  background: #f6f7f8;
}

.recent-one img {
  width: 48px;
  height: 48px;
  border-radius: 9px;
  object-fit: cover;
  flex-shrink: 0;
}

.recent-copy {
  flex: 1;
  min-width: 0;
}

.recent-copy strong {
  display: block;
  font-size: 13.5px;
}

.recent-copy small {
  display: block;
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.drawer-note {
  margin: 6px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.drawer-new-btn {
  margin-top: auto;
}

@media (max-width: 1040px) {
  .studio-split {
    grid-template-columns: minmax(0, 1fr) 338px;
  }
}

@media (max-width: 820px) {
  .studio-split {
    grid-template-columns: 1fr;
    height: auto;
    min-height: auto;
    overflow: visible;
  }

  .studio-stage {
    height: auto;
    overflow: visible;
    grid-template-rows: auto auto auto;
  }

  .studio-inspector {
    height: auto;
    overflow: visible;
    border-left: 0;
    border-top: 1px solid var(--border-default);
  }

  .inspector-scroll {
    overflow: visible;
  }

  .idea-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
