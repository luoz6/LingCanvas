<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhBookmarkSimple, PhHeart, PhSparkle } from '@phosphor-icons/vue'
import { communityTags, fetchCommunityPost, fetchCommunityPersonal, fetchCommunityRecipe, setCommunityLike, type CommunityDetail } from '@/api/community'
import { removeFavoriteByToken, saveFavoriteByToken } from '@/api/assets'
import { ApiError } from '@/api/http'
import CommunityThumbnail from '@/components/CommunityThumbnail.vue'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { extractShareToken, formatLocalDateTime } from '@/utils/format'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'
import { useFavoritesStore } from '@/stores/favorites'
import { useUiStore } from '@/stores/ui'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const creation = useCreationStore()
const favorites = useFavoritesStore()
const ui = useUiStore()
const post = ref<CommunityDetail>()
const loading = ref(false)
const error = ref('')
const missing = ref(false)
const shareToken = computed(() => extractShareToken(post.value?.sharePath))
const personal = ref<{ liked: boolean; favorited: boolean }>()
const interacting = ref(false)
const actionMessage = ref('')
let request: AbortController | undefined
let personalRequest: AbortController | undefined

async function load(): Promise<void> {
  request?.abort()
  const current = new AbortController()
  request = current
  post.value = undefined
  missing.value = false
  error.value = ''
  loading.value = true
  try {
    const result = await fetchCommunityPost(String(route.params.postId),current.signal)
    if (!current.signal.aborted) post.value = result
  } catch (failure) {
    if (current.signal.aborted) return
    missing.value = failure instanceof ApiError && failure.status === 404
    error.value = missing.value ? '这件作品已下架或暂不可见。' : formatApiErrorMessage(failure,'作品暂时无法载入。')
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

async function loadPersonal(): Promise<void> {
  personalRequest?.abort()
  personal.value = undefined
  interacting.value = false
  actionMessage.value = ''
  if (!auth.isLoggedIn || !post.value) return
  const current = new AbortController()
  personalRequest = current
  interacting.value = true
  try {
    const result = await fetchCommunityPersonal(post.value.postId,current.signal)
    if (!current.signal.aborted) personal.value = result
  } catch (failure) {
    if (!current.signal.aborted) actionMessage.value = formatApiErrorMessage(failure,'暂时无法读取点赞和收藏状态。')
  } finally {
    if (!current.signal.aborted) interacting.value = false
  }
}

async function interact(action: 'like' | 'favorite' | 'remix'): Promise<void> {
  const current = personalRequest
  const session = auth.session
  const item = post.value
  if (!session) {
    ui.openLoginModal('登录后可点赞、收藏或使用授权的同款参数。')
    return
  }
  if (!item || !current || current.signal.aborted || interacting.value) return
  if (action !== 'remix' && !personal.value) { await loadPersonal(); return }
  interacting.value = true
  actionMessage.value = ''
  try {
    if (action === 'like') {
      const result = await setCommunityLike(item.postId,!personal.value!.liked,current.signal)
      if (!current.signal.aborted && personal.value) {
        personal.value.liked = result.liked
        item.likeCount = result.likeCount
      }
    } else if (action === 'favorite') {
      const token = shareToken.value
      if (!token || !personal.value) return
      const selected = !personal.value.favorited
      if (selected) await saveFavoriteByToken(token,current.signal)
      else await removeFavoriteByToken(token,current.signal)
      if (!current.signal.aborted && personal.value) {
        personal.value.favorited = selected
        ui.pushToast(selected ? '已加入社区收藏' : '已取消收藏', 'success')
        favorites.reset()
      }
    } else {
      const { postId,revision,prompt,modelId,width,height } = await fetchCommunityRecipe(item.postId,item.revision,current.signal)
      if (current.signal.aborted || auth.session !== session) return
      creation.communityDraft = { userId: session.userId, recipe: { postId,revision,prompt,modelId,width,height } }
      await router.push({ name: 'create', query: { remix: '1' } })
    }
  } catch (failure) {
    if (current.signal.aborted) return
    if (failure instanceof ApiError && [404,409].includes(failure.status)) await load()
    else actionMessage.value = formatApiErrorMessage(failure,'操作结果暂未确认，请重试。')
  } finally {
    if (!current.signal.aborted) interacting.value = false
  }
}

watch(() => route.params.postId, () => void load(), { immediate: true })
watch([post, () => auth.session], () => void loadPersonal(), { immediate: true, flush: 'sync' })
onScopeDispose(() => { request?.abort(); personalRequest?.abort() })
</script>

<template>
  <main class="page-container">
    <RouterLink v-if="route.query.from === 'likes'" class="btn btn-ghost" to="/space?tab=likes">返回个人空间</RouterLink>
    <RouterLink v-else class="btn btn-ghost" :to="{ name: 'explore', query: route.query }">返回灵感社区</RouterLink>
    <p v-if="loading" role="status">正在加载作品…</p>
    <div v-else-if="error" class="notice-banner warning" role="alert">
      <p>{{ error }}</p>
      <button v-if="!missing" type="button" class="btn btn-secondary" @click="load">重新加载</button>
    </div>
    <article v-else-if="post" class="post-detail">
      <CommunityThumbnail :src="post.thumbUrl" :title="post.title" :width="post.width" :height="post.height" eager />
      <div class="post-caption">
        <h1 class="page-title">{{ post.title }}</h1>
        <p>{{ post.alias }} · {{ post.category === 'PRODUCT' ? '商品' : '插画' }}</p>
        <p><time :datetime="post.publishedAt">{{ formatLocalDateTime(post.publishedAt) }}</time></p>
        <ul v-if="post.tags.length" class="post-tags" aria-label="作品标签">
          <li v-for="tag in post.tags" :key="tag">
            <RouterLink class="btn btn-secondary btn-sm" :to="{ name: 'explore', query: { tag } }">
              {{ communityTags.find(option => option.key === tag)?.label ?? tag }}
            </RouterLink>
          </li>
        </ul>
        <div class="post-actions">
          <button type="button" class="btn btn-secondary" :aria-pressed="personal?.liked ?? false" :disabled="interacting" @click="interact('like')">
            <PhHeart :size="18" :weight="personal?.liked ? 'fill' : 'regular'" />
            {{ personal?.liked ? '取消点赞' : '点赞' }} {{ post.likeCount }}
          </button>
          <button v-if="shareToken" type="button" class="btn btn-secondary" :aria-pressed="personal?.favorited ?? false"
            :disabled="interacting" @click="interact('favorite')">
            <PhBookmarkSimple :size="18" :weight="personal?.favorited ? 'fill' : 'regular'" />
            {{ personal?.favorited ? '取消收藏' : '收藏' }}
          </button>
          <button v-if="post.canRemix" type="button" class="btn btn-primary" :disabled="interacting" @click="interact('remix')">
            <PhSparkle :size="18" /> 做同款
          </button>
          <RouterLink v-if="shareToken" class="btn btn-ghost" :to="{ name: 'public-share', params: { token: shareToken } }">
            查看原图
          </RouterLink>
        </div>
        <p v-if="actionMessage" class="notice-banner warning" role="status">{{ actionMessage }}</p>
      </div>
    </article>
  </main>
</template>

<style scoped>
.post-actions button[aria-pressed] { border: 1px solid var(--border-default); background: var(--bg-surface); box-shadow: none; padding-inline: 12px; }
.post-actions button[aria-pressed=true] { color: var(--text-primary); border-color: var(--brand-primary); }
.post-actions button:first-child[aria-pressed=true] { color: #e11d48; border-color: rgba(225, 29, 72, 0.35); background: #fff1f2; }
.post-detail { display: grid; grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr); gap: clamp(18px, 4vw, 52px); margin-top: 18px; }
.post-detail > :first-child { border-radius: 16px; border: 1px solid rgba(24, 24, 27, 0.08); box-shadow: 0 18px 40px rgba(24, 24, 27, 0.1); }
.post-caption { align-self: center; overflow-wrap: anywhere; }
.post-caption p { color: var(--text-secondary); }
.post-tags { display: flex; flex-wrap: wrap; gap: 8px; list-style: none; padding: 0; margin: 16px 0; }
.post-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
@media (max-width: 720px) { .post-detail { grid-template-columns: minmax(0, 1fr); } }
</style>
