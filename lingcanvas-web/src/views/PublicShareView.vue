<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhArrowsClockwise,
  PhBookmarkSimple,
  PhLinkBreak,
  PhSparkle,
  PhSpinnerGap,
  PhWarningCircle
} from '@phosphor-icons/vue'
import { fetchSharedAssetBlob } from '@/api/assets'
import { ApiError } from '@/api/http'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useFavoritesStore } from '@/stores/favorites'
import { useUiStore } from '@/stores/ui'

const authStore = useAuthStore()
const favoritesStore = useFavoritesStore()
const uiStore = useUiStore()
const route = useRoute()

const token = computed(() => String(route.params.token || ''))

type ShareStageState = 'LOADING' | 'READY' | 'NOT_FOUND' | 'IMAGE_ERROR'
const stageState = ref<ShareStageState>('LOADING')
const imageObjectUrl = ref<string | null>(null)
const savingFav = ref(false)
const removingFav = ref(false)
const removeConfirmOpen = ref(false)
const knownAssetId = ref<string | null>(null)
let abortCtrl: AbortController | null = null

const currentFavoritedAssetId = computed(() => {
  if (!authStore.isLoggedIn) return null
  return favoritesStore.findAssetIdForToken(token.value) || knownAssetId.value
})

const isFavorited = computed(() => Boolean(currentFavoritedAssetId.value))

function revokeCurrentImage(): void {
  if (imageObjectUrl.value) {
    URL.revokeObjectURL(imageObjectUrl.value)
    imageObjectUrl.value = null
  }
}

async function loadSharedImage(): Promise<void> {
  if (abortCtrl) abortCtrl.abort()
  abortCtrl = new AbortController()
  revokeCurrentImage()

  if (!token.value) {
    stageState.value = 'NOT_FOUND'
    return
  }

  stageState.value = 'LOADING'
  try {
    const blob = await fetchSharedAssetBlob(token.value, abortCtrl.signal)
    imageObjectUrl.value = URL.createObjectURL(blob)
    stageState.value = 'READY'
  } catch (err) {
    if ((err as Error)?.name === 'AbortError') return
    if (err instanceof ApiError && err.status === 404) {
      stageState.value = 'NOT_FOUND'
    } else {
      stageState.value = 'IMAGE_ERROR'
    }
  }
}

onMounted(() => {
  void loadSharedImage()
  if (authStore.isLoggedIn && !favoritesStore.loadedOnce) {
    void favoritesStore.refresh()
  }
})

onBeforeUnmount(() => {
  if (abortCtrl) abortCtrl.abort()
  revokeCurrentImage()
})

watch(token, () => {
  knownAssetId.value = null
  void loadSharedImage()
})

watch(
  () => authStore.isLoggedIn,
  (loggedIn) => {
    if (loggedIn) {
      if (!favoritesStore.loadedOnce) {
        void favoritesStore.refresh()
      }
    } else {
      knownAssetId.value = null
    }
  }
)

async function handleFavoriteClick(): Promise<void> {
  if (!authStore.isLoggedIn) {
    uiStore.openLoginModal('登录后将返回当前分享页，你可以继续将这件作品收藏到「个人空间 · 收藏」。')
    return
  }

  if (isFavorited.value) {
    removeConfirmOpen.value = true
    return
  }

  savingFav.value = true
  try {
    const res = await favoritesStore.saveByToken(token.value)
    if (res.notFound) {
      revokeCurrentImage()
      stageState.value = 'NOT_FOUND'
      uiStore.pushToast('该分享链接已失效或被作者撤回。', 'warning')
      return
    }
    if (res.assetId) {
      knownAssetId.value = res.assetId
    }
    uiStore.pushToast(res.message, res.ok ? 'success' : 'danger')
  } finally {
    savingFav.value = false
  }
}

async function confirmRemoveFavorite(): Promise<void> {
  const targetId = currentFavoritedAssetId.value
  if (!targetId) {
    removeConfirmOpen.value = false
    return
  }
  removingFav.value = true
  try {
    const res = await favoritesStore.remove(targetId)
    removeConfirmOpen.value = false
    if (res.ok) {
      knownAssetId.value = null
    }
    uiStore.pushToast(res.message, res.ok ? 'neutral' : 'danger')
  } finally {
    removingFav.value = false
  }
}
</script>

<template>
  <main class="page-container share-page">
    <!-- Loading -->
    <section v-if="stageState === 'LOADING'" class="share-state panel">
      <PhSpinnerGap :size="36" class="state-icon muted icon-spin" />
      <h1>正在读取分享作品…</h1>
      <p>请稍候，正在校验分享链接并加载原图。</p>
    </section>

    <!-- 404: Withdrawn or Invalid Token -->
    <section v-else-if="stageState === 'NOT_FOUND'" class="share-state panel">
      <PhLinkBreak :size="42" weight="duotone" class="state-icon muted" />
      <h1>作品已不可用</h1>
      <p>该分享链接已失效或已被作者撤回。去应用广场看看，也可以用文字创作你自己的画面。</p>
      <div class="state-actions">
        <RouterLink to="/plaza" class="btn btn-primary btn-lg">前往应用广场</RouterLink>
        <RouterLink to="/create" class="btn btn-secondary btn-lg">进入灵绘创作</RouterLink>
      </div>
    </section>

    <!-- 503 / Network: Temporary Fetch Error -->
    <section v-else-if="stageState === 'IMAGE_ERROR'" class="share-state panel">
      <PhWarningCircle :size="42" weight="duotone" class="state-icon danger" />
      <h1>图片暂时加载失败</h1>
      <p>分享链接可能仍有效，但当前暂时无法读取作品图片，请稍后重试。</p>
      <div class="state-actions">
        <button type="button" class="btn btn-primary btn-lg" @click="loadSharedImage">
          <PhArrowsClockwise :size="16" />
          <span>重试读取</span>
        </button>
      </div>
    </section>

    <!-- 200: Active Public Artwork -->
    <section v-else class="share-canvas-wrap">
      <div class="share-frame panel">
        <div class="share-image-stage studio-dot-canvas">
          <img
            v-if="imageObjectUrl"
            :src="imageObjectUrl"
            alt="灵绘公开分享作品"
            class="share-artwork"
            @error="stageState = 'IMAGE_ERROR'"
          />
        </div>

        <div class="share-action-bar">
          <div class="share-caption">
            <span>由灵绘 LingCanvas 创作并公开分享</span>
          </div>

          <div class="share-btns">
            <button
              type="button"
              class="btn btn-lg"
              :class="isFavorited ? 'btn-secondary' : 'btn-primary'"
              :disabled="savingFav"
              @click="handleFavoriteClick"
            >
              <PhBookmarkSimple :size="18" :weight="isFavorited ? 'fill' : 'regular'" />
              <span>
                <template v-if="savingFav">保存中…</template>
                <template v-else-if="isFavorited">已收藏</template>
                <template v-else>收藏作品</template>
              </span>
            </button>

            <RouterLink to="/create" class="btn btn-secondary btn-lg">
              <PhSparkle :size="16" />
              <span>我也来创作</span>
            </RouterLink>
          </div>
        </div>
      </div>
    </section>

    <ConfirmModal
      :open="removeConfirmOpen"
      title="取消收藏这件作品？"
      message="此操作仅从个人空间的收藏中移除，不会影响原作品或他人查看。"
      confirm-label="确认取消收藏"
      cancel-label="保留收藏"
      danger
      :loading="removingFav"
      @confirm="confirmRemoveFavorite"
      @cancel="removeConfirmOpen = false"
    />
  </main>
</template>

<style scoped>
.share-page {
  max-width: 760px;
  padding-top: var(--space-6);
}

.share-state {
  padding: 64px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.share-state h1 {
  margin: 4px 0 0;
  font-size: 22px;
  font-weight: 600;
}

.share-state p {
  margin: 0;
  max-width: 44ch;
  font-size: 14px;
  color: var(--text-secondary);
}

.state-icon.muted {
  color: var(--text-muted);
}

.state-icon.danger {
  color: var(--tone-danger-text);
}

.state-actions {
  margin-top: 10px;
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  justify-content: center;
}

.share-frame {
  overflow: hidden;
}

.share-image-stage {
  background: var(--bg-subtle);
  padding: var(--space-5);
  display: flex;
  align-items: center;
  justify-content: center;
  border-bottom: 1px solid var(--border-subtle);
}

.share-artwork {
  width: 100%;
  max-width: min(520px, 56vh);
  aspect-ratio: 1 / 1;
  object-fit: contain;
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}

.share-action-bar {
  padding: 18px 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.share-caption {
  font-size: 13px;
  color: var(--text-muted);
}

.share-btns {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

@media (max-width: 640px) {
  .share-page {
    padding-top: var(--space-4);
  }

  .share-image-stage {
    padding: var(--space-3);
  }

  .share-action-bar {
    padding: 16px;
    flex-direction: column;
    align-items: stretch;
  }

  .share-btns {
    flex-direction: column;
  }

  .share-btns .btn {
    width: 100%;
  }
}
</style>
