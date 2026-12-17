<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhBookmarkSimple,
  PhSpinnerGap,
  PhTrash,
  PhWarningCircle
} from '@phosphor-icons/vue'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useFavoritesStore } from '@/stores/favorites'
import { useUiStore } from '@/stores/ui'
import { extractShareToken, formatSavedDate } from '@/utils/format'

const authStore = useAuthStore()
const favoritesStore = useFavoritesStore()
const uiStore = useUiStore()

const removingAssetId = ref<string | null>(null)
const removingLoading = ref(false)
const brokenImages = ref<Record<string, boolean>>({})

onMounted(() => {
  if (authStore.isLoggedIn) {
    void favoritesStore.refresh()
  }
})

watch(
  () => authStore.isLoggedIn,
  (loggedIn) => {
    brokenImages.value = {}
    if (loggedIn) {
      void favoritesStore.refresh()
    }
  }
)

function shareRouteFor(sharePath: string): string {
  const token = extractShareToken(sharePath)
  return token ? `/s/${token}` : '/'
}

async function handleConfirmRemove(): Promise<void> {
  if (!removingAssetId.value) return
  removingLoading.value = true
  try {
    const res = await favoritesStore.remove(removingAssetId.value)
    removingAssetId.value = null
    uiStore.pushToast(res.message, res.ok ? 'neutral' : 'danger')
  } finally {
    removingLoading.value = false
  }
}
</script>

<template>
  <main class="page-container">
    <div class="page-header fav-header">
      <div>
        <h1 class="page-title">我的收藏</h1>
        <p class="page-subtitle">
          找回你收藏且当前仍处于公开状态的作品。作者撤回后该作品将自动隐藏，重新发布后会以新链接重新出现。
        </p>
      </div>
      <button
        v-if="authStore.isLoggedIn"
        type="button"
        class="btn btn-secondary"
        :disabled="favoritesStore.loading"
        @click="favoritesStore.refresh()"
      >
        <PhArrowsClockwise :size="15" :class="{ 'icon-spin': favoritesStore.loading }" />
        <span>刷新</span>
      </button>
    </div>

    <div v-if="!authStore.isLoggedIn" class="empty-panel panel">
      <PhBookmarkSimple :size="40" weight="duotone" class="empty-icon" />
      <h2>登录后查看你的收藏</h2>
      <p>打开朋友分享的作品并点击收藏，就能随时在这里找到它。</p>
      <button
        type="button"
        class="btn btn-primary"
        @click="uiStore.openLoginModal('登录后查看你的收藏列表。')"
      >
        立即登录
      </button>
    </div>

    <div v-else-if="favoritesStore.loading && favoritesStore.items.length === 0" class="empty-panel panel">
      <PhSpinnerGap :size="32" class="empty-icon icon-spin" />
      <p>正在加载你的收藏列表…</p>
    </div>

    <div v-else-if="favoritesStore.error && favoritesStore.items.length === 0" class="empty-panel panel">
      <PhWarningCircle :size="38" weight="duotone" class="empty-icon" />
      <h2>暂时无法读取收藏</h2>
      <p>{{ favoritesStore.error }}</p>
      <button type="button" class="btn btn-secondary" @click="favoritesStore.refresh()">
        重新加载
      </button>
    </div>

    <div v-else-if="favoritesStore.items.length === 0" class="empty-panel panel">
      <PhBookmarkSimple :size="40" weight="duotone" class="empty-icon" />
      <h2>还没有收藏的作品</h2>
      <p>打开朋友分享的作品，点收藏就能在这里找到它。</p>
      <div class="empty-actions">
        <RouterLink to="/" class="btn btn-primary">
          前往应用广场
          <PhArrowRight :size="15" />
        </RouterLink>
      </div>
    </div>

    <template v-else>
      <section class="favorites-grid" aria-label="已收藏的公开作品">
        <article v-for="fav in favoritesStore.items" :key="fav.assetId" class="fav-card panel">
          <RouterLink :to="shareRouteFor(fav.sharePath)" class="fav-thumb-link">
            <div v-if="brokenImages[fav.assetId]" class="fav-broken">
              <PhWarningCircle :size="24" weight="duotone" />
              <span>图片暂时不可用</span>
            </div>
            <img
              v-else
              :src="fav.sharePath"
              :alt="`收藏作品 ${fav.assetId}`"
              class="fav-thumb"
              @error="brokenImages[fav.assetId] = true"
            />
          </RouterLink>

          <div class="fav-foot">
            <span class="fav-date">{{ formatSavedDate(fav.savedAt) }}</span>
            <button
              type="button"
              class="remove-btn"
              aria-label="取消收藏"
              @click="removingAssetId = fav.assetId"
            >
              <PhTrash :size="15" />
              <span>取消收藏</span>
            </button>
          </div>
        </article>
      </section>

      <div v-if="favoritesStore.nextBefore" class="load-more-wrap">
        <button
          type="button"
          class="btn btn-secondary"
          :disabled="favoritesStore.loadingMore"
          @click="favoritesStore.loadMore()"
        >
          {{ favoritesStore.loadingMore ? '加载中…' : '加载更多' }}
        </button>
      </div>
    </template>

    <ConfirmModal
      :open="Boolean(removingAssetId)"
      title="确认取消收藏？"
      message="仅从你的收藏中移除，若请求失败将保留当前卡片。"
      confirm-label="确认移除"
      cancel-label="保留"
      danger
      :loading="removingLoading"
      @confirm="handleConfirmRemove"
      @cancel="removingAssetId = null"
    />
  </main>
</template>

<style scoped>
.fav-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.empty-panel {
  padding: 56px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.empty-icon {
  color: var(--text-muted);
}

.empty-panel h2 {
  margin: 4px 0 0;
  font-size: 18px;
  font-weight: 600;
}

.empty-panel p {
  margin: 0 0 8px;
  font-size: 14px;
  color: var(--text-secondary);
}

.empty-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  justify-content: center;
}

.favorites-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-5);
}

.fav-card {
  overflow: hidden;
  display: flex;
  flex-direction: column;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.fav-card:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-card-hover);
}

.fav-thumb-link {
  display: block;
  aspect-ratio: 1 / 1;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-subtle);
  overflow: hidden;
}

.fav-thumb {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.fav-broken {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  color: var(--text-muted);
  font-size: 12px;
}

.fav-foot {
  padding: 12px 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.fav-date {
  font-size: 13px;
  color: var(--text-secondary);
}

.remove-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 6px 8px;
  border: none;
  border-radius: var(--radius-sm);
  background: transparent;
  font-size: 12px;
  color: var(--text-muted);
}

.remove-btn:hover {
  background: var(--tone-danger-bg);
  color: var(--tone-danger-text);
}

.load-more-wrap {
  margin-top: var(--space-6);
  display: flex;
  justify-content: center;
}

@media (max-width: 1024px) {
  .favorites-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 640px) {
  .favorites-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--space-3);
  }

  .fav-foot {
    padding: 10px;
    flex-direction: column;
    align-items: flex-start;
  }
}
</style>
