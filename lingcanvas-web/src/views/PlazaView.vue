<script setup lang="ts">
import { PhCaretRight, PhMagicWand, PhLightning } from '@phosphor-icons/vue'
import CampaignTicket from '@/components/CampaignTicket.vue'
import { useCatalogStore } from '@/stores/catalog'
import InspirationGallery from '@/components/InspirationGallery.vue'

const catalogStore = useCatalogStore()
</script>

<template>
  <main class="page-container plaza">
    <section class="hero">
      <h1>把灵感画出来</h1>
      <p>写下画面，试试同一主题的不同画风。</p>
      <div class="actions">
        <RouterLink to="/create" class="btn start"><PhMagicWand :size="19" weight="bold" />开始创作</RouterLink>
        <RouterLink to="/templates" class="btn community">多风格创作</RouterLink>
      </div>
    </section>

    <CampaignTicket v-if="catalogStore.featuredCampaign" class="plaza-deal" compact :offer="catalogStore.featuredCampaign" />
    <nav class="tools" aria-label="创作工具">
      <RouterLink v-for="app in catalogStore.tools" :key="app.appId"
        :to="{ path: '/create', query: { app: app.appId } }">
        <img v-if="app.coverUrl" :src="app.coverUrl" alt="" />
        <span><strong>{{ app.title }}</strong><small>{{ app.description }}</small></span>
        <PhCaretRight :size="18" />
      </RouterLink>
      <RouterLink to="/credits">
        <span class="layers"><PhLightning :size="30" weight="duotone" /></span>
        <span><strong>算力中心</strong><small>购买算力，查看余额与流水</small></span>
        <PhCaretRight :size="18" />
      </RouterLink>
    </nav>

    <div v-if="catalogStore.appsError" class="offline" role="status">
      当前可浏览图库、编辑草稿，联网后再生成。
      <button class="btn btn-sm btn-ghost" @click="catalogStore.loadAllPublicCatalog()">重新连接</button>
    </div>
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
@media(max-width:370px) {
  .hero { padding:20px 15px; }
  .actions { gap:8px; }
  .actions a { padding:0 11px; }
  .tools strong { font-size:13px; }
}
.plaza-deal { margin:16px 0 0; }
.plaza-deal + .tools { margin-top:16px; }
.offline { display:flex; align-items:center; justify-content:space-between; color:var(--text-secondary); font-size:13px; margin:-12px 0 12px; }
.offline button { color:var(--brand-primary); flex-shrink:0; }
</style>
