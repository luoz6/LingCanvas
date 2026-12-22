<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { communityTags, fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { ApiError } from '@/api/http'
import InspirationGallery from '@/components/InspirationGallery.vue'
import { PhMagicWand, PhFire, PhClock, PhImages, PhPlus } from '@phosphor-icons/vue'
import CommunityGrid from '@/components/CommunityGrid.vue'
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
    if (dataSort.value === 'hot') items.value.sort((a,b) => b.likeCount - a.likeCount)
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

function updateCount(id: string, count: number) {
  const item = items.value.find(post => post.postId === id)
  if (item) item.likeCount = count
  if (dataSort.value === 'hot') items.value.sort((a,b) => b.likeCount - a.likeCount)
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
        <RouterLink class="btn btn-secondary" to="/create"><PhMagicWand :size="18" />开始创作</RouterLink>
        <RouterLink class="btn btn-primary" to="/space?publish=1"><PhPlus :size="18" weight="bold" />发布作品</RouterLink>
      </div>
    </header>
    <div class="toolbar">
      <nav class="tabs" aria-label="浏览作品">
        <button type="button" :aria-pressed="!hot && !inspiration" @click="changeSort('new')"><PhClock :size="18" />最新</button>
        <button type="button" :aria-pressed="hot" @click="changeSort('hot')"><PhFire :size="18" :weight="hot ? 'fill' : 'regular'" />热门</button>
        <RouterLink :to="{ path: '/explore', query: { ...route.query, tab: 'inspiration' } }"
          :aria-current="inspiration ? 'page' : undefined"><PhImages :size="18" />灵感图库</RouterLink>
      </nav>
      <div v-if="!inspiration && (items.length || route.query.category || route.query.tag)" class="filters" aria-label="筛选作品">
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
      <p v-else-if="hot && items.length && !loading && !error" class="rank-info">按累计点赞数排序，榜单每 30 秒更新一次。</p>
      <p v-if="loading && !items.length" class="browse-status" role="status">正在加载作品…</p>
      <div v-else-if="!error && !items.length && (!hot || route.query.category || route.query.tag)" class="empty" role="status">
        <template v-if="route.query.category || route.query.tag">
          没有符合筛选条件的作品。<RouterLink :to="hot ? '/explore?sort=hot' : '/explore'">清除筛选</RouterLink>
        </template>
        <template v-else>这里还没有公开作品。<RouterLink to="/space?publish=1">从我的作品中选择一张发布</RouterLink></template>
      </div>
      <CommunityGrid v-if="items.length" :items="items" @change="updateCount" />
      <p v-if="error" class="browse-status" role="status">{{ error }}
        <RouterLink v-if="!items.length" to="/explore?tab=inspiration">浏览本地图库</RouterLink>
      </p>
      <div v-if="next || error" class="gallery-actions">
        <button type="button" class="btn btn-secondary" :disabled="loading" @click="load(!!next)">
          {{ loading ? '加载中…' : error ? '重新加载' : '加载更多' }}
        </button>
      </div>
    </template>
    <section v-if="inspiration || ((!loading || items.length) && !route.query.category && !route.query.tag && (!items.length || hot))" class="references">
      <div v-if="!inspiration" class="reference-heading">
        <h2>{{ hot ? '图库人气榜' : '灵感图库' }}</h2>
        <RouterLink v-if="hot" to="/explore?tab=inspiration">浏览全部图库</RouterLink>
      </div>
      <p>{{ hot ? '按点赞数排序，同赞时新图优先。游客点赞仅在本机生效。' : '点开图片使用创作描述，或点书签收藏到本机。' }}</p>
      <InspirationGallery :key="hot ? 1 : 0" :ranked="hot" />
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
  position: relative; border: 0; background: none; padding: 16px 2px; font-weight: 600; }
.tabs button:hover, .tabs a:hover, .reference-heading a { color: var(--brand-primary); }
.tabs [aria-current=page], .tabs [aria-pressed=true] { color: var(--brand-primary); }
.tabs :is(button,a)::after { content: ""; position: absolute; bottom: 0; left: 0; right: 0; height: 3px;
  background: currentColor; border-radius: 3px; transform: scaleX(0); transition: transform .24s var(--ease-out); }
.tabs :is([aria-current=page],[aria-pressed=true])::after { transform: scaleX(1); }
.tabs button[aria-pressed=true]:nth-child(2) svg { color: #ef503d; }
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
}
</style>
