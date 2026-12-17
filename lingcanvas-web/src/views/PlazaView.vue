<script setup lang="ts">
import { onBeforeUnmount, onMounted } from 'vue'
import { PhArrowRight, PhArrowsClockwise, PhCaretRight, PhMagicWand, PhStack, PhLightning } from '@phosphor-icons/vue'
import { useCatalogStore } from '@/stores/catalog'
import { formatFenToYuan } from '@/utils/format'
import InspirationGallery from '@/components/InspirationGallery.vue'

const catalogStore = useCatalogStore()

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

</script>

<template>
  <main class="page-container plaza">
    <section class="hero">
      <h1>把灵感画出来</h1>
      <p>用文字创作插画与商品影像。</p>
      <div class="actions">
        <RouterLink to="/create" class="btn start"><PhMagicWand :size="19" weight="bold" />开始创作</RouterLink>
        <RouterLink to="/explore" class="btn community">灵感社区</RouterLink>
      </div>
    </section>

    <div v-if="catalogStore.appsError && !catalogStore.applications.length" class="notice-banner warning" role="alert">
      <span>{{ catalogStore.appsError }}</span>
      <button type="button" class="btn btn-secondary btn-sm" @click="catalogStore.loadAllPublicCatalog()">
        <PhArrowsClockwise :size="16" />重新加载
      </button>
    </div>
    <nav v-else class="tools" aria-label="创作工具">
      <RouterLink v-for="app in catalogStore.applications" :key="app.appId"
        :to="{ path: '/create', query: { app: app.appId } }">
        <img v-if="app.coverUrl" :src="app.coverUrl" alt="" />
        <span><strong>{{ app.title }}</strong><small>{{ app.description }}</small></span>
        <PhCaretRight :size="18" />
      </RouterLink>
      <RouterLink to="/templates">
        <span class="layers"><PhStack :size="30" weight="duotone" /></span>
        <span><strong>多风格模板</strong><small>同一主题，批量探索不同画风</small></span>
        <PhCaretRight :size="18" />
      </RouterLink>
    </nav>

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

    <InspirationGallery compact />
  </main>
</template>

<style scoped>
.plaza { padding-top: 24px; }
.hero {
  background: #29265f url('/inspiration/twilight.jpg') center / 100% 100% no-repeat;
  color: #fff;
  border-radius: 22px;
  min-height: clamp(270px,24vw,310px);
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  justify-content: center;
  padding: 32px 5%;
}
.hero h1 { font-size: clamp(36px,3.8vw,52px); font-weight: 700; line-height: 1.24; margin: 0; letter-spacing: .01em; }
.hero p { font-size: clamp(15px,1.35vw,18px); color: #eeedff; margin: 13px 0 29px; }
.actions { display: flex; gap: 12px; }
.actions a { font-size: 15px; border-radius: 12px; padding: 0 22px; min-height: 46px; }
.start { background: white; color: #35297e; font-weight: 600; }
.start:hover { background: #e6e3ff; }
.community { border-color: #ffffff66; background: #ffffff0f; }
.community:hover { background: #ffffff2a; }
.hero :focus-visible { outline-color: white; }
.tools { display: grid; grid-template-columns: repeat(auto-fit,minmax(240px,1fr)); gap: 16px; margin: 20px 0 32px; }
.tools a { display: flex; align-items: center; gap: 15px; padding: 14px; border-radius: 16px; background: white; border: 1px solid var(--border-subtle); }
.tools a:hover { border-color: var(--brand-soft-border); color: var(--brand-primary); box-shadow: var(--shadow-card-hover); }
.tools img, .layers { width: 60px; height: 60px; border-radius: 12px; flex: none; object-fit: cover; }
.layers { background: #edeaff; color: var(--brand-primary); display: grid; place-items: center; }
.tools strong { font-size: 16px; }
.tools small { display: block; color: var(--text-secondary); font-size: 13px; }
.tools a > svg { margin-left: auto; color: var(--text-muted); flex-shrink: 0; }
.notice-banner, .campaign-strip { margin-block: 20px; }
@media (max-width: 930px) {
  .hero { background-size: cover; background-position: 64% center; }
  .tools { grid-template-columns: repeat(3,minmax(0,1fr)); gap: 10px; }
  .tools small, .tools a > svg { display: none; }
  .tools a { justify-content: center; padding: 12px 4px; gap: 8px; }
  .tools img, .layers { width: 44px; height: 44px; }
}
@media (max-width: 580px) {
  .plaza { padding-top: 14px; }
  .hero {
    min-height: 288px; justify-content: start; padding: 24px; border-radius: 17px;
    background-image: linear-gradient(#242357 0%, #27265f 35%, #29265f00 65%), url('/inspiration/twilight.jpg');
    background-size: cover, auto 65%; background-position: center, 91% bottom;
  }
  .hero h1 { font-size: 31px; }
  .hero p { margin: 6px 0 14px; font-size: 14px; }
  .actions a { font-size: 14px; min-height: 40px; padding: 0 14px; border-radius: 10px; }
  .community { background-color: #302d6aba; }
  .tools { margin: 14px 0 22px; gap: 8px; }
  .tools a { flex-direction: column; border-radius: 12px; }
  .tools strong { font-size: 14px; }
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
  .campaign-strip { flex-direction: column; align-items: flex-start; }
}
</style>
