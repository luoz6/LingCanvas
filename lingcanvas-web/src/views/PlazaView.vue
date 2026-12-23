<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowUp,
  PhSparkle
} from '@phosphor-icons/vue'
import CampaignTicket from '@/components/CampaignTicket.vue'
import CommunityGrid from '@/components/CommunityGrid.vue'
import InspirationGallery from '@/components/InspirationGallery.vue'
import { fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'

interface ScenarioPreset {
  id: string
  label: string
  prompt: string
  templateId: string
  appId: string
}

const scenarios: ScenarioPreset[] = [
  {
    id: 'product',
    label: '商品场景',
    prompt: '一只哑光白瓷咖啡杯放在晨光微水泥桌面上，窗边自然光洒下温柔叶影。',
    templateId: '1001',
    appId: '102'
  },
  {
    id: 'landscape',
    label: '风景壁纸',
    prompt: '群山环抱的湖面上，一艘小白帆驶入银河倒影，远处有微弱的灯火。',
    templateId: '1002',
    appId: '101'
  },
  {
    id: 'illustration',
    label: '灵感插画',
    prompt: '山间的晨光穿过薄雾，远处层叠松林，近处有一座红色尖顶木屋，透明水彩质感。',
    templateId: '1003',
    appId: '101'
  },
  {
    id: 'portrait',
    label: '人像写真',
    prompt: '海边晴日微风中的清新半身肖像，自然柔光，胶片细腻质感。',
    templateId: '1004',
    appId: '101'
  },
  {
    id: 'interior',
    label: '室内设计',
    prompt: '北欧原木奶油风客厅，亚麻沙发与大落地窗，清晨阳光铺满地面。',
    templateId: '1005',
    appId: '102'
  }
]

const router = useRouter()
const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const creationStore = useCreationStore()

const scenarioIndex = ref(0)
const draftText = ref('')
const creationMode = ref<'multi' | 'single'>('multi')
const activeFeedTab = ref<'inspiration' | 'community'>('inspiration')
const featuredWorks = ref<CommunityCard[]>([])
let request: AbortController | undefined

const currentScenario = computed(() => scenarios[scenarioIndex.value])
const latestTask = computed(() => (authStore.isLoggedIn ? creationStore.tasks[0] ?? null : null))
const continueTarget = computed(() => {
  if (!latestTask.value) return null
  if (latestTask.value.batchId) {
    return {
      to: `/batches/${encodeURIComponent(latestTask.value.batchId)}`,
      label: '继续最近批次'
    }
  }
  return {
    to: '/library',
    label: '查看最近任务'
  }
})

const quickToolCards = computed(() => {
  const apiApps = catalogStore.tools.slice(0, 2).map((app) => ({
    key: `app-${app.appId}`,
    to: { path: '/create', query: { app: app.appId } },
    title: app.title,
    subtitle: app.description,
    cover: app.coverUrl || '/samples/styles-jpg/watercolor.jpg'
  }))

  return [
    {
      key: 'templates',
      to: '/templates',
      title: '多风格模板',
      subtitle: '同一主题对比多种画风',
      cover: '/samples/styles-jpg/wabi.jpg'
    },
    ...(apiApps.length
      ? apiApps
      : [
          {
            key: 'illustration',
            to: '/create?app=101',
            title: '灵感插画',
            subtitle: '一句话生成手绘插画',
            cover: '/samples/styles-jpg/watercolor.jpg'
          },
          {
            key: 'product',
            to: '/create?app=102',
            title: '商品场景',
            subtitle: '为商品构思展示光影',
            cover: '/samples/styles-jpg/daylight.jpg'
          }
        ]),
    {
      key: 'credits',
      to: '/credits',
      title: '算力中心',
      subtitle: '余额、特惠与冻结明细',
      cover: '/samples/styles-jpg/minimal.jpg'
    }
  ]
})

function selectScenario(idx: number): void {
  scenarioIndex.value = idx
  draftText.value = scenarios[idx].prompt
}

function shuffleIdea(): void {
  scenarioIndex.value = (scenarioIndex.value + 1) % scenarios.length
  draftText.value = currentScenario.value.prompt
}

function enterWorkbench(): void {
  const prompt = draftText.value.trim() || currentScenario.value.prompt
  if (creationMode.value === 'single') {
    creationStore.selectedAppId = currentScenario.value.appId
    creationStore.promptDraft = prompt
    creationStore.referenceId = undefined
    creationStore.activeTaskId = null
    void router.push('/create')
    return
  }
  void router.push({
    path: '/create',
    query: { templateId: currentScenario.value.templateId, draft: prompt }
  })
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

onMounted(() => {
  void loadFeaturedWorks()
})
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

    <!-- Screen 02: Clean Lovart-style Centered Prompt Composer -->
    <section class="plaza-composer-section" aria-label="快速灵感创作">
      <h1 class="composer-heading">此刻，想画什么？</h1>

      <form class="composer-card" @submit.prevent="enterWorkbench">
        <label for="plaza-prompt" class="sr-only">输入画面描述</label>
        <textarea
          id="plaza-prompt"
          v-model="draftText"
          rows="2"
          maxlength="1500"
          class="composer-input"
          :placeholder="currentScenario.prompt"
        />
        <div class="composer-toolbar">
          <div class="composer-left">
            <label for="plaza-mode" class="sr-only">创作方式</label>
            <select id="plaza-mode" v-model="creationMode" class="mode-select">
              <option value="multi">多风格创作</option>
              <option value="single">单图创作</option>
            </select>
            <button
              type="button"
              class="idea-btn"
              title="填入随机灵感"
              aria-label="填入随机灵感"
              @click="shuffleIdea"
            >
              <PhSparkle :size="15" />
              <span>换个灵感</span>
            </button>
          </div>

          <button
            type="submit"
            class="composer-submit"
            aria-label="进入创作画布"
            title="进入创作画布"
          >
            <PhArrowUp :size="18" weight="bold" aria-hidden="true" />
          </button>
        </div>
      </form>

      <div class="scenario-chips" role="group" aria-label="快捷场景预设">
        <button
          v-for="(item, idx) in scenarios"
          :key="item.id"
          type="button"
          class="scenario-chip"
          :class="{ active: scenarioIndex === idx && draftText === item.prompt }"
          @click="selectScenario(idx)"
        >
          {{ item.label }}
        </button>
      </div>
    </section>

    <!-- Compact Charcoal Live Campaign Strip -->
    <CampaignTicket
      v-if="catalogStore.featuredCampaign"
      class="plaza-deal"
      compact
      :offer="catalogStore.featuredCampaign"
    />

    <!-- Quick Creation Visual Cards (Lovart 4-card row) -->
    <section class="tools-section" aria-label="快速创作入口">
      <div class="strip-head">
        <h2 class="section-title">快速创作</h2>
        <RouterLink v-if="continueTarget" :to="continueTarget.to" class="continue-link">
          {{ continueTarget.label }}
          <PhArrowRight :size="14" />
        </RouterLink>
      </div>

      <nav class="tools-grid" aria-label="创作工具">
        <RouterLink
          v-for="card in quickToolCards"
          :key="card.key"
          :to="card.to"
          class="tool-card"
        >
          <div class="tool-thumb">
            <img :src="card.cover" alt="" loading="lazy" />
          </div>
          <div class="tool-caption">
            <strong>{{ card.title }}</strong>
            <small>{{ card.subtitle }}</small>
          </div>
        </RouterLink>
      </nav>
    </section>

    <!-- Cosmos-style Clean Tabbed Inspiration & Community Gallery -->
    <section class="feed-section" aria-label="探索灵感与社区新作">
      <div class="feed-bar">
        <div class="feed-tabs" role="tablist" aria-label="浏览视图">
          <button
            type="button"
            role="tab"
            class="feed-tab"
            :class="{ active: activeFeedTab === 'inspiration' }"
            :aria-selected="activeFeedTab === 'inspiration'"
            @click="activeFeedTab = 'inspiration'"
          >
            探索灵感
          </button>
          <button
            v-if="featuredWorks.length"
            type="button"
            role="tab"
            class="feed-tab"
            :class="{ active: activeFeedTab === 'community' }"
            :aria-selected="activeFeedTab === 'community'"
            @click="activeFeedTab = 'community'"
          >
            社区新作
          </button>
          <RouterLink to="/space?tab=favorites" class="feed-tab link-tab">
            我的收藏
          </RouterLink>
        </div>

        <RouterLink
          :to="activeFeedTab === 'community' ? '/explore?sort=hot' : '/explore?tab=inspiration'"
          class="continue-link"
        >
          {{ activeFeedTab === 'community' ? '进入灵感社区' : '浏览全部图库' }}
          <PhArrowRight :size="14" />
        </RouterLink>
      </div>

      <template v-if="activeFeedTab === 'community' && featuredWorks.length">
        <CommunityGrid :items="featuredWorks" @change="updateLikeCount" />
      </template>

      <template v-else>
        <InspirationGallery compact hide-heading />
      </template>
    </section>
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
  display: flex;
  flex-direction: column;
  gap: 32px;
  padding-top: clamp(28px, 4.4vh, 48px);
}

.offline {
  align-items: center;
}

/* Lovart-style Pure White Centered Composer */
.plaza-composer-section {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 18px;
  padding: 4px 0 6px;
}

.composer-heading {
  margin: 0;
  font-size: clamp(26px, 2.8vw, 34px);
  font-weight: 700;
  letter-spacing: -0.025em;
  color: var(--text-primary);
  text-align: center;
}

.composer-card {
  width: min(720px, 100%);
  padding: 16px 18px 14px;
  border-radius: 18px;
  background: #ffffff;
  border: 1px solid var(--border-default);
  box-shadow: 0 8px 28px rgba(24, 24, 27, 0.05), 0 1px 2px rgba(24, 24, 27, 0.04);
  display: flex;
  flex-direction: column;
  gap: 12px;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.composer-card:focus-within {
  border-color: var(--border-strong);
  box-shadow: 0 12px 32px rgba(24, 24, 27, 0.08), 0 0 0 3px rgba(24, 24, 27, 0.05);
}

.composer-input {
  width: 100%;
  border: 0;
  background: transparent;
  color: var(--text-primary);
  font-size: 14.5px;
  line-height: 1.65;
  resize: none;
  padding: 2px 0;
}

.composer-input::placeholder {
  color: var(--text-muted);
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

.mode-select {
  height: 34px;
  padding: 0 12px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.idea-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 34px;
  padding: 0 12px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.idea-btn:hover {
  background: var(--bg-muted);
  color: var(--text-primary);
}

.composer-submit {
  width: 36px;
  height: 36px;
  border-radius: 50%;
  border: 0;
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  display: inline-grid;
  place-items: center;
  flex-shrink: 0;
  transition: background-color var(--transition-fast), transform var(--transition-fast);
}

.composer-submit:hover {
  background: var(--brand-hover);
}

.composer-submit:active {
  transform: scale(0.95);
}

.scenario-chips {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  flex-wrap: wrap;
}

.scenario-chip {
  height: 32px;
  padding: 0 14px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), border-color var(--transition-fast), color var(--transition-fast);
}

.scenario-chip:hover {
  background: var(--bg-subtle);
  color: var(--text-primary);
}

.scenario-chip.active {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: var(--brand-on-primary);
}

.plaza-deal {
  margin-bottom: -8px;
}

/* Quick Creation 4-Card Row */
.tools-section {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.strip-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.continue-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
  transition: color var(--transition-fast);
}

.continue-link:hover {
  color: var(--text-primary);
}

.tools-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
}

.tool-card {
  display: flex;
  flex-direction: column;
  gap: 9px;
  text-align: left;
  transition: transform var(--transition-fast);
}

.tool-card:hover {
  transform: translateY(-2px);
}

.tool-thumb {
  width: 100%;
  aspect-ratio: 16 / 9.2;
  border-radius: 14px;
  overflow: hidden;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
}

.tool-thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.tool-caption {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 0 2px;
}

.tool-caption strong {
  font-size: 14px;
  font-weight: 650;
  color: var(--text-primary);
}

.tool-caption small {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.4;
}

/* Feed Tabs & Gallery */
.feed-section {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.feed-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  border-bottom: 1px solid var(--border-subtle);
}

.feed-tabs {
  display: flex;
  align-items: center;
  gap: 22px;
}

.feed-tab {
  padding: 0 2px 11px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--text-muted);
  font-size: 14.5px;
  font-weight: 550;
  transition: color var(--transition-fast), border-color var(--transition-fast);
}

.feed-tab:hover {
  color: var(--text-primary);
}

.feed-tab.active {
  color: var(--text-primary);
  font-weight: 700;
  border-bottom-color: var(--text-primary);
}

.reference-disclaimer {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
}

@media (max-width: 960px) {
  .tools-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 600px) {
  .plaza-page {
    gap: 24px;
    padding-top: 20px;
  }

  .composer-card {
    padding: 14px;
  }

  .tools-grid {
    gap: 12px;
  }

  .feed-bar {
    flex-wrap: wrap;
    padding-bottom: 6px;
  }
}
</style>
