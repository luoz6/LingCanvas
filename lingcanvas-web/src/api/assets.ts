import type {
  ApiAssetSharing,
  ApiFavoritesPage,
  ApiSavedFavorite
} from '@/types/api'
import { requestBlob, requestJson } from './http'

export function fetchPrivateAssetBlob(assetId: string, signal?: AbortSignal): Promise<Blob> {
  return requestBlob(`/api/assets/${encodeURIComponent(assetId)}`, {
    auth: true,
    signal
  })
}

export function fetchAssetSharing(assetId: string): Promise<ApiAssetSharing> {
  return requestJson<ApiAssetSharing>(`/api/assets/${encodeURIComponent(assetId)}/sharing`, {
    auth: true
  })
}

export function appealAssetReview(assetId: string, version: number, appeal: string): Promise<ApiAssetSharing> {
  return requestJson(`/api/assets/${encodeURIComponent(assetId)}/sharing/resubmit`, {
    method: 'POST', auth: true, body: { version, appeal }
  })
}

export function submitAssetForReview(assetId: string, version: number): Promise<ApiAssetSharing> {
  return requestJson<ApiAssetSharing>(
    `/api/assets/${encodeURIComponent(assetId)}/sharing/submit`,
    {
      method: 'POST',
      auth: true,
      body: { version }
    }
  )
}

export function publishAsset(assetId: string, version: number): Promise<ApiAssetSharing> {
  return requestJson<ApiAssetSharing>(
    `/api/assets/${encodeURIComponent(assetId)}/sharing/publish`,
    {
      method: 'POST',
      auth: true,
      body: { version }
    }
  )
}

export function withdrawAsset(assetId: string, version: number): Promise<ApiAssetSharing> {
  return requestJson<ApiAssetSharing>(
    `/api/assets/${encodeURIComponent(assetId)}/sharing/withdraw`,
    {
      method: 'POST',
      auth: true,
      body: { version }
    }
  )
}

export function fetchSharedAssetBlob(token: string, signal?: AbortSignal): Promise<Blob> {
  return requestBlob(`/api/shared-assets/${encodeURIComponent(token)}`, {
    auth: false,
    signal
  })
}

export function saveFavoriteByToken(token: string, signal?: AbortSignal): Promise<ApiSavedFavorite> {
  return requestJson<ApiSavedFavorite>(
    `/api/shared-assets/${encodeURIComponent(token)}/favorite`,
    {
      method: 'PUT',
      auth: true,
      signal,
      rawEmptyBody: true
    }
  )
}

export function removeFavoriteByToken(token: string, signal?: AbortSignal): Promise<void> {
  return requestJson<void>(`/api/shared-assets/${encodeURIComponent(token)}/favorite`, { method: 'DELETE', auth: true, signal })
}

export function fetchFavoritesPage(before?: string | null): Promise<ApiFavoritesPage> {
  const qs = before ? `?before=${encodeURIComponent(before)}` : ''
  return requestJson<ApiFavoritesPage>(`/api/favorites${qs}`, { auth: true })
}

export function deleteFavorite(assetId: string): Promise<void> {
  return requestJson<void>(`/api/favorites/${encodeURIComponent(assetId)}`, {
    method: 'DELETE',
    auth: true
  })
}
