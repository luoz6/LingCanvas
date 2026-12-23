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
        <div class="caption-meta">
          <span>{{ post.alias }}</span>
          <span class="cat-tag">{{ post.category === 'PRODUCT' ? '商品' : '插画' }}</span>
        </div>
      </div>
    </li>
  </ul>
</template>

<style scoped>
/* Proposal 1 Screen 08: Cosmos-inspired borderless pure-white editorial gallery */
.gallery-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 24px 18px;
  list-style: none;
  padding: 0;
  margin: 0;
}
.gallery-card {
  position: relative;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.preview {
  position: relative;
  border-radius: 14px;
  overflow: hidden;
  background: var(--bg-subtle);
  border: 1px solid rgba(24, 24, 27, 0.06);
  transition: box-shadow var(--transition-fast), border-color var(--transition-fast);
}
.gallery-card:hover .preview {
  border-color: var(--border-strong);
  box-shadow: 0 12px 26px rgba(24, 24, 27, 0.09);
}
.like {
  position: absolute;
  z-index: 1;
  right: 10px;
  bottom: 10px;
}
.gallery-caption a::after { content: ""; position: absolute; inset: 0; }
.gallery-card :deep(.thumbnail-error button) { position: relative; z-index: 1; }
.gallery-card:focus-within .preview { outline: 2px solid var(--brand-primary); outline-offset: 2px; }
.gallery-caption {
  display: grid;
  gap: 3px;
  padding: 0 2px;
  overflow-wrap: anywhere;
}
.gallery-caption h2 {
  font-size: 14.5px;
  font-weight: 650;
  color: var(--text-primary);
  margin: 0;
  line-height: 1.35;
}
.gallery-caption a:hover h2 {
  text-decoration: underline;
}
.caption-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
}
.cat-tag {
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 11px;
  font-weight: 550;
  flex-shrink: 0;
}
@media (max-width: 940px) { .gallery-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 700px) { .gallery-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px 12px; } }
</style>
