<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { communityTags, fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { ApiError } from '@/api/http'
import InspirationGallery from '@/components/InspirationGallery.vue'
import { PhMagicWand, PhFire, PhClock, PhImages, PhBookmarkSimple } from '@phosphor-icons/vue'
import CommunityThumbnail from '@/components/CommunityThumbnail.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'

const route = useRoute()
const router = useRouter()
const inspiration = computed(() => route.query.tab === 'inspiration')
const items = ref<CommunityCard[]>([])
const next = ref<string>()
const loading = ref(false)
const error = ref('')
const rankNotice = ref('')
const hot = computed(() => !inspiration.value && route.query.sort === 'hot')
const dataSort = ref<'new' | 'hot'>('new')
let request: AbortController | undefined

function textQuery(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

function filter(name: 'category' | 'tag', event: Event): void {
  void router.replace({ query: { ...route.query, [name]: (event.target as HTMLSelectElement).value || undefined } })
}

async function load(append = false, notice = ''): Promise<void> {
  request?.abort()
  if (route.name !== 'explore' || inspiration.value) return
  const current = new AbortController()
  request = current
  loading.value = true
  error.value = ''
  const sort = append ? dataSort.value : textQuery(route.query.sort) === 'hot' ? 'hot' : 'new'
  if (!append) {
    items.value = []
    next.value = undefined
    rankNotice.value = notice
    dataSort.value = sort
  }
  try {
    const page = await fetchCommunityPosts(textQuery(route.query.category),textQuery(route.query.tag),
      append ? next.value : undefined,current.signal,sort)
    if (current.signal.aborted) return
    if (page.fallback) {
      items.value = []
      rankNotice.value = '热门榜暂时不可用，以下为最新作品。'
    }
    dataSort.value = page.sort ?? sort
    const known = new Set(items.value.map(item => item.postId))
    items.value.push(...page.items.filter(item => !known.has(item.postId)))
    next.value = page.nextCursor ?? undefined
  } catch (failure) {
    if (current.signal.aborted) return
    if (append && failure instanceof ApiError && ['INVALID_CURSOR','RANK_EXPIRED'].includes(failure.code)) {
      await load(false,failure.code === 'RANK_EXPIRED' ? '热门榜已更新，已回到第一页。' : '')
      return
    }
    error.value = formatApiErrorMessage(failure,'作品暂时无法载入，请重试。')
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

function changeSort(sort: 'new' | 'hot'): void {
  const value = sort === 'hot' ? 'hot' : undefined
  if (inspiration.value) void router.push({ path: '/explore', query: { ...route.query, tab: undefined, sort: value } })
  else if (route.query.sort === value) void load()
  else void router.replace({ query: { ...route.query, sort: value } })
}

watch(() => [inspiration.value, route.query.category, route.query.tag, route.query.sort], () => void load(), { immediate: true })
onScopeDispose(() => request?.abort())
</script>

<template>
  <main class="page-container explore">
    <header class="explore-header">
      <div>
        <h1 class="page-title">灵感社区</h1>
        <p class="page-subtitle">发现喜欢的作品，收藏下一次创作的灵感。</p>
      </div>
      <div class="actions">
        <RouterLink class="btn btn-secondary" to="/favorites"><PhBookmarkSimple :size="18" />我的收藏</RouterLink>
        <RouterLink class="btn btn-primary" to="/create"><PhMagicWand :size="18" />开始创作</RouterLink>
      </div>
    </header>
    <div class="toolbar">
      <nav class="tabs" aria-label="浏览作品">
        <button type="button" :aria-pressed="!hot && !inspiration" @click="changeSort('new')"><PhClock :size="18" />最新</button>
        <button type="button" :aria-pressed="hot" @click="changeSort('hot')"><PhFire :size="18" :weight="hot ? 'fill' : 'regular'" />热门</button>
        <RouterLink :to="{ path: '/explore', query: { ...route.query, tab: 'inspiration' } }"
          :aria-current="inspiration ? 'page' : undefined"><PhImages :size="18" />灵感图库</RouterLink>
      </nav>
      <div v-if="!inspiration" class="filters" aria-label="筛选作品">
        <label>分类
          <select :value="textQuery(route.query.category)" @change="filter('category',$event)">
            <option value="">全部分类</option><option value="ILLUSTRATION">插画</option><option value="PRODUCT">商品</option>
          </select>
        </label>
        <label>标签
          <select :value="textQuery(route.query.tag)" @change="filter('tag',$event)">
            <option value="">全部标签</option>
            <option v-for="tag in communityTags" :key="tag.key" :value="tag.key">{{ tag.label }}</option>
          </select>
        </label>
      </div>
    </div>
    <template v-if="!inspiration">
      <p v-if="rankNotice" class="notice-banner warning" role="status">
        {{ rankNotice }} <button v-if="hot" type="button" class="btn btn-secondary btn-sm" @click="load()">重试热门榜</button>
      </p>
      <p v-else-if="hot && !loading && !error" class="rank-info">按近 7 天的点赞和收藏排序，每 30 秒更新一次。</p>
      <p v-if="loading && !items.length" class="browse-status" role="status">正在加载作品…</p>
      <div v-else-if="!error && !items.length" class="empty" role="status">
        <template v-if="route.query.category || route.query.tag">
          没有符合筛选条件的作品。<RouterLink :to="hot ? '/explore?sort=hot' : '/explore'">清除筛选</RouterLink>
        </template>
        <template v-else-if="hot && !rankNotice">暂无上榜作品，先看看夜色主题的参考图。</template>
        <template v-else>这里还没有公开作品，欢迎发布第一幅作品。</template>
      </div>
      <ul v-if="items.length" class="gallery-grid">
        <li v-for="(post,index) in items" :key="post.postId" class="gallery-card">
          <CommunityThumbnail :src="post.thumbUrl" :title="post.title" :width="post.width"
            :height="post.height" :eager="index < 4" />
          <div class="gallery-caption">
            <RouterLink :to="{ name: 'explore-post', params: { postId: post.postId }, query: route.query }">
              <h2>{{ post.title }}</h2>
            </RouterLink>
            <div class="card-meta"><span>{{ post.alias }}</span><span>{{ post.likeCount }} 赞</span></div>
          </div>
        </li>
      </ul>
      <p v-if="error" class="notice-banner warning" role="alert">{{ error }}</p>
      <div v-if="next || error" class="gallery-actions">
        <button type="button" class="btn btn-secondary" :disabled="loading" @click="load(!!next)">
          {{ loading ? '加载中…' : error ? '重新加载' : '加载更多' }}
        </button>
      </div>
    </template>
    <section v-if="inspiration || (!loading && !items.length)" class="references">
      <div v-if="!inspiration" class="reference-heading">
        <h2>{{ hot ? '夜色专题' : '灵感图库' }}</h2>
        <RouterLink v-if="hot" to="/explore?tab=inspiration">浏览全部图库</RouterLink>
      </div>
      <p>点开参考图使用描述，或点右上角的书签收藏到本机。</p>
      <InspirationGallery :night-collection="hot" />
    </section>
  </main>
</template>

<style scoped>
.explore-header, .toolbar, .reference-heading { display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap; }
.explore-header { margin-bottom: 24px; }
.actions, .tabs, .filters { display: flex; align-items: center; gap: 10px; }
.toolbar { border-bottom: 1px solid var(--border-subtle); margin-bottom: 18px; }
.tabs { gap: 24px; }
.tabs button, .tabs a { display: inline-flex; align-items: center; gap: 6px; color: var(--text-secondary);
  border: 0; background: none; padding: 16px 2px; font-weight: 600; }
.tabs button:hover, .tabs a:hover, .reference-heading a { color: var(--brand-primary); }
.tabs [aria-current=page], .tabs [aria-pressed=true] { color: var(--brand-primary); box-shadow: inset 0 -3px var(--brand-primary); }
.rank-info, .reference-heading a { font-size: 14px; }
.rank-info { color: var(--text-secondary); }
.references { margin-top: 20px; }
.references h2 { margin: 0; font-size: 21px; }
.references p { color: var(--text-secondary); font-size: 14px; margin: 6px 0 16px; }
.empty { padding: 14px 18px; border-radius: 12px; color: var(--text-secondary); background: var(--brand-soft); }
.empty a { color: var(--brand-primary); }

.filters label { display: flex; align-items: center; gap: 8px; color: var(--text-secondary); font-size: 14px; }
.filters select { min-width: 0; min-height: 42px; padding: 7px; font: inherit; border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm); background: var(--bg-surface); color: var(--text-primary); }
.gallery-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 20px; list-style: none; padding: 0; }
.gallery-caption a::after { content: ""; position: absolute; inset: 0; }
.gallery-card :deep(.thumbnail-error button) { position: relative; z-index: 1; }
.gallery-card:focus-within { outline: 2px solid var(--brand-primary); }
.gallery-card { position: relative; background: white; min-width: 0; overflow: hidden; border: 1px solid var(--border-subtle); border-radius: var(--radius-md); }
.gallery-caption { display: grid; gap: 6px; padding: 12px; overflow-wrap: anywhere; }
.gallery-caption h2 { font-size: 16px; margin: 0; }
.gallery-caption a:hover { text-decoration: underline; }
.gallery-caption span { font-size: 12px; color: var(--text-secondary); }
.card-meta { display: flex; flex-wrap: wrap; gap: 4px 8px; justify-content: space-between; }
.gallery-actions { display: flex; justify-content: center; margin-top: 24px; }
.browse-status { color: var(--text-secondary); padding: 24px 0; }
@media (max-width: 700px) {
  .page-subtitle, .actions .btn-secondary { display: none; }
  .explore-header { margin-bottom: 10px; }
  .toolbar { padding-bottom: 12px; gap: 12px; }
  .tabs { gap: 20px; }
  .tabs button, .tabs a { font-size: 14px; padding: 12px 0; gap: 4px; }
  .filters { width: 100%; gap: 12px; }
  .filters label { flex: 1; font-size: 13px; gap: 5px; }
  .filters select { flex: 1; min-height: 36px; }
  .gallery-grid { grid-template-columns: repeat(2,minmax(0,1fr)); gap: 12px; }
}
</style>
