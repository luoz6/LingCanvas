<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhCaretDown,
  PhSparkle,
  PhX
} from '@phosphor-icons/vue'
import CommunityGrid from '@/components/CommunityGrid.vue'
import InspirationGallery from '@/components/InspirationGallery.vue'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
import TemplateGallery from '@/components/TemplateGallery.vue'
import { fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCatalogStore } from '@/stores/catalog'
import { isTerminalTaskStatus, useCreationStore } from '@/stores/creation'
import type { CreationTemplate } from '@/types/templates'

interface TopicMeta {
  fallbackTemplateId: string
  fallbackAppId: string
  title: string
  wash: string
  samplePrompt: string
  fallbackCover: string
  primary?: boolean
}

const creationModeOptions: StudioSelectOption[] = [
  { value: 'multi', label: '多风格', description: '一次生成并对比多种画风' },
  { value: 'single', label: '单图', description: '自由描述并精修单张画面' }
]

const TOPIC_PRESETS: TopicMeta[] = [
  {
    fallbackTemplateId: '1001',
    fallbackAppId: '102',
    title: '商品场景',
    wash: '#f4eee5',
    samplePrompt: '一只哑光白瓷杯，晨光透过薄纱，在桌面上投下叶影。',
    fallbackCover: '/samples/styles/daylight.webp',
    primary: true
  },
  {
    fallbackTemplateId: '1004',
    fallbackAppId: '104',
    title: '风景壁纸',
    wash: '#eaf3f8',
    samplePrompt: '群山环抱的湖面上，一叶白帆驶过，远处山顶覆着薄雪。',
    fallbackCover: '/samples/styles/sunny.webp',
    primary: true
  },
  {
    fallbackTemplateId: '1002',
    fallbackAppId: '101',
    title: '灵感插画',
    wash: '#ebf2ef',
    samplePrompt: '红顶小屋藏在山腰，松林间漂着一层薄雾。',
    fallbackCover: '/samples/styles/watercolor.webp',
    primary: true
  },
  {
    fallbackTemplateId: '1003',
    fallbackAppId: '103',
    title: '人像写真',
    wash: '#f1efea',
    samplePrompt: '穿米白风衣的短发成年女性，站在海边木栈道上。',
    fallbackCover: '/samples/styles/breeze.webp',
    primary: true
  },
  {
    fallbackTemplateId: '1005',
    fallbackAppId: '105',
    title: '室内设计',
    wash: '#f3efe9',
    samplePrompt: '客厅朝南，落地窗旁放一张低矮的亚麻沙发。',
    fallbackCover: '/samples/styles/nordic.webp',
    primary: true
  },
  {
    fallbackTemplateId: '1006',
    fallbackAppId: '106',
    title: '萌宠创作',
    wash: '#f4efe9',
    samplePrompt: '一只胸前有白毛的橘猫，正好奇地望着镜头。',
    fallbackCover: '/samples/styles/clay.webp'
  },
  {
    fallbackTemplateId: '1007',
    fallbackAppId: '107',
    title: '国风艺术',
    wash: '#ebefec',
    samplePrompt: '群山间一只丹顶鹤掠过河面，水面泛起涟漪。',
    fallbackCover: '/samples/styles/mineral.webp'
  },
  {
    fallbackTemplateId: '1008',
    fallbackAppId: '108',
    title: '创意海报',
    wash: '#f7eee9',
    samplePrompt: '带环行星从地平线升起，山脊的轮廓被照亮。',
    fallbackCover: '/samples/styles/scifi.webp'
  }
]

interface ResolvedTopic {
  templateId: string
  appId: string
  title: string
  wash: string
  samplePrompt: string
  cover: string
  primaryMaxLength: number
  primary: boolean
}

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const creationStore = useCreationStore()
const batchDraftStore = useBatchDraftStore()

const selectedTitle = ref<string>('商品场景')
const draftText = ref('')
const priorBeforeExample = ref<string | null>(null)
const exampleFilledNotice = ref(false)
const creationMode = ref<'multi' | 'single'>('multi')
const activeFeedTab = ref<'inspiration' | 'templates' | 'community'>('inspiration')
const moreTopicsOpen = ref(false)
const featuredWorks = ref<CommunityCard[]>([])
let request: AbortController | undefined

function findLiveTemplate(preset: TopicMeta): CreationTemplate | undefined {
  return (
    catalogStore.templates.find((t) => t.title === preset.title) ??
    catalogStore.templates.find((t) => t.templateId === preset.fallbackTemplateId)
  )
}

const resolvedTopics = computed<ResolvedTopic[]>(() =>
  TOPIC_PRESETS.map((preset) => {
    const live = findLiveTemplate(preset)
    const primaryField = live?.fields.find((f) => f.key === 'subject') ?? live?.fields[0]
    const recKey = live?.recommended?.[0]
    const recImage = recKey ? live?.styles.find((s) => s.key === recKey)?.image : undefined
    const matchedApp = catalogStore.tools.find((a) => a.title === preset.title)
    return {
      templateId: live?.templateId ?? preset.fallbackTemplateId,
      appId: matchedApp?.appId ?? preset.fallbackAppId,
      title: live?.title ?? preset.title,
      wash: preset.wash,
      samplePrompt: preset.samplePrompt,
      cover: recImage || live?.cover || preset.fallbackCover,
      primaryMaxLength: primaryField?.maxLength ?? 80,
      primary: Boolean(preset.primary)
    }
  })
)

const primaryTopics = computed(() => resolvedTopics.value.filter((t) => t.primary))
const currentTopic = computed<ResolvedTopic>(
  () => resolvedTopics.value.find((t) => t.title === selectedTitle.value) ?? resolvedTopics.value[0]
)
const isSecondaryTopicSelected = computed(() => !currentTopic.value.primary)

const activeMaxLength = computed(() => (creationMode.value === 'single' ? 1500 : currentTopic.value.primaryMaxLength))
const trimmedLength = computed(() => draftText.value.trim().length)
const isOverLength = computed(() => trimmedLength.value > activeMaxLength.value)

const continueDraftItem = computed(() => batchDraftStore.latestTemplateDraft)

const latestTask = computed(() => (authStore.isLoggedIn ? creationStore.tasks[0] ?? null : null))
const resumeSummary = computed(() => {
  const first = latestTask.value
  if (!first) return null
  if (first.batchId) {
    const group = creationStore.tasks.filter((t) => t.batchId === first.batchId)
    const delivered = group.filter((t) => t.status === 'SUCCEEDED').length
    const active = group.filter((t) => !isTerminalTaskStatus(t.status)).length
    return {
      title: first.subjectSummary || first.templateTitle || `批次 ${first.batchId}`,
      detail: `最近创作 · ${delivered} 张已交付${active > 0 ? ` · ${active} 张处理中` : ''}`,
      to: `/batches/${encodeURIComponent(first.batchId)}`,
      cover: currentTopic.value.cover
    }
  }
  return {
    title: first.subjectSummary || '单图创作',
    detail: `最近创作 · ${first.status === 'SUCCEEDED' ? '已交付' : isTerminalTaskStatus(first.status) ? '已结束' : '处理中'}`,
    to: '/library',
    cover: currentTopic.value.cover
  }
})

// Switching topic ONLY updates wash / reference image / placeholder, NEVER overwrites user input!
function selectTopic(topic: ResolvedTopic): void {
  selectedTitle.value = topic.title
  moreTopicsOpen.value = false
  if (exampleFilledNotice.value) {
    exampleFilledNotice.value = false
    priorBeforeExample.value = null
  }
}

function fillExample(): void {
  priorBeforeExample.value = draftText.value
  draftText.value = currentTopic.value.samplePrompt
  exampleFilledNotice.value = true
}

function undoExample(): void {
  if (priorBeforeExample.value !== null) {
    draftText.value = priorBeforeExample.value
  }
  priorBeforeExample.value = null
  exampleFilledNotice.value = false
}

function onDraftInput(): void {
  if (exampleFilledNotice.value) {
    exampleFilledNotice.value = false
    priorBeforeExample.value = null
  }
}

function enterWorkbench(): void {
  if (isOverLength.value) return
  const prompt = draftText.value.trim() || currentTopic.value.samplePrompt
  if (creationMode.value === 'single') {
    creationStore.selectedAppId = currentTopic.value.appId
    creationStore.promptDraft = prompt
    creationStore.referenceId = undefined
    creationStore.activeTaskId = null
    void router.push('/create')
    return
  }
  batchDraftStore.setComposerHandoff(
    {
      templateId: currentTopic.value.templateId,
      text: prompt
    },
    authStore.session?.userId ?? ''
  )
  void router.push({
    path: '/create',
    query: { templateId: currentTopic.value.templateId }
  })
}

function applyTopicFromQuery(): void {
  const qTopic = typeof route.query.topic === 'string' ? route.query.topic.trim() : ''
  if (!qTopic) return
  const matched = resolvedTopics.value.find((t) => t.templateId === qTopic || t.title === qTopic)
  if (matched) selectedTitle.value = matched.title
}

async function loadFeaturedWorks(): Promise<void> {
  request?.abort()
  const current = new AbortController()
  request = current
  try {
    const page = await fetchCommunityPosts('', '', undefined, current.signal, 'hot')
    if (!current.signal.aborted) {
      featuredWorks.value = page.items.slice(0, 8)
    }
  } catch {
    // Keep plaza usable when community feed is offline or disabled.
  }
}

function updateLikeCount(id: string, count: number): void {
  const item = featuredWorks.value.find((post) => post.postId === id)
  if (item) item.likeCount = count
}

watch(() => route.query.topic, applyTopicFromQuery, { immediate: true })
watch(() => catalogStore.templates, applyTopicFromQuery)

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape' && moreTopicsOpen.value) {
    moreTopicsOpen.value = false
  }
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeydown)
  void catalogStore.loadTemplates()
  void loadFeaturedWorks()
})
onBeforeUnmount(() => window.removeEventListener('keydown', onWindowKeydown))
onScopeDispose(() => request?.abort())
</script>

<template>
  <main class="page-container plaza-page">
    <div v-if="catalogStore.appsError" class="offline notice-banner warning" role="status">
      <span>当前可浏览图库、编辑草稿，联网后再生成。</span>
      <button type="button" class="btn btn-sm btn-secondary" @click="catalogStore.loadAllPublicCatalog()">
        重新连接
      </button>
    </div>

    <!-- V2 Soft-Tinted 66%/34% Split Composer Hero -->
    <section
      class="compose-hero"
      :style="{ '--wash': currentTopic.wash }"
      aria-label="快速灵感创作"
      data-vt-plaza-hero
    >
      <div class="compose-copy">
        <div class="compose-heading-row">
          <h1 class="composer-heading">此刻，想画什么？</h1>
          <RouterLink
            v-if="continueDraftItem"
            :to="{ path: '/create', query: { templateId: continueDraftItem.templateId } }"
            class="continue-draft-chip"
          >
            <img v-if="continueDraftItem.cover" :src="continueDraftItem.cover" alt="" />
            <span>继续编辑 <b>{{ continueDraftItem.templateTitle }}</b></span>
            <PhArrowRight :size="13" aria-hidden="true" />
          </RouterLink>
        </div>

        <form class="composer-entry" @submit.prevent="enterWorkbench">
          <label for="plaza-prompt" class="sr-only">输入画面描述</label>
          <textarea
            id="plaza-prompt"
            v-model="draftText"
            rows="2"
            class="composer-input"
            :placeholder="currentTopic.samplePrompt"
            @input="onDraftInput"
          />
          <div class="composer-toolbar">
            <div class="composer-left">
              <label for="plaza-mode" class="sr-only">创作方式</label>
              <StudioSelect
                id="plaza-mode"
                v-model="creationMode"
                :options="creationModeOptions"
                size="pill"
                :block="false"
                :menu-min-width="216"
                aria-label="创作方式"
              />
              <button
                type="button"
                class="idea-btn"
                title="填入当前主题示例描述"
                @click="fillExample"
              >
                <PhSparkle :size="14" aria-hidden="true" />
                <span>填示例</span>
              </button>
            </div>

            <button
              type="submit"
              class="btn btn-primary composer-submit-btn"
              :disabled="isOverLength"
            >
              <span>进入画布</span>
              <PhArrowRight :size="15" weight="bold" aria-hidden="true" />
            </button>
          </div>
        </form>

        <!-- Explicit Non-Truncating Length / Example Undo Hint -->
        <div v-if="isOverLength" class="composer-hint warn" role="alert">
          <span v-if="creationMode === 'single'">
            描述超过 1500 字（当前 {{ trimmedLength }} 字），请缩短后再进入画布，原文会保留。
          </span>
          <template v-else>
            <span>
              主体限 {{ activeMaxLength }} 字，当前 {{ trimmedLength }} 字。请缩短描述或切到单图，原文会保留。
            </span>
            <button type="button" class="hint-link" @click="creationMode = 'single'">
              切到单图
            </button>
          </template>
        </div>
        <div v-else-if="exampleFilledNotice" class="composer-hint" role="status">
          <span>已填入「{{ currentTopic.title }}」示例</span>
          <button type="button" class="hint-link" @click="undoExample">撤销</button>
        </div>

        <!-- Topic Switcher (NEVER overwrites user text) -->
        <div class="topic-switchline" role="group" aria-label="创作主题">
          <button
            v-for="topic in primaryTopics"
            :key="topic.title"
            type="button"
            class="topic-pill"
            :aria-pressed="currentTopic.title === topic.title"
            @click="selectTopic(topic)"
          >
            {{ topic.title }}
          </button>
          <button
            type="button"
            class="topic-pill"
            :aria-pressed="isSecondaryTopicSelected"
            @click="moreTopicsOpen = true"
          >
            <span>{{ isSecondaryTopicSelected ? currentTopic.title : '更多' }}</span>
            <PhCaretDown :size="13" aria-hidden="true" />
          </button>
        </div>
      </div>

      <div class="compose-art" data-vt-plaza-art>
        <img :src="currentTopic.cover" :alt="`${currentTopic.title} 参考图`" />
        <span class="art-overlay">{{ currentTopic.title }} · 参考图</span>
      </div>
    </section>

    <!-- Single Slim Resume Bar (only for authenticated users with recent tasks) -->
    <RouterLink v-if="resumeSummary" :to="resumeSummary.to" class="resume-bar">
      <img :src="resumeSummary.cover" alt="" class="resume-thumb" />
      <div class="resume-copy">
        <strong>{{ resumeSummary.title }}</strong>
        <p>{{ resumeSummary.detail }}</p>
      </div>
      <span class="resume-go">
        <span>继续查看</span>
        <PhArrowRight :size="15" aria-hidden="true" />
      </span>
    </RouterLink>

    <!-- Clean V2 Gallery Section -->
    <section class="feed-section" aria-label="从喜欢的画面开始" data-vt-plaza-feed>
      <div class="feed-bar">
        <h2 class="feed-heading">从喜欢的画面开始</h2>
        <div class="feed-seg-tabs" role="tablist" aria-label="浏览视图">
          <button
            type="button"
            role="tab"
            class="seg-tab"
            :aria-selected="activeFeedTab === 'inspiration'"
            @click="activeFeedTab = 'inspiration'"
          >
            精选灵感
          </button>
          <button
            type="button"
            role="tab"
            class="seg-tab"
            :aria-selected="activeFeedTab === 'templates'"
            @click="activeFeedTab = 'templates'"
          >
            全部模板
          </button>
          <button
            v-if="featuredWorks.length"
            type="button"
            role="tab"
            class="seg-tab"
            :aria-selected="activeFeedTab === 'community'"
            @click="activeFeedTab = 'community'"
          >
            社区新作
          </button>
        </div>
      </div>

      <template v-if="activeFeedTab === 'templates'">
        <TemplateGallery />
      </template>

      <template v-else-if="activeFeedTab === 'community' && featuredWorks.length">
        <CommunityGrid :items="featuredWorks" @change="updateLikeCount" />
      </template>

      <template v-else>
        <InspirationGallery compact hide-heading />
      </template>
    </section>

    <!-- More Topics Modal -->
    <Teleport to="body">
      <div
        v-if="moreTopicsOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="选择创作主题"
        @click.self="moreTopicsOpen = false"
        @keydown.esc="moreTopicsOpen = false"
      >
        <div class="modal-card topic-modal">
          <div class="topic-modal-head">
            <h2>选择主题</h2>
            <button type="button" class="topic-modal-close" aria-label="关闭" @click="moreTopicsOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="topic-catalog-grid">
            <button
              v-for="topic in resolvedTopics"
              :key="topic.title"
              type="button"
              class="topic-catalog-btn"
              :aria-pressed="currentTopic.title === topic.title"
              @click="selectTopic(topic)"
            >
              <img :src="topic.cover" :alt="topic.title" loading="lazy" />
              <span>{{ topic.title }}</span>
            </button>
          </div>
          <p class="topic-modal-note">切换主题保留你已输入的描述。</p>
        </div>
      </div>
    </Teleport>
  </main>
</template>

<style scoped>
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}

.plaza-page {
  max-width: 1220px;
  display: flex;
  flex-direction: column;
  gap: 24px;
  padding-top: 24px;
}

.offline {
  align-items: center;
}

/* V2 66% / 34% Soft-Tinted Split Composer */
.compose-hero {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 34%;
  background: var(--wash, #f4eee5);
  border-radius: 24px;
  overflow: hidden;
  min-height: 306px;
  transition: background-color 240ms var(--ease-out);
}

.compose-copy {
  padding: clamp(22px, 2.55vw, 42px);
  z-index: 1;
  align-self: center;
  min-width: 0;
}

.compose-heading-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 18px;
}

.composer-heading {
  margin: 0;
  font-size: clamp(28px, 2.5vw, 42px);
  line-height: 1.25;
  font-weight: 650;
  letter-spacing: -0.028em;
  color: var(--text-primary);
}

.continue-draft-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 5px 11px 5px 6px;
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.78);
  color: var(--text-primary);
  font-size: 13px;
  transition: background-color var(--transition-fast);
}

.continue-draft-chip:hover {
  background: #ffffff;
}

.continue-draft-chip img {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  object-fit: cover;
}

.composer-entry {
  background: #ffffff;
  border-radius: 16px;
  padding: 14px;
  border: 1px solid rgba(25, 25, 25, 0.06);
  box-shadow: 0 10px 32px rgba(72, 48, 30, 0.06);
  display: flex;
  flex-direction: column;
  gap: 10px;
  transition: box-shadow var(--transition-fast);
}

.composer-entry:focus-within {
  box-shadow: 0 0 0 2px rgba(37, 40, 41, 0.22), 0 10px 32px rgba(72, 48, 30, 0.07);
}

.composer-input {
  width: 100%;
  min-height: 66px;
  border: 0;
  background: transparent;
  color: var(--text-primary);
  font-size: 15px;
  line-height: 1.68;
  resize: none;
  padding: 2px 4px;
}

.composer-input::placeholder {
  color: #82838a;
}

.composer-input:focus {
  outline: none;
}

.composer-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.composer-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.idea-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-height: 33px;
  padding: 0 12px;
  border-radius: 999px;
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 560;
  box-shadow: var(--btn-surface-shadow);
  transition:
    background 150ms var(--ease-out),
    border-color 150ms var(--ease-out),
    color 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

.idea-btn:hover {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  color: var(--text-primary);
  box-shadow: var(--btn-surface-shadow-hover);
  transform: translateY(-0.5px);
}

.idea-btn:active {
  transform: translateY(0.5px) scale(0.98);
}

.composer-submit-btn {
  min-height: 38px;
  padding: 0 16px;
  border-radius: 11px;
  font-size: 13.5px;
}

.composer-hint {
  margin-top: 11px;
  padding: 10px 14px;
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.72);
  color: #4b4e54;
  font-size: 13px;
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.composer-hint.warn {
  background: #fff3eb;
  color: var(--tone-warn);
}

.hint-link {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 650;
  text-decoration: underline;
  text-underline-offset: 3px;
}

.topic-switchline {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  margin-top: 15px;
}

.topic-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 6px 12px;
  border-radius: 30px;
  border: 1px solid transparent;
  background: transparent;
  color: #575553;
  font-size: 13px;
  font-weight: 520;
  transition:
    background-color 150ms var(--ease-out),
    border-color 150ms var(--ease-out),
    color 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

.topic-pill:hover {
  background: rgba(255, 255, 255, 0.72);
  border-color: rgba(24, 24, 27, 0.08);
  color: var(--text-primary);
}

.topic-pill[aria-pressed='true'] {
  background: rgba(255, 255, 255, 0.96);
  border-color: rgba(24, 24, 27, 0.09);
  color: var(--text-primary);
  font-weight: 600;
  box-shadow: 0 2px 6px rgba(15, 23, 42, 0.07);
}

/* Right 34% Soft-Blended Reference Art */
.compose-art {
  position: relative;
  isolation: isolate;
  min-height: 100%;
  border-radius: 0 24px 24px 0;
  overflow: hidden;
}

.compose-art img {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
  z-index: -2;
}

.compose-art::before {
  content: '';
  position: absolute;
  inset: 0;
  background: linear-gradient(90deg, var(--wash, #f4eee5), transparent 26%);
  z-index: -1;
}

.art-overlay {
  position: absolute;
  right: 16px;
  bottom: 16px;
  padding: 6px 12px;
  border-radius: 30px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(12px);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 550;
}

/* Slim Resume Row */
.resume-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--border-subtle);
  border-radius: 12px;
  transition: background-color var(--transition-fast);
}

.resume-bar:hover {
  background: #fafafa;
}

.resume-thumb {
  width: 44px;
  height: 44px;
  border-radius: 9px;
  object-fit: cover;
  flex-shrink: 0;
}

.resume-copy {
  flex: 1;
  min-width: 0;
}

.resume-copy strong {
  display: block;
  font-size: 14.5px;
  font-weight: 650;
  color: var(--text-primary);
}

.resume-copy p {
  margin: 2px 0 0;
  font-size: 13px;
  color: var(--text-muted);
}

.resume-go {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
}

/* V2 Gallery Header & Segmented Tabs */
.feed-section {
  display: flex;
  flex-direction: column;
  gap: 18px;
  margin-top: 6px;
}

.feed-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.feed-heading {
  margin: 0;
  font-size: 20px;
  font-weight: 650;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.feed-seg-tabs {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 3px;
  border-radius: 11px;
  background: #f1f1ef;
  border: 1px solid rgba(24, 24, 27, 0.05);
  box-shadow: inset 0 1px 2px rgba(15, 23, 42, 0.045);
}

.seg-tab {
  padding: 7px 14px;
  border: 0;
  border-radius: 8.5px;
  background: transparent;
  color: #60626a;
  font-size: 13px;
  font-weight: 540;
  transition: background-color 150ms var(--ease-out), color 150ms var(--ease-out), box-shadow 150ms var(--ease-out);
}

.seg-tab:hover {
  color: var(--text-primary);
}

.seg-tab[aria-selected='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 620;
  box-shadow:
    0 1px 3px rgba(15, 23, 42, 0.1),
    0 0 0 0.5px rgba(24, 24, 27, 0.06);
}

/* More Topics Modal */
.topic-modal {
  max-width: 500px;
  padding: 22px;
}

.topic-modal-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
}

.topic-modal-head h2 {
  margin: 0;
  font-size: 18px;
}

.topic-modal-close {
  width: 34px;
  height: 34px;
  border: 0;
  border-radius: 10px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
}

.topic-catalog-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px 10px;
}

.topic-catalog-btn {
  border: 1px solid transparent;
  border-radius: 12px;
  padding: 5px;
  background: transparent;
  display: grid;
  gap: 6px;
  text-align: center;
  font-size: 13px;
  font-weight: 550;
  color: var(--text-primary);
  transition: transform var(--transition-fast), border-color var(--transition-fast);
}

.topic-catalog-btn:hover {
  transform: translateY(-2px);
}

.topic-catalog-btn[aria-pressed='true'] {
  border-color: var(--brand-primary);
  background: var(--bg-subtle);
  font-weight: 650;
}

.topic-catalog-btn img {
  width: 100%;
  aspect-ratio: 1;
  border-radius: 9px;
  object-fit: cover;
}

.topic-modal-note {
  margin: 14px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

@media (max-width: 1100px) {
  .compose-hero {
    grid-template-columns: minmax(0, 1fr) 29%;
  }

  .compose-copy {
    padding: 22px;
  }
}

@media (max-width: 730px) {
  .plaza-page {
    padding-top: 14px;
    gap: 18px;
  }

  .compose-hero {
    display: block;
    min-height: 0;
  }

  .compose-art {
    position: absolute;
    inset: 0 0 auto auto;
    width: 44%;
    height: 112px;
    min-height: 0;
    mask-image: linear-gradient(black 36%, transparent);
    -webkit-mask-image: linear-gradient(black 36%, transparent);
  }

  .art-overlay {
    display: none;
  }

  .compose-copy {
    position: relative;
    padding: 20px 14px 16px;
  }

  .composer-heading {
    font-size: 24px;
  }

  .topic-catalog-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .resume-go span {
    display: none;
  }
}
</style>
