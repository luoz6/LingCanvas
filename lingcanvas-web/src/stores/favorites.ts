import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { deleteFavorite, fetchFavoritesPage, saveFavoriteByToken } from '@/api/assets'
import type { ApiFavoriteItem } from '@/types/api'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { extractShareToken } from '@/utils/format'

export const useFavoritesStore = defineStore('favorites', () => {
  const items = ref<ApiFavoriteItem[]>([])
  const nextBefore = ref<string | null>(null)
  const loading = ref(false)
  const loadingMore = ref(false)
  const loadedOnce = ref(false)
  const error = ref('')

  // Also remembers tokens saved during this session so share pages know the assetId immediately
  const sessionTokenToAssetId = ref<Record<string, string>>({})

  const tokenToAssetId = computed<Record<string, string>>(() => {
    const map: Record<string, string> = { ...sessionTokenToAssetId.value }
    for (const item of items.value) {
      const token = extractShareToken(item.sharePath)
      if (token) {
        map[token] = item.assetId
      }
    }
    return map
  })

  function findAssetIdForToken(token: string): string | null {
    return tokenToAssetId.value[token] ?? null
  }

  async function refresh(): Promise<void> {
    loading.value = true
    error.value = ''
    try {
      const page = await fetchFavoritesPage()
      items.value = Array.isArray(page.items) ? page.items : []
      nextBefore.value = page.nextBefore ?? null
      loadedOnce.value = true
    } catch (err) {
      error.value = formatApiErrorMessage(err, '暂时无法读取收藏列表，请稍后重试。')
    } finally {
      loading.value = false
    }
  }

  async function loadMore(): Promise<void> {
    if (!nextBefore.value || loadingMore.value) return
    loadingMore.value = true
    try {
      const page = await fetchFavoritesPage(nextBefore.value)
      const seen = new Set(items.value.map((i) => i.assetId))
      for (const item of page.items) {
        if (!seen.has(item.assetId)) {
          items.value.push(item)
        }
      }
      nextBefore.value = page.nextBefore ?? null
    } catch (err) {
      error.value = formatApiErrorMessage(err, '加载更多收藏失败，请稍后重试。')
    } finally {
      loadingMore.value = false
    }
  }

  async function saveByToken(
    token: string
  ): Promise<{ ok: boolean; assetId?: string; notFound?: boolean; message: string }> {
    try {
      const saved = await saveFavoriteByToken(token)
      sessionTokenToAssetId.value = {
        ...sessionTokenToAssetId.value,
        [token]: saved.assetId
      }
      void refresh()
      return {
        ok: true,
        assetId: saved.assetId,
        message: '已收藏到「个人空间 · 收藏」'
      }
    } catch (err) {
      const status = (err as { status?: number })?.status
      return {
        ok: false,
        notFound: status === 404,
        message: formatApiErrorMessage(err, '收藏失败，请稍后重试。')
      }
    }
  }

  async function remove(assetId: string): Promise<{ ok: boolean; message: string }> {
    try {
      await deleteFavorite(assetId)
      items.value = items.value.filter((item) => item.assetId !== assetId)
      const cleaned: Record<string, string> = {}
      for (const [token, id] of Object.entries(sessionTokenToAssetId.value)) {
        if (id !== assetId) cleaned[token] = id
      }
      sessionTokenToAssetId.value = cleaned
      return { ok: true, message: '已取消收藏' }
    } catch (err) {
      return {
        ok: false,
        message: formatApiErrorMessage(err, '取消收藏失败，已保留当前卡片。')
      }
    }
  }

  function reset(): void {
    items.value = []
    nextBefore.value = null
    loading.value = false
    loadingMore.value = false
    loadedOnce.value = false
    error.value = ''
    sessionTokenToAssetId.value = {}
  }

  return {
    items,
    nextBefore,
    loading,
    loadingMore,
    loadedOnce,
    error,
    tokenToAssetId,
    findAssetIdForToken,
    refresh,
    loadMore,
    saveByToken,
    remove,
    reset
  }
})
