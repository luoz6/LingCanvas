<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { PhImages, PhHeart, PhBookmarkSimple, PhCompass, PhMagicWand, PhArrowLeft } from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { requestJson } from '@/api/http'
import type { CommunityCard } from '@/api/community'
import CommunityGrid from '@/components/CommunityGrid.vue'
import InspirationGallery from '@/components/InspirationGallery.vue'
import LibraryView from './LibraryView.vue'
import FavoritesView from './FavoritesView.vue'

const route = useRoute()
const auth = useAuthStore()
const tabs = [
  { key: 'works', icon: PhImages, title: '我的作品' },
  { key: 'favorites', icon: PhBookmarkSimple, title: '收藏' },
  { key: 'likes', icon: PhHeart, title: '喜欢' }
]
const active = computed(() => tabs.find(tab => tab.key === route.query.tab)?.key ?? 'works')
const picking = computed(() => active.value === 'works' && route.query.publish === '1')
const posts = ref<CommunityCard[]>([])
const cursor = ref<string>()
const busy = ref(false)
const error = ref(false)
let request: AbortController | undefined

async function load() {
  const current = request = new AbortController()
  busy.value = true
  error.value = false
  try {
    const suffix = cursor.value ? '?cursor=' + encodeURIComponent(cursor.value) : ''
    const page = await requestJson<{ items: CommunityCard[]; nextCursor?: string }>(
      '/api/community/likes' + suffix, { auth: true, signal: current.signal })
    if (current.signal.aborted) return
    posts.value.push(...page.items)
    cursor.value = page.nextCursor
  } catch {
    if (!current.signal.aborted) error.value = true
  } finally {
    if (!current.signal.aborted) busy.value = false
  }
}

watch([active, () => auth.session], () => {
  request?.abort()
  posts.value = []
  cursor.value = undefined
  error.value = busy.value = false
  if (auth.isLoggedIn && active.value === 'likes') void load()
}, { immediate: true, flush: 'sync' })
onScopeDispose(() => request?.abort())

function remove(id: string) {
  posts.value = posts.value.filter(item => item.postId !== id)
}
</script>

<template>
  <main class="page-container">
    <header v-if="picking" class="picker-header">
      <RouterLink to="/explore"><PhArrowLeft :size="16" />返回灵感社区</RouterLink>
      <h1 class="page-title">选择要发布的作品</h1>
      <p class="page-subtitle">从你在灵绘生成的图片中选一张，填写标题并预览。选中图片不会自动公开。</p>
    </header>
    <header v-else class="space-header">
      <div>
        <h1 class="page-title">个人空间</h1>
        <p class="page-subtitle">{{ auth.session?.maskedLabel ?? '访客模式' }} · {{ auth.isLoggedIn ? '管理你的作品与灵感' : '登录后可查看账号作品与互动' }}</p>
      </div>
      <RouterLink v-if="active === 'works'" to="/create" class="btn btn-primary"><PhMagicWand :size="18" />开始创作</RouterLink>
      <RouterLink v-else to="/explore?tab=inspiration" class="btn btn-primary"><PhCompass :size="18" />浏览图库</RouterLink>
    </header>
    <nav v-if="!picking" aria-label="个人空间">
      <RouterLink v-for="tab in tabs" :key="tab.key" :to="{ path: '/space', query: { tab: tab.key } }"
        :class="{ chosen: active === tab.key }" :aria-current="active === tab.key ? 'page' : undefined">
        <component :is="tab.icon" :size="19" :weight="active === tab.key ? 'fill' : 'regular'" />{{ tab.title }}
      </RouterLink>
    </nav>
    <div :key="active" class="space-panel">
      <LibraryView v-if="active === 'works'" works-only :picking="picking" />
      <FavoritesView v-else-if="active === 'favorites'" />
      <section v-else>
        <h2 class="section-title">喜欢的参考图</h2>
        <p class="hint">{{ auth.isLoggedIn ? '与当前账号同步。' : '保存在当前浏览器，登录后显示账号的喜欢。' }}</p>
        <InspirationGallery liked-only />
        <template v-if="auth.isLoggedIn">
          <h2 class="section-title community">喜欢的社区作品</h2>
          <CommunityGrid v-if="posts.length" :items="posts" liked-only @change="remove" />
          <p v-if="busy" role="status">正在同步…</p>
          <p v-else-if="error" role="alert">暂时无法读取喜欢的作品。</p>
          <p v-else-if="!posts.length && !cursor" class="hint">还没有喜欢的公开作品。</p>
          <button v-if="!busy && (cursor || error)" class="btn btn-secondary" @click="load">{{ error ? '重试' : '加载更多' }}</button>
        </template>
      </section>
    </div>
  </main>
</template>

<style scoped>
.picker-header { margin-bottom: 24px; }
.picker-header a { display: inline-flex; align-items: center; gap: 6px; margin-bottom: 14px; color: var(--text-secondary); font-size: 14px; }
.picker-header a:hover { color: var(--brand-primary); }
.space-header, nav, nav a { display: flex; align-items: center; gap: 8px; }
.space-header { justify-content: space-between; margin-bottom: 22px; }
nav { padding: 5px; border-radius: 14px; width: fit-content; background: var(--bg-subtle); border: 1px solid var(--border-subtle); gap: 3px; margin-bottom: 26px; }
nav a { white-space: nowrap; color: var(--text-secondary); justify-content: center; padding: 0 22px; height: 42px;
  font-weight: 600; border-radius: 10px; transition: color .2s, background .2s; }
nav a:hover { color: var(--brand-primary); }
nav a.chosen { color: var(--brand-primary); background: var(--bg-surface); box-shadow: var(--shadow-subtle); }
nav a:last-child.chosen svg { color: var(--tone-danger-text); }
.hint { font-size: 14px; color: var(--text-secondary); margin: 6px 0 16px; }
.community { margin-top: 28px; }
@media (prefers-reduced-motion: no-preference) { .space-panel { animation: modal-up .24s var(--ease-out); } }
@media (max-width: 700px) {
  nav { width: 100%; margin-bottom: 20px; }
  nav a { padding: 0; flex: 1; font-size: 14px; gap: 5px; }
  .space-header .page-subtitle { display: none; }
  .space-header { margin-bottom: 14px; }
}
</style>
