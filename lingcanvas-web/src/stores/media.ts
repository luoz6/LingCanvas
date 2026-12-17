import { defineStore } from 'pinia'
import { reactive } from 'vue'
import { fetchPrivateAssetBlob } from '@/api/assets'

export interface PrivateMediaEntry {
  status: 'idle' | 'loading' | 'ready' | 'error'
  objectUrl: string | null
  blob: Blob | null
  errorMessage: string
}

export const useMediaStore = defineStore('media', () => {
  const entries = reactive<Record<string, PrivateMediaEntry>>({})
  const inflight = new Map<string, Promise<Blob | null>>()
  let epoch = 0

  function getEntry(assetId: string): PrivateMediaEntry {
    return (
      entries[assetId] ?? {
        status: 'idle',
        objectUrl: null,
        blob: null,
        errorMessage: ''
      }
    )
  }

  function markDecodeError(assetId: string, message = '图片暂时无法解码或加载失败'): void {
    const existing = entries[assetId]
    if (existing?.objectUrl) {
      URL.revokeObjectURL(existing.objectUrl)
    }
    entries[assetId] = {
      status: 'error',
      objectUrl: null,
      blob: null,
      errorMessage: message
    }
  }

  async function ensureLoaded(assetId: string, force = false): Promise<Blob | null> {
    if (!assetId) return null
    const existing = entries[assetId]
    if (!force && existing?.status === 'ready' && existing.blob) {
      return existing.blob
    }
    if (!force && inflight.has(assetId)) {
      return inflight.get(assetId)!
    }

    const requestEpoch = epoch
    if (existing?.objectUrl && force) {
      URL.revokeObjectURL(existing.objectUrl)
    }

    entries[assetId] = {
      status: 'loading',
      objectUrl: null,
      blob: null,
      errorMessage: ''
    }

    const promise = (async () => {
      try {
        const blob = await fetchPrivateAssetBlob(assetId)
        if (requestEpoch !== epoch) {
          return null
        }
        const objectUrl = URL.createObjectURL(blob)
        entries[assetId] = {
          status: 'ready',
          objectUrl,
          blob,
          errorMessage: ''
        }
        return blob
      } catch {
        if (requestEpoch !== epoch) {
          return null
        }
        entries[assetId] = {
          status: 'error',
          objectUrl: null,
          blob: null,
          errorMessage: '图片暂时加载失败'
        }
        return null
      } finally {
        inflight.delete(assetId)
      }
    })()

    inflight.set(assetId, promise)
    return promise
  }

  function revokeAll(): void {
    epoch += 1
    inflight.clear()
    for (const key of Object.keys(entries)) {
      const entry = entries[key]
      if (entry?.objectUrl) {
        URL.revokeObjectURL(entry.objectUrl)
      }
      delete entries[key]
    }
  }

  return {
    entries,
    getEntry,
    markDecodeError,
    ensureLoaded,
    revokeAll
  }
})
