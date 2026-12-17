<script setup lang="ts">
import { onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { communityTags, fetchCommunityPosts, type CommunityCard } from '@/api/community'
import { ApiError } from '@/api/http'
import CommunityThumbnail from '@/components/CommunityThumbnail.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'

const route = useRoute()
const router = useRouter()
const items = ref<CommunityCard[]>([])
const next = ref<string>()
const loading = ref(false)
const error = ref('')
const rankNotice = ref('')
const activeSort = ref<'new' | 'hot'>('new')
let request: AbortController | undefined

function textQuery(value: unknown): string {
  return typeof value === 'string' ? value : ''
}

function filter(name: 'category' | 'tag', event: Event): void {
  void router.replace({ query: { ...route.query, [name]: (event.target as HTMLSelectElement).value || undefined } })
}

async function load(append = false, notice = ''): Promise<void> {
  request?.abort()
  const current = new AbortController()
  request = current
  loading.value = true
  error.value = ''
  const sort = append ? activeSort.value : textQuery(route.query.sort) === 'hot' ? 'hot' : 'new'
  if (!append) {
    items.value = []
    next.value = undefined
    rankNotice.value = notice
    activeSort.value = sort
  }
  try {
    const page = await fetchCommunityPosts(textQuery(route.query.category),textQuery(route.query.tag),
      append ? next.value : undefined,current.signal,sort)
    if (current.signal.aborted) return
    if (page.fallback) {
      items.value = []
      rankNotice.value = '热门榜暂不可用，已切换到最新作品。'
    }
    activeSort.value = page.sort ?? sort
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
  if (route.query.sort === value) void load()
  else void router.replace({ query: { ...route.query, sort: value } })
}

watch(() => [route.query.category, route.query.tag, route.query.sort], () => void load(), { immediate: true })
onScopeDispose(() => request?.abort())
</script>

<template>
  <main class="page-container explore">
    <header class="explore-header">
      <h1 class="page-title">灵感社区</h1>
    </header>
    <div class="filters" aria-label="筛选作品">
      <div class="sort-switch" role="group" aria-label="作品排序">
        <button type="button" class="btn btn-ghost" :aria-pressed="activeSort === 'new'" @click="changeSort('new')">最新</button>
        <button type="button" class="btn btn-ghost" :aria-pressed="activeSort === 'hot'" @click="changeSort('hot')">热门</button>
      </div>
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
    <p v-if="rankNotice" class="notice-banner warning" role="status">{{ rankNotice }}</p>
    <p v-if="loading && !items.length" class="browse-status" role="status">正在加载作品…</p>
    <p v-else-if="!loading && !error && !items.length" class="browse-status" role="status">当前筛选下暂无作品。</p>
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
  </main>
</template>

<style scoped>
.explore-header { margin-bottom: 26px; }
.filters { display: flex; flex-wrap: wrap; gap: 12px 16px; border-block: 1px solid var(--border-subtle); padding: 14px 0; margin-bottom: 24px; }
.sort-switch { display: inline-flex; gap: 4px; }
.sort-switch button[aria-pressed="true"] { color: var(--brand-primary); box-shadow: inset 0 -2px var(--brand-primary); }
.filters label { display: flex; align-items: center; gap: 8px; color: var(--text-secondary); font-size: 14px; }
.filters select { min-width: 0; min-height: 42px; padding: 7px; font: inherit; border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm); background: var(--bg-surface); color: var(--text-primary); }
.gallery-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 20px; list-style: none; padding: 0; }
.gallery-card { min-width: 0; overflow: hidden; border: 1px solid var(--border-subtle); border-radius: var(--radius-md); }
.gallery-caption { display: grid; gap: 6px; padding: 12px; overflow-wrap: anywhere; }
.gallery-caption h2 { font-size: 16px; margin: 0; }
.gallery-caption a:hover { text-decoration: underline; }
.gallery-caption span { font-size: 12px; color: var(--text-secondary); }
.card-meta { display: flex; flex-wrap: wrap; gap: 4px 8px; justify-content: space-between; }
.gallery-actions { display: flex; justify-content: center; margin-top: 24px; }
.browse-status { color: var(--text-secondary); padding: 24px 0; }
@media (max-width: 1000px) { .gallery-grid { grid-template-columns: repeat(3,minmax(0,1fr)); } }
@media (max-width: 640px) { .gallery-grid { grid-template-columns: repeat(2,minmax(0,1fr)); gap: 12px; } }
</style>
