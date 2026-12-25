<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { communityTags, fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { ApiError } from '@/api/http'
import InspirationGallery from '@/components/InspirationGallery.vue'
import { PhMagicWand, PhFire, PhClock, PhImages, PhPlus } from '@phosphor-icons/vue'
import CommunityGrid from '@/components/CommunityGrid.vue'
import StudioSelect, { type StudioSelectOption } from '@/components/StudioSelect.vue'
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

const categoryOptions: StudioSelectOption[] = [
  { value: '', label: '全部分类' },
  { value: 'ILLUSTRATION', label: '插画' },
  { value: 'PRODUCT', label: '商品' }
]

const tagOptions: StudioSelectOption[] = [
  { value: '', label: '全部标签' },
  ...communityTags.map((tag) => ({ value: tag.key, label: tag.label }))
]

function filter(name: 'category' | 'tag', value: string): void {
  void router.replace({ query: { ...route.query, [name]: value || undefined } })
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
      <h1 class="page-title">灵感社区</h1>
      <div class="actions">
        <RouterLink class="btn btn-secondary btn-sm" to="/create"><PhMagicWand :size="16" />开始创作</RouterLink>
        <RouterLink class="btn btn-primary btn-sm" to="/space?publish=1"><PhPlus :size="16" weight="bold" />发布作品</RouterLink>
      </div>
    </header>
    <div class="toolbar">
      <nav class="tabs" aria-label="浏览作品">
        <button type="button" :aria-pressed="!hot && !inspiration" @click="changeSort('new')"><PhClock :size="18" />最新</button>
        <button type="button" :aria-pressed="hot" @click="changeSort('hot')"><PhFire :size="18" :weight="hot ? 'fill' : 'regular'" />热门</button>
        <RouterLink :to="{ path: '/explore', query: { ...route.query, tab: 'inspiration' } }"
          :aria-current="inspiration ? 'page' : undefined"><PhImages :size="18" />提示词灵感库</RouterLink>
      </nav>
      <div v-if="!inspiration && (items.length || route.query.category || route.query.tag)" class="filters" aria-label="筛选作品">
        <StudioSelect
          :model-value="textQuery(route.query.category)"
          :options="categoryOptions"
          size="sm"
          :block="false"
          :menu-min-width="148"
          prefix="分类"
          aria-label="按分类筛选"
          @change="filter('category', $event)"
        />
        <StudioSelect
          :model-value="textQuery(route.query.tag)"
          :options="tagOptions"
          size="sm"
          :block="false"
          :menu-min-width="156"
          prefix="标签"
          aria-label="按标签筛选"
          @change="filter('tag', $event)"
        />
      </div>
    </div>
    <template v-if="!inspiration">
      <p v-if="rankNotice" class="notice-banner warning" role="status">
        {{ rankNotice }} <button v-if="hot" type="button" class="btn btn-secondary btn-sm" @click="load()">重试热门榜</button>
      </p>
      <p v-else-if="hot && items.length && !loading && !error" class="rank-info">按累计点赞数排序，榜单每 30 秒更新一次。</p>
      <div v-if="loading && !items.length" class="skeleton-grid" role="status" aria-label="正在加载作品">
        <div v-for="n in 8" :key="n" class="skeleton-card">
          <span class="skeleton skeleton-card-media" />
          <span class="skeleton skeleton-card-line" />
          <span class="skeleton skeleton-card-line short" />
        </div>
      </div>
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
    <section
      v-if="
        inspiration ||
        ((!loading || items.length) &&
          !route.query.category &&
          !route.query.tag &&
          (!items.length || (items.length < 4 && !next)))
      "
      class="references"
    >
      <div v-if="!inspiration" class="reference-heading">
        <h2>{{ hot ? '图库人气榜' : items.length ? '提示词灵感参考' : '提示词灵感库' }}</h2>
        <RouterLink v-if="hot || items.length" to="/explore?tab=inspiration">浏览全部提示词灵感库 →</RouterLink>
      </div>
      <InspirationGallery :key="hot ? 1 : 0" :ranked="hot" :compact="!inspiration && !hot && items.length > 0" :hide-heading="!inspiration && !hot && items.length > 0" />
    </section>
  </main>
</template>

<style scoped>
.explore { background: var(--bg-surface); }
.explore-header, .toolbar, .reference-heading { display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap; }
.explore-header { margin-bottom: 20px; }
.actions, .tabs, .filters { display: flex; align-items: center; gap: 10px; }
.toolbar { border-bottom: 1px solid var(--border-subtle); margin-bottom: 22px; }
.tabs { gap: 24px; }
.tabs button, .tabs a {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--text-muted);
  position: relative;
  border: 0;
  background: none;
  padding: 13px 2px;
  font-size: 14px;
  font-weight: 600;
  transition: color var(--transition-fast);
}
.tabs button:hover, .tabs a:hover, .reference-heading a { color: var(--text-primary); }
.tabs [aria-current=page], .tabs [aria-pressed=true] { color: var(--text-primary); }
.tabs :is(button,a)::after {
  content: "";
  position: absolute;
  bottom: -1px;
  left: 0;
  right: 0;
  height: 2px;
  background: var(--brand-primary);
  border-radius: 2px;
  transform: scaleX(0);
  transition: transform 0.22s var(--ease-out);
}
.tabs :is([aria-current=page],[aria-pressed=true])::after { transform: scaleX(1); }
.tabs button[aria-pressed=true]:nth-child(2) svg { color: #e11d48; }
.rank-info, .reference-heading a { font-size: 13.5px; }
.rank-info { color: var(--text-muted); margin-bottom: 14px; }
.references { margin-top: 28px; }
.references h2 { margin: 0; font-size: 19px; font-weight: 700; color: var(--text-primary); }
.references p { color: var(--text-muted); font-size: 13.5px; margin: 5px 0 18px; }
.empty {
  padding: 16px 20px;
  border-radius: 12px;
  color: var(--text-secondary);
  background: var(--bg-canvas);
  border: 1px solid var(--border-subtle);
  font-size: 14px;
}
.empty a { color: var(--text-primary); font-weight: 600; text-decoration: underline; }

.filters { display: flex; align-items: center; gap: 8px; }
.gallery-actions { display: flex; justify-content: center; margin-top: 28px; }
.browse-status { color: var(--text-secondary); padding: 24px 0; }
@media (max-width: 700px) {
  .page-subtitle, .actions .btn-secondary { display: none; }
  .explore-header { margin-bottom: 10px; }
  .toolbar { padding-bottom: 10px; gap: 10px; }
  .tabs { gap: 18px; }
  .tabs button, .tabs a { font-size: 14px; padding: 11px 0; gap: 4px; }
  .filters { width: 100%; gap: 8px; }
  .filters > :deep(.studio-select) { flex: 1; }
}
</style>
