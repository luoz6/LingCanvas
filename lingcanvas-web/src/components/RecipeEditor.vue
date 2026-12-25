<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowLeft, PhArrowsClockwise, PhSparkle } from '@phosphor-icons/vue'
import { fetchModelCapabilities, fetchModelQuote, fetchTaskRecipe } from '@/api/creation'
import type { CommunityRecipe } from '@/api/community'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'
import ConfirmModal from '@/components/ConfirmModal.vue'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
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

const recipeModelOptions = computed<StudioSelectOption[]>(() => {
  const opts: StudioSelectOption[] = []
  if (modelId.value && !models.value.some((model) => model.modelId === modelId.value)) {
    opts.push({ value: modelId.value, label: '原模型当前不可用，请重新选择', disabled: true })
  }
  for (const model of models.value) {
    opts.push({
      value: model.modelId,
      label: model.modelId === '301' ? '本地演示' : '万相试用',
      badge: `${model.costCredits} 点`
    })
  }
  return opts
})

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
  <main class="page-container recipe-page">
    <RouterLink class="back-link" :to="communityRecipe ? '/explore' : '/library'">
      <PhArrowLeft :size="15" aria-hidden="true" />
      <span>{{ communityRecipe ? '返回灵感社区' : '返回任务与作品' }}</span>
    </RouterLink>
    <div class="recipe-header">
      <h1 class="page-title recipe-title">{{ communityRecipe ? '同款创作' : '使用这组参数' }}</h1>
      <p v-if="recipe" class="page-subtitle tabular-nums">
        <template v-if="communityRecipe">请检查画面描述，并确认你当前的模型报价。</template>
        <template v-else>来源任务 {{ taskId }} · {{ recipe.width }} × {{ recipe.height }} PNG</template>
      </p>
    </div>
    <section class="panel recipe-panel">
      <p v-if="loading" class="recipe-state" role="status">正在读取创作参数与最新报价…</p>
      <p v-if="message" class="notice-banner warning" role="alert">{{ message }}</p>
      <p v-if="!auth.isLoggedIn" class="recipe-state">请先登录后读取创作参数。</p>
      <template v-if="recipe">
        <div class="field-group">
          <div class="label-row">
            <label for="recipe-prompt" class="field-label">画面描述</label>
            <span class="char-hint tabular-nums" :class="{ over: prompt.length > (modelId === '302' ? 500 : 2000) }">
              {{ prompt.length }} / {{ modelId === '302' ? 500 : 2000 }}
            </span>
          </div>
          <textarea id="recipe-prompt" v-model="prompt" rows="7" class="field-textarea" />
        </div>

        <div class="field-group">
          <label for="recipe-model" class="field-label">生成模型</label>
          <StudioSelect
            id="recipe-model"
            v-model="modelId"
            :options="recipeModelOptions"
            placeholder="请选择生成模型"
            aria-label="生成模型"
          />
        </div>

        <div v-if="quote" class="quote-callout tabular-nums">
          <span>本次最新报价 <strong>{{ quote.costCredits }} 点</strong>。参数相同也可能生成不同图像。</span>
        </div>

        <div class="recipe-actions">
          <button type="button" class="btn btn-secondary" @click="refreshQuote">
            <PhArrowsClockwise :size="15" aria-hidden="true" />
            <span>重查报价</span>
          </button>
          <button v-if="sourceUnavailable" type="button" class="btn btn-secondary" @click="detachSource">移除来源关联</button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="sourceUnavailable || !quote || !prompt.trim() || submitting || !!creation.pendingSubmission || prompt.length > (modelId === '302' ? 500 : 2000)"
            @click="confirm = true"
          >
            <PhSparkle :size="15" weight="bold" aria-hidden="true" />
            <span>确认报价并生成</span>
          </button>
        </div>
        <p v-if="creation.pendingSubmission && !submitting" class="notice-banner info" role="status">
          有一笔创作请求待确认。<RouterLink to="/create" class="inline-action-link">前往工作台核对或按原请求号重试</RouterLink>
        </p>
      </template>
      <button v-else-if="!loading && auth.isLoggedIn" class="btn btn-secondary" @click="load">重新加载</button>
    </section>
    <ConfirmModal :open="confirm" title="确认再次创作" :message="`本次最多冻结 ${quote?.costCredits ?? 0} 点。`"
      confirm-label="确认生成" @confirm="submit" @cancel="confirm = false" />
  </main>
</template>

<style scoped>
.recipe-page { max-width: 820px; }
.back-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 13.5px;
  font-weight: 550;
  color: var(--text-secondary);
  margin-bottom: 12px;
}
.back-link:hover { color: var(--text-primary); }
.recipe-header { margin-bottom: 18px; }
.recipe-title { margin: 0; }
.recipe-panel {
  padding: clamp(20px, 3vw, 28px);
  display: grid;
  gap: 16px;
}
.recipe-state { margin: 0; color: var(--text-secondary); }
.label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.char-hint { font-size: 12px; color: var(--text-muted); }
.char-hint.over { color: var(--tone-danger-text); font-weight: 650; }
.quote-callout {
  padding: 12px 14px;
  border-radius: 11px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 13.5px;
  color: var(--text-secondary);
}
.quote-callout strong { color: var(--text-primary); font-weight: 700; }
.recipe-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding-top: 4px;
}
.inline-action-link {
  color: var(--text-primary);
  font-weight: 650;
  text-decoration: underline;
  text-underline-offset: 3px;
}
</style>
