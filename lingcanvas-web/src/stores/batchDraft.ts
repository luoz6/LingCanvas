import { defineStore } from 'pinia'
import { ref } from 'vue'
import type { BatchPreviewInput, BatchSubmission } from '@/types/templates'

export interface PendingBatch {
  userId: string
  requestId: string
  input: BatchSubmission
  submittedAt: number
  retryAt?: number
}

const pendingKey = 'lingcanvas.batch.pending.v1'
const draftKey = 'lingcanvas.batch.draft.v1'

function read<T>(key: string): T | null {
  try {
    const raw = sessionStorage.getItem(key)
    return raw ? JSON.parse(raw) as T : null
  } catch {
    return null
  }
}

function write(key: string, value: unknown): boolean {
  try {
    if (value) sessionStorage.setItem(key, JSON.stringify(value))
    else sessionStorage.removeItem(key)
    return true
  } catch {
    return false
  }
}

export const useBatchDraftStore = defineStore('batchDraft', () => {
  const pending = ref<PendingBatch | null>(read(pendingKey))
  const draft = ref<{ userId: string; input: BatchPreviewInput } | null>(read(draftKey))
  const persisted = ref(true)

  function setPending(value: PendingBatch | null): void {
    pending.value = value
    persisted.value = write(pendingKey, value)
  }

  function saveDraft(userId: string, input: BatchPreviewInput): void {
    draft.value = { userId, input }
    write(draftKey, draft.value)
  }

  function discardDraft(): void {
    draft.value = null
    write(draftKey, null)
  }

  function ownedTemplateId(value: unknown, userId?: string): string | undefined {
    if (typeof value !== 'string' || !/^[1-9]\d{0,18}$/.test(value) || !userId) return
    if (draft.value?.userId === userId && draft.value.input.templateId === value) return value
  }

  function reset(): void {
    setPending(null)
    discardDraft()
  }

  return { pending, draft, persisted, setPending, saveDraft, discardDraft, ownedTemplateId, reset }
})
