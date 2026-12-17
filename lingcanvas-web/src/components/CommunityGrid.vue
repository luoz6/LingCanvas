<script setup lang="ts">
import { onScopeDispose, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { setCommunityLike, type CommunityCard } from '@/api/community'
import { requestJson } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import CommunityThumbnail from './CommunityThumbnail.vue'
import LikeButton from './LikeButton.vue'

const props = defineProps<{ items: CommunityCard[]; likedOnly?: boolean }>()
const emit = defineEmits<{ change: [id: string, count: number, liked: boolean] }>()
const route = useRoute()
const auth = useAuthStore()
const ui = useUiStore()
const liked = ref(new Map<string, boolean>())
const pending = ref(new Set<string>())
const failed = ref(false)
let session = new AbortController()

async function sync() {
  failed.value = false
  if (!auth.isLoggedIn || props.likedOnly) return
  const { signal } = session
  const ids = props.items.map(post => post.postId).filter(id => !liked.value.has(id))
  try {
    while (ids.length && !signal.aborted) {
      const batch = ids.splice(0, 50)
      const saved = await requestJson<string[]>('/api/community/liked-ids?ids=' + batch.join(','), { auth: true, signal })
      if (!signal.aborted) for (const id of batch) {
        if (!liked.value.has(id)) liked.value.set(id, saved.includes(id))
      }
    }
  } catch {
    if (!signal.aborted) failed.value = true
  }
}

watch(() => auth.session, () => {
  session.abort()
  session = new AbortController()
  liked.value.clear()
  pending.value.clear()
  void sync()
}, { flush: 'sync' })
watch(() => props.items.length, sync, { immediate: true })
onScopeDispose(() => session.abort())

async function toggle(id: string) {
  if (!auth.isLoggedIn) return ui.openLoginModal('登录后即可为社区作品点赞。')
  if (pending.value.has(id)) return
  const { signal } = session
  pending.value.add(id)
  try {
    const result = await setCommunityLike(id, !(props.likedOnly || liked.value.get(id)), signal)
    if (signal.aborted) return
    liked.value.set(id, result.liked)
    emit('change', id, result.likeCount, result.liked)
  } catch {
    if (!signal.aborted) ui.pushToast('未能更新点赞，请重试。', 'danger')
  } finally {
    if (!signal.aborted) pending.value.delete(id)
  }
}
</script>

<template>
  <p v-if="failed" role="status">无法获取点赞状态。<button class="btn btn-sm btn-secondary" @click="sync">重试</button></p>
  <ul class="gallery-grid">
    <li v-for="(post,index) in items" :key="post.postId" class="gallery-card">
      <div class="preview">
        <CommunityThumbnail :src="post.thumbUrl" :title="post.title" :width="post.width"
          :height="post.height" :eager="index < 4" />
        <LikeButton :title="post.title" :liked="likedOnly || !!liked.get(post.postId)" :count="post.likeCount"
          :disabled="pending.has(post.postId) || (auth.isLoggedIn && !likedOnly && !liked.has(post.postId))"
          @click="toggle(post.postId)" />
      </div>
      <div class="gallery-caption">
        <RouterLink :to="{ name: 'explore-post', params: { postId: post.postId }, query: likedOnly ? { from: 'likes' } : route.query }">
          <h2>{{ post.title }}</h2>
        </RouterLink>
        <span>{{ post.alias }}</span>
      </div>
    </li>
  </ul>
</template>

<style scoped>
.gallery-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 18px; list-style: none; padding: 0; }
.gallery-card { position: relative; background: white; min-width: 0; overflow: hidden;
  border: 1px solid var(--border-subtle); border-radius: 16px; }
.preview { position: relative; }
.preview::after { content: ""; pointer-events: none; position: absolute; inset: 0;
  background: radial-gradient(ellipse 132px 84px at bottom right, #08091f9c, transparent); }
.like { position: absolute; z-index: 1; right: 10px; bottom: 10px; }
.gallery-caption a::after { content: ""; position: absolute; inset: 0; }
.gallery-card :deep(.thumbnail-error button) { position: relative; z-index: 1; }
.gallery-card:focus-within { outline: 2px solid var(--brand-primary); }
.gallery-caption { display: grid; gap: 3px; padding: 10px 14px; overflow-wrap: anywhere; }
.gallery-caption h2 { font-size: 16px; margin: 0; }
.gallery-caption a:hover { color: var(--brand-primary); }
.gallery-caption span { font-size: 13px; color: var(--text-secondary); }
@media (max-width: 940px) { .gallery-grid { grid-template-columns: repeat(3,minmax(0,1fr)); } }
@media (max-width: 700px) { .gallery-grid { grid-template-columns: repeat(2,minmax(0,1fr)); gap: 12px; } }
</style>
