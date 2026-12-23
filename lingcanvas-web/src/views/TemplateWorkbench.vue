<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowsOutSimple,
  PhImageSquare,
  PhMinus,
  PhPlus,
  PhShuffle,
  PhSparkle,
  PhX
} from '@phosphor-icons/vue'
import StylePresets from '@/components/StylePresets.vue'
import { findBatchByRequest, listTemplates, listTemplateModels, previewBatch, submitBatch } from '@/api/templates'
import { ApiError, retryDeadline } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCreditsStore } from '@/stores/credits'
import type { BatchAccepted, BatchPreview, BatchPreviewInput, CreationTemplate, TemplateModel } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { createIdempotencyKey } from '@/utils/format'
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

// V2 Canvas stage preview state (independent from checked styles so filmstrip clicks never change pricing)
const previewStyleKey = ref<string>('')
const zoom = ref(100)
const lightboxOpen = ref(false)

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

const quickTemplates = computed(() => {
  const list = allTemplates.value
  if (list.length <= 7) return list
  const top = list.slice(0, 7)
  const current = template.value
  if (current && !top.some((item) => item.templateId === current.templateId)) {
    return [...top.slice(0, 6), current]
  }
  return top
})

const activeStageStyle = computed(() => {
  const list = template.value?.styles ?? []
  if (!list.length) return null
  return list.find((s) => s.key === previewStyleKey.value) ?? list[0]
})

const stageImageSrc = computed(() => activeStageStyle.value?.image || template.value?.cover || '')
const stageCaption = computed(() =>
  activeStageStyle.value ? activeStageStyle.value.label : template.value?.example?.description || '构图参考'
)

const estimatedCost = computed(() => (unit.value != null ? styles.value.length * unit.value : null))
const postFreezeAvailable = computed(() => {
  if (!auth.isLoggedIn || credits.balance == null || estimatedCost.value == null) return null
  return credits.balance.available - estimatedCost.value
})

let templateRequest: AbortController | undefined
let modelsRequest: AbortController | undefined
let previewRequest: AbortController | undefined
let submissionRequest: AbortController | undefined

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
  fields.value = {}
  styles.value = []
  modelId.value = ''
  chosenPolicy.value = 'FIXED'
  clearPreview()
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
    }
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
      const qDraft = typeof route.query.draft === 'string' ? route.query.draft.trim() : ''
      const qStyle = typeof route.query.style === 'string' ? route.query.style.trim() : ''
      if (qDraft) {
        const primaryField = next.fields.find((f) => f.key === 'subject') ?? next.fields[0]
        if (primaryField && !fields.value[primaryField.key]) {
          fields.value = { ...fields.value, [primaryField.key]: qDraft.slice(0, primaryField.maxLength) }
        }
      }
      if (qStyle && next.styles.some((s) => s.key === qStyle) && !styles.value.includes(qStyle)) {
        styles.value = [qStyle]
        previewStyleKey.value = qStyle
      }
    }
    if (next && auth.isLoggedIn) void loadModels(!preserveDraft)
  } catch (err) {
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
      if (typeof detail?.field === 'string') errorField.value = detail.field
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

watch(styles, (next, prev) => {
  const added = next.find((key) => !prev?.includes(key))
  if (added) previewStyleKey.value = added
})

watch(() => props.templateId, () => void loadTemplate(), { immediate: true })
watch(
  () => auth.session,
  (session, previous) => {
    modelsRequest?.abort()
    submissionRequest?.abort()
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
watch([fields, styles, modelId, chosenPolicy], clearPreview, { deep: true, flush: 'sync' })
onMounted(() => {
  auth.init()
  void checkPending()
})
onScopeDispose(() => {
  templateRequest?.abort()
  modelsRequest?.abort()
  previewRequest?.abort()
  submissionRequest?.abort()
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
      <!-- Left: Recraft Light Micro-Dot Canvas Stage -->
      <section class="studio-stage studio-dot-canvas" aria-label="画风参考预览画布">
        <div class="stage-bar">
          <div class="stage-title-group">
            <PhImageSquare :size="17" class="stage-icon" aria-hidden="true" />
            <h1>{{ template.title }}</h1>
            <small class="mono tabular-nums stage-dim">768 × 768</small>
            <span class="stage-ref-tag">参考图预览</span>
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
            </div>
            <button
              v-if="stageImageSrc"
              type="button"
              class="stage-expand-btn"
              aria-label="全图预览"
              @click="lightboxOpen = true"
            >
              <PhArrowsOutSimple :size="15" />
            </button>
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

        <!-- Selected Styles Strip & Filmstrip (clicking filmstrip only previews without altering quote) -->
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
              :title="`预览 ${style.label}（不改变报价）`"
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

      <!-- Right: Studio Inspector Panel -->
      <aside class="studio-inspector">
        <div class="inspector-scroll">
          <div class="inspector-top">
            <nav class="mode-tabs" aria-label="创作方式">
              <RouterLink to="/create" class="mode-tab">单图</RouterLink>
              <strong class="mode-tab active">多风格</strong>
            </nav>

            <div v-if="allTemplates.length > 1" class="template-pills" role="navigation" aria-label="切换模板主题">
              <RouterLink
                v-for="item in quickTemplates"
                :key="item.templateId"
                :to="{ path: '/create', query: { templateId: item.templateId } }"
                class="tpl-pill"
                :class="{ active: item.templateId === template.templateId }"
              >
                {{ item.title }}
              </RouterLink>
              <RouterLink v-if="allTemplates.length > 7" to="/templates" class="tpl-pill more">
                全部模板
              </RouterLink>
            </div>
          </div>

          <!-- Prompt Fields -->
          <section class="inspector-section settings" aria-label="模板参数">
            <div class="section-heading">
              <h2>画面描述</h2>
              <div class="shortcuts">
                <button class="text-link" type="button" @click="applyExample">填入示例</button>
                <button v-if="template.ideas?.length" class="text-link" type="button" @click="randomIdea">
                  <PhShuffle :size="14" />随机灵感
                </button>
              </div>
            </div>

            <div class="prompt-fields">
              <div v-for="field in template.fields" :key="field.key" class="field">
                <label :for="`template-field-${field.key}`">
                  {{ field.label }}{{ field.required ? '（必填）' : '' }}
                </label>
                <small :id="`template-length-${field.key}`" class="tabular-nums">
                  {{ fields[field.key]?.length ?? 0 }} / {{ field.maxLength }}
                </small>
                <textarea
                  :id="`template-field-${field.key}`"
                  v-model="fields[field.key]"
                  :rows="field.required ? 2 : 1"
                  :placeholder="template.example?.fields[field.key] || (field.key === 'avoid' ? '如文字、水印、杂乱背景' : '')"
                  :maxlength="field.maxLength"
                  :aria-describedby="`template-length-${field.key}`"
                  :aria-invalid="errorField === field.key || (fields[field.key]?.length ?? 0) > field.maxLength"
                  :required="field.required"
                />
              </div>
            </div>

            <!-- Style Checkboxes -->
            <fieldset class="styles">
              <div class="section-heading">
                <legend>
                  画风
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

            <!-- Model & Routing -->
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
          </section>
        </div>

        <!-- Pinned Quote & Submission Panel -->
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
                  <span>{{ selectedModel ? '预计' : '演示估算' }} · {{ styles.length }} 张 × {{ unit }} 点</span>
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
    </Teleport>
  </main>
</template>

<style scoped>
.studio-workbench {
  min-width: 0;
  overflow-x: clip;
}

.state {
  padding: 20px;
}

.studio-split {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 376px;
  height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
  min-height: 600px;
  align-items: stretch;
  overflow: hidden;
}

/* Left Recraft Light Micro-Dot Canvas Stage */
.studio-stage {
  display: grid;
  grid-template-rows: auto minmax(0, 1fr) auto;
  height: 100%;
  min-width: 0;
  overflow: hidden;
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
  gap: 8px;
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
  overflow: hidden;
  text-overflow: ellipsis;
}

.stage-dim {
  font-size: 12.5px;
  color: var(--text-muted);
  white-space: nowrap;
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
}

/* Floating White Capsule Zoom Bar */
.stage-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.zoom-capsule {
  display: inline-flex;
  align-items: center;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: 10px;
  box-shadow: 0 2px 6px rgba(24, 24, 27, 0.04);
  overflow: hidden;
}

.zoom-cap-btn,
.zoom-cap-scale {
  min-height: 34px;
  border: 0;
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
  font-size: 12.5px;
  font-weight: 600;
}

.zoom-cap-btn:hover:not(:disabled),
.zoom-cap-scale:hover {
  background: var(--bg-subtle);
}

.zoom-cap-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.stage-expand-btn,
.stage-btn {
  width: 34px;
  min-height: 34px;
  border-radius: 10px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  box-shadow: 0 2px 6px rgba(24, 24, 27, 0.04);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color var(--transition-fast), border-color var(--transition-fast);
}

.stage-expand-btn:hover,
.stage-btn:hover {
  background: var(--bg-subtle);
  border-color: var(--border-strong);
}

.stage-canvas-wrap {
  display: grid;
  place-items: center;
  padding: 12px 24px;
  min-height: 0;
  overflow: hidden;
}

.stage-picture {
  position: relative;
  width: min(78%, 480px, calc(100dvh - 320px));
  max-height: 100%;
  aspect-ratio: 1;
  border-radius: 16px;
  overflow: hidden;
  background: var(--bg-surface);
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 22px 48px rgba(24, 24, 27, 0.14), 0 2px 6px rgba(24, 24, 27, 0.05);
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

.stage-badge {
  position: absolute;
  left: 14px;
  bottom: 14px;
  padding: 5px 11px;
  border-radius: 8px;
  background: rgba(24, 24, 27, 0.72);
  backdrop-filter: blur(8px);
  color: #ffffff;
  font-size: 12px;
  font-weight: 550;
}

/* Clean Light Filmstrip Bottom */
.stage-bottom {
  padding: 10px 24px 14px;
  display: grid;
  gap: 8px;
  justify-items: center;
}

.references {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  flex-wrap: wrap;
}

.selected-ref-chip {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 10px 3px 4px;
  border-radius: var(--radius-pill);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: 0 1px 2px rgba(24, 24, 27, 0.04);
  cursor: pointer;
  transition: border-color var(--transition-fast);
}

.selected-ref-chip:hover {
  border-color: var(--brand-primary);
}

.selected-ref-chip img {
  width: 22px;
  height: 22px;
  border-radius: 50%;
  object-fit: cover;
}

.selected-ref-chip figcaption {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}

.filmstrip {
  display: flex;
  justify-content: center;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.film-thumb {
  position: relative;
  width: 56px;
  height: 56px;
  padding: 3px;
  border-radius: 11px;
  border: 1.5px solid var(--border-default);
  background: var(--bg-surface);
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.05);
  opacity: 0.85;
  transition: opacity var(--transition-fast), border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.film-thumb:hover {
  opacity: 1;
  border-color: var(--border-strong);
}

.film-thumb[aria-pressed='true'] {
  opacity: 1;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 1px var(--brand-primary);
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
  box-shadow: 0 0 0 2px var(--bg-surface);
}

.film-hint {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
}

/* Right White Studio Inspector */
.studio-inspector {
  background: var(--bg-surface);
  box-shadow: inset 1px 0 0 var(--border-default);
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
  min-width: 0;
}

.inspector-scroll {
  padding: 14px 18px 14px;
  display: flex;
  flex-direction: column;
  gap: 11px;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

.inspector-top {
  display: grid;
  gap: 12px;
}

.mode-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 4px;
  border-radius: 11px;
  background: var(--bg-subtle);
}

.mode-tab {
  min-height: 34px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13.5px;
  font-weight: 550;
  color: var(--text-muted);
  transition: color var(--transition-fast), background-color var(--transition-fast);
}

.mode-tab:hover {
  color: var(--text-primary);
}

.mode-tab.active {
  background: var(--bg-surface);
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.07);
}

.template-pills {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 6px;
}

.tpl-pill {
  padding: 5px 6px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 550;
  text-align: center;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  transition: background-color var(--transition-fast), color var(--transition-fast), border-color var(--transition-fast);
}

.tpl-pill:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}

.tpl-pill.active {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: var(--brand-on-primary);
  font-weight: 600;
}

.inspector-section {
  display: grid;
  gap: 12px;
}

.section-heading,
.shortcuts {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.section-heading h2 {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
  color: var(--text-primary);
}

.text-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  background: transparent;
  padding: 2px 4px;
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 600;
}

.text-link.muted {
  color: var(--text-muted);
}

.text-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

.prompt-fields {
  display: grid;
  gap: 10px;
}

.field {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 5px;
  font-size: 13px;
}

.field label {
  font-weight: 600;
  color: var(--text-primary);
}

.field small {
  color: var(--text-muted);
  font-size: 11.5px;
}

.field textarea,
.field select,
.field > p,
.field > div {
  grid-column: 1 / -1;
}

.field textarea,
.field select {
  width: 100%;
  min-width: 0;
  border: 1px solid var(--border-default);
  border-radius: 9px;
  padding: 6px 10px;
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 13px;
  line-height: 1.45;
  resize: none;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.field textarea:focus,
.field select:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.field textarea[aria-invalid='true'] {
  border-color: var(--tone-danger-text);
}

.field select option {
  background: var(--bg-surface);
  color: var(--text-primary);
}

.styles {
  border: 0;
  padding: 0;
  margin: 4px 0 0;
  min-width: 0;
  display: grid;
  gap: 8px;
}

.styles legend {
  font-weight: 650;
  font-size: 14px;
  padding: 0;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--text-primary);
}

.selection-limit {
  margin: 0;
  font-size: 12.5px;
  font-weight: 550;
  color: var(--text-muted);
}

.selection-limit.warn {
  color: var(--tone-danger-text);
}

/* 4-Column Square Style Cards matching Proposal 1 Screen 04 */
.style-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.style-choice {
  display: grid;
  position: relative;
  overflow: hidden;
  border: 1.5px solid var(--border-subtle);
  border-radius: 10px;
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

.style-choice:focus-within {
  outline: 2px solid var(--brand-primary);
  outline-offset: 2px;
}

.style-choice img {
  width: 100%;
  aspect-ratio: 1 / 1;
  object-fit: cover;
}

.style-choice strong {
  font-size: 11px;
  font-weight: 600;
  text-align: center;
  padding: 5px 3px;
  color: var(--text-primary);
  background: var(--bg-surface);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.style-choice input {
  position: absolute;
  top: 5px;
  right: 5px;
  margin: 0;
  width: 16px;
  height: 16px;
  accent-color: var(--brand-primary);
  cursor: pointer;
}

.style-note {
  font-size: 12px;
  color: var(--text-muted);
  margin: 0;
  line-height: 1.5;
}

.model-field {
  margin-top: 2px;
}

.status-text {
  margin: 0;
  color: var(--text-muted);
  font-size: 13px;
}

/* Pinned White Quote & Charcoal CTA Footer */
.quote-panel {
  flex-shrink: 0;
  padding: 14px 20px 18px;
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  gap: 9px;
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
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.estimate-meta {
  display: grid;
  gap: 2px;
  font-size: 13px;
  font-weight: 550;
  color: var(--text-primary);
}

.estimate-meta small {
  font-size: 12px;
  font-weight: 450;
  color: var(--text-muted);
}

.quote-caption {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.preview-items {
  margin: 10px 0 0;
  padding-inline-start: 18px;
  max-height: 168px;
  overflow-y: auto;
  display: grid;
  gap: 8px;
}

.preview-items li {
  font-size: 12.5px;
  border-top: 1px solid var(--border-subtle);
  padding-top: 8px;
}

.preview-items p {
  margin: 3px 0 0;
  color: var(--text-secondary);
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.quote-actions {
  display: grid;
  gap: 8px;
}

/* Fullscreen Lightbox */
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

@media (max-width: 1040px) {
  .studio-split {
    grid-template-columns: minmax(0, 1fr) 334px;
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

  .stage-bar {
    padding: 12px 14px 6px;
    flex-wrap: nowrap;
  }

  .stage-ref-tag {
    display: none;
  }

  .stage-canvas-wrap {
    padding: 10px 14px;
  }

  .stage-picture {
    width: min(90%, 320px);
  }

  .stage-bottom {
    padding: 8px 14px 12px;
  }

  .studio-inspector {
    height: auto;
    overflow: visible;
    box-shadow: none;
    border-top: 1px solid var(--border-default);
    padding-bottom: calc(var(--mobile-tab-height) + 12px);
  }

  .inspector-scroll {
    overflow: visible;
    padding: 16px 14px 12px;
  }

  .quote-panel {
    padding: 12px 14px 18px;
  }

  .film-thumb {
    width: 48px;
    height: 48px;
  }
}

@media (max-width: 520px) {
  .stage-dim {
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
}
</style>
