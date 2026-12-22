<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowLeft, PhArrowRight, PhShuffle, PhSparkle } from '@phosphor-icons/vue'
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
const router = useRouter()
const batchDraft = useBatchDraftStore()
const credits = useCreditsStore()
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
const pending = computed(() => batchDraft.pending?.userId === auth.session?.userId ? batchDraft.pending : null)
const selectedModel = computed(() => models.value.find(model => model.modelId === modelId.value))
const currentRouting = computed(() => routingSelection(selectedModel.value, chosenPolicy.value))
const demoUnit = ref<number | null>()
const demoLimit = ref<number>()
const unit = computed(() => selectedModel.value ? selectedModel.value.unitCredits : demoUnit.value)
const maxStyles = computed(() => Math.min(selectedModel.value?.maxBatchSize ?? demoLimit.value ?? Infinity, template.value?.styles.length ?? 0))
const recommended = computed(() => template.value?.recommended?.filter(key =>
  template.value?.styles.some(style => style.key === key)).slice(0, maxStyles.value) ?? [])
const selectedStyles = computed(() => styles.value.flatMap(key =>
  template.value?.styles.filter(s => s.key === key && s.image) ?? []))
const styleLabel = computed(() => new Map(template.value?.styles.map(style => [style.key, style.label])))
let templateRequest: AbortController | undefined
let modelsRequest: AbortController | undefined
let previewRequest: AbortController | undefined
let submissionRequest: AbortController | undefined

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
    demoUnit.value = result.demoUnitCredits
    demoLimit.value = result.demoBatchLimit
    const next = result.items.find(item => item.templateId === props.templateId)
    template.value = next
    if (next && preserveDraft) {
      fields.value = Object.fromEntries(next.fields.map(field => [field.key, fields.value[field.key] ?? '']))
      styles.value = styles.value.filter(key => next.styles.some(style => style.key === key))
    }
    const saved = batchDraft.draft
    if (next && saved && saved.userId === auth.session?.userId && saved.input.templateId === next.templateId) {
      fields.value = Object.fromEntries(next.fields.map(field => [field.key, saved.input.fields[field.key] ?? '']))
      styles.value = saved.input.styles.filter(key => next.styles.some(style => style.key === key))
      modelId.value = saved.input.modelId
      chosenPolicy.value = saved.input.routingPolicy ?? 'FIXED'
      batchDraft.discardDraft()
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
  if (!currentTemplate || !auth.isLoggedIn || !selectedModel.value || !styles.value.length ||
    styles.value.length > maxStyles.value || templateChanged.value || pending.value) return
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

function randomIdea() {
  if (!template.value) return
  const choices = [template.value.example.fields, ...(template.value.ideas ?? [])]
    .filter(idea => Object.keys(idea).some(key => idea[key] !== fields.value[key]))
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
    const result = await submitBatch(snapshot.input, snapshot.requestId,
      AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]))
    if (!controller.signal.aborted) accepted(result)
  } catch (error) {
    if (controller.signal.aborted) return
    if (resending) {
      if (error instanceof ApiError && error.status === 429) deferPending(error)
      else {
        submitError.value = '重发未确认原请求的结果，请继续核对。'
        verify = true
      }
    } else if (error instanceof ApiError && ((error.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 401)
        || error.code === 'BATCH_DISABLED')) {
      batchDraft.setPending(null)
      submitError.value = formatApiErrorMessage(error, '批次提交失败，请检查后再试。')
      if (error.code === 'TEMPLATE_CHANGED') templateChanged.value = true
      if (['PRICE_CHANGED', 'TEMPLATE_CHANGED', 'PREVIEW_CHANGED', 'TRIAL_LIMIT', 'MODEL_UNAVAILABLE', 'CAPABILITY_CHANGED'].includes(error.code)) {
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
    userId: auth.session.userId, requestId: createIdempotencyKey('BATCH'),
    input: { ...previewInput.value, pricingVersion, previewHash }, submittedAt: Date.now()
  })
  void sendPending(false)
}

watch(() => props.templateId, () => void loadTemplate(), { immediate: true })
watch(() => auth.session, (session, previous) => {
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
}, { flush: 'sync' })
watch(modelId, () => {
  chosenPolicy.value = availableRoutingPolicy(selectedModel.value?.strategies, 'FIXED')
}, { flush: 'sync' })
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
  <main class="page-container template-workbench">
    <nav class="workbench-nav" aria-label="创作方式">
      <RouterLink to="/templates"><PhArrowLeft :size="16" /> 创作模板</RouterLink>
      <RouterLink to="/create">单图工作台 <PhArrowRight :size="16" /></RouterLink>
    </nav>

    <p v-if="templateLoading" class="panel state" role="status">正在加载模板…</p>
    <div v-else-if="templateError" class="notice-banner danger state" role="alert">
      <span>{{ templateError }}</span>
      <button class="btn btn-secondary btn-sm" type="button" @click="loadTemplate(true)">重新加载</button>
    </div>
    <div v-else-if="!template" class="panel state">
      <h1 class="page-title">该模板当前不可用</h1>
      <RouterLink to="/templates">返回模板列表</RouterLink>
    </div>
    <template v-else>
      <header class="workbench-heading">
        <h1 class="page-title">{{ template.title }}</h1>
        <p class="page-subtitle">填写一次画面描述，挑选风格对比。每种风格生成一张。</p>
      </header>
      <form class="workbench-grid" @submit.prevent="requestPreview">
        <section class="panel settings" aria-label="模板参数">
          <div class="section-heading">
            <h2>画面参数</h2>
            <div class="shortcuts">
              <button class="btn btn-ghost btn-sm" type="button" @click="applyExample">填入示例</button>
              <button v-if="template.ideas?.length" class="btn btn-ghost btn-sm" type="button" @click="randomIdea">
                <PhShuffle :size="16" />随机灵感
              </button>
            </div>
          </div>
          <div class="prompt-fields">
            <div v-for="field in template.fields" :key="field.key" class="field">
              <label :for="`template-field-${field.key}`">{{ field.label }}{{ field.required ? '（必填）' : '' }}</label>
              <textarea :id="`template-field-${field.key}`" v-model="fields[field.key]" rows="1"
                :placeholder="template.example?.fields[field.key] || (field.key === 'avoid' ? '如文字、水印、杂乱背景' : '')"
                :maxlength="field.maxLength" :aria-describedby="`template-length-${field.key}`"
                :aria-invalid="errorField === field.key || (fields[field.key]?.length ?? 0) > field.maxLength"
                :required="field.required" />
              <small :id="`template-length-${field.key}`">{{ fields[field.key]?.length ?? 0 }} / {{ field.maxLength }}</small>
            </div>
          </div>

          <fieldset class="styles">
            <legend>图片风格</legend>
            <div class="section-heading">
              <p class="selection-limit">已选 {{ styles.length }} / {{ maxStyles }} 种</p>
              <div class="shortcuts">
                <button v-if="styles.length" type="button" class="btn btn-ghost btn-sm" @click="styles = []">清空</button>
                <button v-if="recommended.length" type="button" class="btn btn-ghost btn-sm" @click="styles = [...recommended]">
                  <PhSparkle :size="16" weight="fill" />推荐组合
                </button>
              </div>
            </div>
            <div class="style-grid">
              <label v-for="style in template.styles" :key="style.key" class="style-choice" :title="style.description">
                <input v-model="styles" type="checkbox" :value="style.key"
                  :disabled="!styles.includes(style.key) && styles.length >= maxStyles" />
                <img v-if="style.image" :src="style.image" alt="" loading="lazy" />
                <strong>{{ style.label }}</strong>
              </label>
            </div>
            <small class="style-note">配图是同一主体的风格参考。本地演示模型只生成几何图案。</small>
            <StylePresets v-model="styles" v-model:fields="fields" :template="template" :limit="maxStyles" :owner="auth.session?.userId" />
            <p v-if="styles.length > maxStyles" class="selection-limit" role="alert">请减少风格数量后重新预览。</p>
          </fieldset>

          <div v-if="auth.isLoggedIn" class="field">
            <label for="template-model">生成模型</label>
            <p v-if="modelsLoading" role="status">正在查询账号可用模型…</p>
            <div v-else-if="modelsError" class="notice-banner danger state" role="alert">
              <span>{{ modelsError }}</span>
              <button v-if="!templateChanged" class="btn btn-secondary btn-sm" type="button" @click="loadModels()">重新查询</button>
            </div>
            <p v-else-if="!models.length" role="status">当前没有可用模型。</p>
            <select v-else id="template-model" v-model="modelId" required>
              <option value="" disabled>请选择生成模型</option>
              <option v-if="modelId && !selectedModel" :value="modelId" disabled>所选模型已失效</option>
              <option v-for="model in models" :key="model.modelId" :value="model.modelId">
                {{ model.mode === 'DEMO' ? '本地演示' : '万相试用' }} · 最多 {{ model.maxBatchSize }} 张
              </option>
            </select>
          </div>
          <RoutingPolicyField v-if="currentRouting.routingPolicy && selectedModel?.strategies && selectedModel.strategies.length > 1"
            id="batch-routing-policy" v-model="chosenPolicy" :strategies="selectedModel.strategies" :disabled="!!pending || submitting" />
        </section>

        <section class="panel quote-panel" aria-label="预览报价">
          <h2>预览报价</h2>
          <div v-if="!preview && selectedStyles.length" class="references" aria-label="风格参考对比">
            <figure v-for="s in selectedStyles" :key="s.key">
              <img :src="s.image" :alt="s.description" />
              <figcaption>{{ s.label }}</figcaption>
            </figure>
          </div>
          <figure v-else-if="!preview && template.cover" class="reference">
            <img :src="template.cover" :alt="template.example.description" />
            <figcaption>构图参考 · {{ template.example.description }}</figcaption>
          </figure>
          <div v-if="pending || submitError" class="notice-banner warning state" role="status">
            <p>{{ submitError || '正在核对提交结果…' }}</p>
            <template v-if="pending">
              <p v-if="!batchDraft.persisted">当前浏览器无法保存请求。请在关闭页面前核对，或记下请求号 {{ pending.requestId }}。</p>
              <button type="button" class="btn btn-secondary btn-sm" :disabled="submitting" @click="checkPending">核对提交</button>
              <button v-if="canResend" type="button" class="btn btn-secondary btn-sm" :disabled="submitting" @click="sendPending()">按原请求重发</button>
            </template>
            <RouterLink v-if="insufficientCredits" class="btn btn-secondary btn-sm"
              :to="{ name: 'credits', query: { templateId: props.templateId } }">前往算力中心</RouterLink>
          </div>
          <div v-if="templateChanged" class="notice-banner warning state" role="alert">
            <span>模板已更新。加载最新版本后，请检查保留下来的参数。</span>
            <button class="btn btn-secondary btn-sm" type="button" @click="loadTemplate(true)">加载最新模板</button>
          </div>
          <div v-else-if="previewError" class="notice-banner danger state" role="alert">
            {{ errorIndex === undefined ? '' : `第 ${errorIndex + 1} 张 · ` }}{{ previewError }}
          </div>
          <div v-if="preview" role="status">
            <div class="quote-total">
              <span>预计总价</span>
              <strong>{{ preview.totalCredits }} 点</strong>
            </div>
            <p class="quote-caption">{{ preview.items.length }} 张 · {{ preview.unitCredits }} 点/张 · {{ preview.width }} × {{ preview.height }}</p>
            <p v-if="previewInput?.routingPolicy" class="quote-caption">{{ routingLabels[previewInput.routingPolicy] }}</p>
            <ol class="preview-items">
              <li v-for="item in preview.items" :key="item.index">
                <strong>{{ styleLabel.get(item.style) ?? item.style }}</strong>
                <p>{{ item.prompt }}</p>
              </li>
            </ol>
          </div>
          <template v-else-if="!previewError && !templateChanged">
            <div v-if="styles.length && unit != null && styles.length <= maxStyles" class="quote-total estimate" role="status">
              <span>{{ selectedModel ? '预计' : '演示估算' }} · {{ styles.length }} 张 × {{ unit }} 点</span>
              <strong>{{ styles.length * unit }} 点</strong>
            </div>
            <p class="style-note">预览免费，实际费用以报价为准。生成后可在批次详情中裁切导出横版或竖版图片。</p>
          </template>
          <button v-if="!auth.isLoggedIn" type="button" class="btn btn-primary"
            @click="ui.openLoginModal('登录后查看账号可用模型和报价。')">登录后预览</button>
          <button v-else type="submit" class="btn btn-primary"
            :class="{ 'btn-secondary': preview }"
            :disabled="previewLoading || modelsLoading || !selectedModel || !styles.length || styles.length > maxStyles || templateChanged || !!pending || submitting">
            {{ previewLoading ? '正在计算报价…' : preview ? '重新获取报价' : '预览报价' }}
          </button>
          <button v-if="preview && !pending" type="button" class="btn btn-primary batch-confirm"
            :disabled="submitting" @click="confirmOpen = true">确认生成 {{ preview.items.length }} 张</button>
        </section>
      </form>
    </template>
    <ConfirmModal :open="confirmOpen && !!preview" title="确认批量创作"
      :message="`${previewInput?.routingPolicy ? routingLabels[previewInput.routingPolicy] + '。' : ''}最多冻结 ${preview?.totalCredits ?? 0} 点，按成功张数结算。`"
      confirm-label="确认冻结并生成" @confirm="confirmBatch" @cancel="confirmOpen = false" />
  </main>
</template>

<style scoped>
.reference { margin: 16px 0; }
.reference img { width: 100%; height: clamp(150px,22vw,260px); object-fit: cover; object-position: center 63%; border-radius: 12px; }
.reference figcaption { margin-top: 6px; color: var(--text-secondary); font-size: 13px; }
.workbench-nav { display: flex; justify-content: space-between; gap: 16px; margin-bottom: 16px; }
.workbench-nav a { display: inline-flex; align-items: center; gap: 6px; }
.workbench-heading { margin-bottom: 18px; }
.workbench-grid { display:grid; grid-template-columns:minmax(0,1.68fr) minmax(340px,1fr); align-items:start; gap:20px; }
.settings, .quote-panel, .state { padding:clamp(16px,2vw,24px); }
.section-heading,.shortcuts { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:6px; }
.shortcuts .btn { color:var(--brand-primary); padding-inline:8px; }
h2 { font-size:18px; margin:0; }
.prompt-fields { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:0 16px; }
.field { display:grid; grid-template-columns:1fr auto; gap:5px; margin-top:12px; font-size:14px; }
.field label { font-weight:550; }
.field small { grid-column:2; grid-row:1; color:var(--text-muted); align-self:center; }
.field textarea,.field select,.field>p,.field>div { grid-column:1/-1; }
.field textarea,.field select { width:100%; min-width:0; border:1px solid var(--border-strong); border-radius:9px; padding:9px 11px; font:inherit; color:inherit; background:transparent; resize:vertical; }
.field textarea[aria-invalid=true] { border-color:var(--tone-danger-text); }
.styles { border:none; padding:0; min-width:0; margin:22px 0 0; }
.styles legend { font-weight:650; padding:0; font-size:18px; }
.selection-limit { margin:6px 0; font-size:14px; color:var(--text-secondary); }
.style-grid { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:12px; margin-top:10px; }
.style-choice { display:grid; position:relative; overflow:hidden; border:1px solid var(--border-subtle); border-radius:12px; cursor:pointer; }
.style-choice:hover { border-color:var(--brand-soft-border); }
.style-choice:has(:checked) { color:var(--brand-primary); background:var(--brand-soft); border-color:var(--brand-primary); box-shadow:0 0 0 1px var(--brand-primary); }
.style-choice:has(:disabled) { opacity:.55; cursor:default; }
.style-choice:focus-within { outline:2px solid var(--brand-primary); outline-offset:2px; }
.style-choice img { width:100%; aspect-ratio:1.28; object-fit:cover; }
.style-choice strong { font-size:14px; font-weight:600; text-align:center; padding:7px 0; }
.style-choice:not(:has(img)) strong { padding-inline:4px 30px; }
.style-choice input { position:absolute; top:8px; right:8px; margin:0; width:18px; height:18px; accent-color:var(--brand-primary); }
.style-note { font-size:13px; color:var(--text-secondary); display:block; margin:10px 0 0; }
.references { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; margin:16px 0; }
.references:has(figure:nth-child(3):last-child),.references:has(figure:nth-child(5)) { grid-template-columns:repeat(3,minmax(0,1fr)); }
.references figure { margin:0; position:relative; }
.references figure:only-child { grid-column:1/-1; }
.references figure:only-child img { max-height:290px; }
.references img { width:100%; aspect-ratio:1; object-fit:cover; border-radius:12px; }
.references figcaption { position:absolute; bottom:6px; left:6px; padding:3px 7px; background:#191731bd; color:white; font-size:12px; border-radius:7px; }
.estimate { color:var(--brand-primary); border-top:1px solid var(--border-subtle); padding-top:12px; }
@media(min-width:761px) and (max-width:1000px) { .style-grid { grid-template-columns:repeat(3,minmax(0,1fr)); } }
@media(min-width:761px) and (min-height:720px) { .quote-panel:not(:has(.preview-items)) { position:sticky; top:82px; } }
@media(max-width:760px) { .quote-panel .btn-primary { width:100%; margin-left:0; } }
@media(max-width:550px) {
  .references:has(figure:nth-child(3):last-child) { gap:6px; }
  .references:has(figure:nth-child(3):last-child) figcaption { left:3px; bottom:3px; padding:2px 4px; }
  .style-grid,.references:has(figure:nth-child(5)) { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .prompt-fields { grid-template-columns:1fr; }
  .shortcuts { gap:2px; }
  .shortcuts .btn { padding-inline:4px; font-size:13px; }
}
.quote-panel .btn { margin-top: 12px; }
.batch-confirm { margin-inline-start: 10px; }
.quote-total { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.quote-total strong { font-size: clamp(1.55rem, 3vw, 2.15rem); font-variant-numeric: tabular-nums; }
.quote-caption { margin: 2px 0 12px; }
.preview-items { margin: 0 0 6px; padding-inline-start: 22px; }
.preview-items li { padding: 10px 0; border-top: 1px solid var(--border, #d3d7d3); }
.preview-items p { margin: 4px 0 0; white-space: pre-line; overflow-wrap: anywhere; }
@media (max-width: 760px) { .workbench-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
