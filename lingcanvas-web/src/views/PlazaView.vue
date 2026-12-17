<script setup lang="ts">
import { onBeforeUnmount, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowRight, PhArrowsClockwise, PhCoins, PhLightning } from '@phosphor-icons/vue'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { formatFenToYuan } from '@/utils/format'
import TemplateGallery from '@/components/TemplateGallery.vue'

const catalogStore = useCatalogStore()
const creationStore = useCreationStore()
const router = useRouter()

let clockTimer: number | null = null

onMounted(() => {
  if (catalogStore.applications.length === 0 && !catalogStore.appsLoading) {
    void catalogStore.loadApplications()
  }
  if (catalogStore.rawCampaigns.length === 0 && !catalogStore.campaignsLoading) {
    void catalogStore.loadCampaigns()
  }
  clockTimer = window.setInterval(() => {
    catalogStore.refreshClock()
  }, 15_000)
})

onBeforeUnmount(() => {
  if (clockTimer !== null) window.clearInterval(clockTimer)
})

function openApp(appId: string): void {
  creationStore.selectedAppId = appId
  router.push({ path: '/create', query: { app: appId } })
}
</script>

<template>
  <main class="page-container">
    <section class="plaza-hero">
      <div class="plaza-hero-copy">
        <h1 class="page-title">用一句画面描述，开始安静的图像创作</h1>
        <p class="page-subtitle">
          先选一个工具试写描述，查看本次点数报价后再决定生成。每次生成 768 × 768 PNG 作品，默认私有保存。
        </p>
        <div class="plaza-hero-actions">
          <RouterLink to="/create" class="btn btn-primary">体验创作</RouterLink>
          <RouterLink to="/demo" class="btn btn-secondary">查看技术演示</RouterLink>
        </div>
      </div>
      <div class="plaza-hero-meta">
        <div class="meta-item">
          <PhCoins :size="18" weight="duotone" class="meta-icon" />
          <span>当前演示模型每次 10 点</span>
        </div>
        <RouterLink to="/credits" class="meta-link">
          查看算力套餐
          <PhArrowRight :size="15" />
        </RouterLink>
      </div>
    </section>

    <div v-if="catalogStore.appsError && catalogStore.applications.length === 0" class="notice-banner danger error-bar" role="alert">
      <span>{{ catalogStore.appsError }}</span>
      <button type="button" class="btn btn-secondary btn-sm" @click="catalogStore.loadAllPublicCatalog()">
        <PhArrowsClockwise :size="15" />
        <span>重新加载</span>
      </button>
    </div>

    <section v-else-if="catalogStore.appsLoading && catalogStore.applications.length === 0" class="tools-grid" aria-label="创作工具加载中">
      <article v-for="idx in 2" :key="idx" class="tool-card panel">
        <div class="tool-media">
          <span class="skeleton media-skeleton" />
        </div>
        <div class="tool-content">
          <span class="skeleton title-skeleton" />
          <span class="skeleton desc-skeleton" />
          <span class="skeleton btn-skeleton" />
        </div>
      </article>
    </section>

    <!-- Two large editorial tool cards -->
    <section v-else class="tools-grid" aria-label="创作工具">
      <article v-for="app in catalogStore.applications" :key="app.appId" class="tool-card panel">
        <div class="tool-media">
          <img
            v-if="app.coverUrl"
            :src="app.coverUrl"
            :alt="`${app.title}示例图`"
            class="tool-image"
          />
          <div v-else class="tool-image-placeholder">示例画面</div>
          <span class="sample-pill">示例图</span>
        </div>

        <div class="tool-content">
          <div class="tool-header">
            <h2 class="tool-title">{{ app.title }}</h2>
            <span class="tool-spec tabular-nums">768 × 768 · 10 点/次</span>
          </div>
          <p class="tool-desc">{{ app.description }}</p>

          <div class="example-block">
            <div class="example-label">示例描述</div>
            <p class="example-text">「{{ app.examplePrompt }}」</p>
          </div>

          <div class="tool-actions">
            <button type="button" class="btn btn-primary btn-lg tool-cta" @click="openApp(app.appId)">
              <span>用这个工具</span>
              <PhArrowRight :size="16" weight="bold" />
            </button>
          </div>
        </div>
      </article>
    </section>

    <TemplateGallery compact />

    <!-- Optional campaign entry: collapsed completely (including margin) when no active campaign -->
    <section
      v-if="catalogStore.featuredCampaign"
      class="campaign-strip panel"
      aria-label="限时算力活动"
    >
      <div class="campaign-strip-left">
        <span class="status-badge info">
          <PhLightning :size="14" weight="fill" />
          限时算力活动进行中
        </span>
        <div class="campaign-strip-text">
          <strong>{{ catalogStore.featuredCampaign.title }}</strong>
          <span class="campaign-strip-price tabular-nums">
            活动价 {{ formatFenToYuan(catalogStore.featuredCampaign.priceFen) }}
          </span>
          <span
            v-if="catalogStore.featuredCampaign.originalPriceFen !== null"
            class="campaign-strip-origin tabular-nums"
          >
            原价 {{ formatFenToYuan(catalogStore.featuredCampaign.originalPriceFen) }}
          </span>
          <span class="campaign-strip-rem tabular-nums">
            当前剩余 {{ catalogStore.featuredCampaign.available }} 份
          </span>
        </div>
      </div>
      <RouterLink to="/credits?tab=campaigns" class="btn btn-secondary">
        前往算力中心查看
        <PhArrowRight :size="15" />
      </RouterLink>
    </section>
  </main>
</template>

<style scoped>
.plaza-hero {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--space-6);
  padding-bottom: var(--space-6);
  margin-bottom: var(--space-6);
  border-bottom: 1px solid var(--border-subtle);
}

.plaza-hero-meta {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  flex-shrink: 0;
  font-size: 14px;
  color: var(--text-secondary);
}

.plaza-hero-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-top: var(--space-4);
}

.meta-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.meta-icon {
  color: var(--brand-primary);
}

.meta-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--brand-primary);
  font-weight: 500;
}

.meta-link:hover {
  text-decoration: underline;
}

.error-bar {
  align-items: center;
}

.tools-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-6);
}

.tool-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  transition: border-color var(--transition-base), box-shadow var(--transition-base);
}

.tool-card:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-card-hover);
}

.tool-media {
  position: relative;
  aspect-ratio: 16 / 10;
  background: var(--bg-muted);
  overflow: hidden;
  border-bottom: 1px solid var(--border-subtle);
}

.media-skeleton {
  width: 100%;
  height: 100%;
  border-radius: 0;
}

.title-skeleton {
  width: 45%;
  height: 24px;
}

.desc-skeleton {
  width: 85%;
  height: 18px;
  margin-top: 12px;
}

.btn-skeleton {
  width: 100%;
  height: 48px;
  margin-top: 32px;
}

.tool-image {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.tool-image-placeholder {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--text-muted);
  font-size: 14px;
}

.sample-pill {
  position: absolute;
  top: 12px;
  left: 12px;
  padding: 4px 10px;
  border-radius: var(--radius-pill);
  background: rgba(24, 32, 43, 0.72);
  color: #FFFFFF;
  font-size: 12px;
  font-weight: 500;
}

.tool-content {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  flex: 1;
}

.tool-header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
}

.tool-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: var(--text-primary);
}

.tool-spec {
  font-size: 13px;
  color: var(--text-muted);
  white-space: nowrap;
}

.tool-desc {
  margin: 8px 0 0;
  font-size: 14px;
  color: var(--text-secondary);
}

.example-block {
  margin-top: var(--space-5);
  padding-top: var(--space-4);
  border-top: 1px solid var(--border-subtle);
  flex: 1;
}

.example-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-muted);
  margin-bottom: 6px;
}

.example-text {
  margin: 0;
  font-size: 14px;
  color: var(--text-primary);
  line-height: 1.65;
}

.tool-actions {
  margin-top: var(--space-5);
}

.tool-cta {
  width: 100%;
}

.campaign-strip {
  margin-top: var(--space-6);
  padding: 18px 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
}

.campaign-strip-left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.campaign-strip-text {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 10px;
  font-size: 14px;
}

.campaign-strip-price {
  color: var(--brand-primary);
  font-weight: 600;
  font-size: 16px;
}

.campaign-strip-origin {
  color: var(--text-muted);
  text-decoration: line-through;
  font-size: 13px;
}

.campaign-strip-rem {
  color: var(--text-secondary);
  font-size: 13px;
}

@media (max-width: 900px) {
  .plaza-hero {
    flex-direction: column;
    align-items: flex-start;
  }

  .tools-grid {
    grid-template-columns: 1fr;
  }

  .campaign-strip {
    flex-direction: column;
    align-items: flex-start;
  }
}
</style>
