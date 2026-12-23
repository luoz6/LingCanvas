<script setup lang="ts">
import { onScopeDispose, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { fetchModelCapabilities, fetchModelQuote, fetchTaskRecipe } from '@/api/creation'
import type { CommunityRecipe } from '@/api/community'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'
import ConfirmModal from '@/components/ConfirmModal.vue'
import type { ApiModelQuote, RoutingSelection } from '@/types/api'
import type { TaskRecipe } from '@/types/templates'
import { enrichModelQuote } from '@/utils/catalogMeta'
import { createIdempotencyKey } from '@/utils/format'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{ taskId?: string; communityRecipe?: CommunityRecipe }>()
const auth = useAuthStore()
const creation = useCreationStore()
const router = useRouter()
const recipe = ref<TaskRecipe>()
const prompt = ref('')
const modelId = ref('')
const quote = ref<ApiModelQuote>()
const routeSelection = ref<RoutingSelection>({})
const models = ref<ApiModelQuote[]>([])
const message = ref('')
const loading = ref(false)
const submitting = ref(false)
const confirm = ref(false)
const sourceUnavailable = ref(false)
const detached = ref(false)
let request: AbortController | undefined
let quoteSequence = 0

async function load(): Promise<void> {
  request?.abort()
  if (!auth.isLoggedIn) return
  const current = new AbortController()
  request = current
  loading.value = true
  message.value = ''
  try {
    const value = props.communityRecipe ?? (props.taskId ? await fetchTaskRecipe(props.taskId,current.signal) : undefined)
    if (!value) return
    if (current.signal.aborted) return
    recipe.value = value
    prompt.value = value.prompt
    modelId.value = value.modelId
    const choices = await Promise.allSettled(['301', '302'].map(id => fetchModelQuote(id, current.signal)))
    if (current.signal.aborted) return
    models.value = choices.flatMap(choice => choice.status === 'fulfilled' ? [choice.value] : [])
    await refreshQuote()
  } catch (error) {
    if (!current.signal.aborted) message.value = formatApiErrorMessage(error, '暂时无法加载创作参数。')
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

async function refreshQuote(): Promise<void> {
  const current = request
  const sequence = ++quoteSequence
  quote.value = undefined
  routeSelection.value = {}
  confirm.value = false
  if (!current || current.signal.aborted || !auth.isLoggedIn || !modelId.value) return
  const id = modelId.value
  try {
    const [result, capabilities] = await Promise.all([
      fetchModelQuote(id, current.signal),
      fetchModelCapabilities(id, current.signal).catch(() => undefined)
    ])
    if (!current.signal.aborted && sequence === quoteSequence && modelId.value === id) {
      if (capabilities?.modelId === id && capabilities.strategies?.length === 1 && capabilities.strategies[0] === 'AUTO') {
        routeSelection.value = { routingPolicy: 'AUTO', capabilityVersion: capabilities.capabilityVersion }
      }
      quote.value = result
    }
  } catch (error) {
    if (!current.signal.aborted && sequence === quoteSequence && modelId.value === id) message.value = formatApiErrorMessage(error)
  }
}

async function submit(): Promise<void> {
  const current = request
  if (!current || !quote.value || submitting.value || creation.pendingSubmission || sourceUnavailable.value) return
  confirm.value = false
  submitting.value = true
  const outcome = await creation.submitTask({
    prompt: prompt.value,
    quote: enrichModelQuote(quote.value),
    idempotencyKey: createIdempotencyKey('TASK'),
    sourceTaskId: props.taskId,
    sourcePostId: detached.value ? undefined : props.communityRecipe?.postId,
    sourceRevision: detached.value ? undefined : props.communityRecipe?.revision,
    ...routeSelection.value
  })
  if (current.signal.aborted) return
  submitting.value = false
  if (outcome.ok) {
    await router.push({ path: '/create', query: { task: outcome.taskId } })
  } else {
    message.value = outcome.message || '请确认最新报价后重试。'
    sourceUnavailable.value = outcome.code === 'SOURCE_UNAVAILABLE'
    if (!outcome.uncertain && !sourceUnavailable.value) await refreshQuote()
  }
}

function detachSource(): void {
  detached.value = true
  sourceUnavailable.value = false
  message.value = '已移除来源关联。请检查参数和最新报价后继续。'
  void refreshQuote()
}

watch([() => props.taskId, () => props.communityRecipe, () => auth.session], () => {
  request?.abort()
  recipe.value = undefined
  quote.value = undefined
  routeSelection.value = {}
  models.value = []
  prompt.value = ''
  message.value = ''
  submitting.value = false
  confirm.value = false
  sourceUnavailable.value = false
  detached.value = false
  void load()
}, { immediate: true, flush: 'sync' })
watch(modelId, () => void refreshQuote())
watch(prompt, () => { confirm.value = false })
onScopeDispose(() => request?.abort())
</script>

<template>
  <main class="page-container">
    <RouterLink :to="communityRecipe ? '/explore' : '/library'">{{ communityRecipe ? '返回灵感社区' : '返回任务与作品' }}</RouterLink>
    <h1 class="page-title recipe-title">{{ communityRecipe ? '同款创作' : '使用这组参数' }}</h1>
    <section class="panel recipe-panel">
      <p v-if="loading" role="status">正在读取创作参数与最新报价…</p>
      <p v-if="message" class="notice-banner warning" role="alert">{{ message }}</p>
      <p v-if="!auth.isLoggedIn">请先登录后读取创作参数。</p>
      <template v-if="recipe">
        <p v-if="communityRecipe">请检查画面描述，并确认你当前的模型报价。</p>
        <p v-else>来源任务 {{ taskId }} · {{ recipe.width }} × {{ recipe.height }}</p>
        <label for="recipe-prompt">画面描述</label>
        <textarea id="recipe-prompt" v-model="prompt" rows="8" />
        <label for="recipe-model">生成模型</label>
        <select id="recipe-model" v-model="modelId">
          <option v-if="!models.some(model => model.modelId === modelId)" :value="modelId" disabled>原模型当前不可用，请重新选择</option>
          <option v-for="model in models" :key="model.modelId" :value="model.modelId">{{ model.modelId === '301' ? '本地演示' : '万相试用' }}</option>
        </select>
        <p v-if="quote">本次最新报价 {{ quote.costCredits }} 点。参数相同也可能生成不同图像。</p>
        <button type="button" class="btn btn-secondary" @click="refreshQuote">重查报价</button>
        <button v-if="sourceUnavailable" type="button" class="btn btn-secondary" @click="detachSource">移除来源关联</button>
        <button type="button" class="btn btn-primary" :disabled="sourceUnavailable || !quote || !prompt.trim() || submitting || !!creation.pendingSubmission || prompt.length > (modelId === '302' ? 500 : 2000)" @click="confirm = true">确认报价并生成</button>
        <p v-if="creation.pendingSubmission && !submitting" role="status">
          有一笔创作请求待确认。<RouterLink to="/create">前往工作台核对或按原请求号重试</RouterLink>
        </p>
      </template>
      <button v-else-if="!loading && auth.isLoggedIn" class="btn btn-secondary" @click="load">重新加载</button>
    </section>
    <ConfirmModal :open="confirm" title="确认再次创作" :message="`本次最多冻结 ${quote?.costCredits ?? 0} 点。`"
      confirm-label="确认生成" @confirm="submit" @cancel="confirm = false" />
  </main>
</template>

<style scoped>
.recipe-title { margin-block: 16px; }
.recipe-panel { padding: clamp(18px, 3vw, 28px); max-width: 820px; }
label { display: block; margin: 14px 0 6px; font-size: 13.5px; font-weight: 600; color: var(--text-primary); }
textarea, select {
  width: 100%;
  padding: 10px 12px;
  border: 1px solid var(--border-default);
  border-radius: 10px;
  font: inherit;
  font-size: 14px;
  background: var(--bg-surface);
  color: var(--text-primary);
}
textarea:focus, select:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}
select option { background: var(--bg-surface); color: var(--text-primary); }
.btn { margin: 12px 10px 0 0; }
</style>
