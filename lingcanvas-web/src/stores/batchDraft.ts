import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import type { BatchPreviewInput, BatchSubmission } from '@/types/templates'

export interface PendingBatch {
  userId: string
  requestId: string
  input: BatchSubmission
  submittedAt: number
  retryAt?: number
}

export interface ComposerHandoff {
  owner: string
  templateId: string
  text: string
  styleKey?: string
  extras?: Record<string, string>
  createdAt: number
}

export interface SavedTemplateDraft {
  templateId: string
  templateTitle: string
  fields: Record<string, string>
  styles: string[]
  previewStyleKey?: string
  cover?: string
  updatedAt: number
}

const pendingKey = 'lingcanvas.batch.pending.v1'
const draftKey = 'lingcanvas.batch.draft.v1'
const workspaceDraftsKey = 'lingcanvas.batch.workspaceDrafts.v1'

function read<T>(key: string): T | null {
  try {
    const raw = sessionStorage.getItem(key)
    return raw ? (JSON.parse(raw) as T) : null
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

  // Account-isolated Plaza -> Workbench handoff (avoids putting private prompts in URL query)
  const composerHandoff = ref<ComposerHandoff | null>(null)

  // Per-template recent drafts for "继续编辑" & "最近创作" drawer (owner-scoped in sessionStorage)
  const owner = ref<string>('')
  const savedTemplateDrafts = ref<Record<string, SavedTemplateDraft>>({})

  function persistWorkspaceDrafts(): void {
    const entries = Object.values(savedTemplateDrafts.value)
    if (!entries.length) {
      write(workspaceDraftsKey, null)
      return
    }
    write(workspaceDraftsKey, { owner: owner.value, items: savedTemplateDrafts.value })
  }

  function bindOwner(nextOwner: string): void {
    if (owner.value && owner.value !== nextOwner) {
      savedTemplateDrafts.value = {}
      composerHandoff.value = null
      write(workspaceDraftsKey, null)
    }
    owner.value = nextOwner
    const stored = read<{ owner: string; items: Record<string, SavedTemplateDraft> }>(workspaceDraftsKey)
    if (stored && stored.owner === nextOwner && stored.items && typeof stored.items === 'object') {
      savedTemplateDrafts.value = stored.items
    } else if (stored && stored.owner !== nextOwner) {
      savedTemplateDrafts.value = {}
      write(workspaceDraftsKey, null)
    }
  }

  function setComposerHandoff(payload: Omit<ComposerHandoff, 'owner' | 'createdAt'>, userId = owner.value): void {
    composerHandoff.value = {
      ...payload,
      owner: userId,
      createdAt: Date.now()
    }
  }

  function consumeComposerHandoff(templateId: string, userId = owner.value): ComposerHandoff | null {
    const item = composerHandoff.value
    if (!item || item.templateId !== templateId) return null
    if (item.owner && userId && item.owner !== userId) {
      composerHandoff.value = null
      return null
    }
    composerHandoff.value = null
    return item
  }

  function saveTemplateDraft(entry: Omit<SavedTemplateDraft, 'updatedAt'>): void {
    const hasContent =
      Object.values(entry.fields).some((v) => v.trim().length > 0) || entry.styles.length > 0
    if (!hasContent) {
      const next = { ...savedTemplateDrafts.value }
      delete next[entry.templateId]
      savedTemplateDrafts.value = next
    } else {
      savedTemplateDrafts.value = {
        ...savedTemplateDrafts.value,
        [entry.templateId]: {
          ...entry,
          fields: { ...entry.fields },
          styles: [...entry.styles],
          updatedAt: Date.now()
        }
      }
    }
    persistWorkspaceDrafts()
  }

  function getTemplateDraft(templateId: string): SavedTemplateDraft | null {
    return savedTemplateDrafts.value[templateId] ?? null
  }

  const recentTemplateDrafts = computed<SavedTemplateDraft[]>(() =>
    Object.values(savedTemplateDrafts.value).sort((a, b) => b.updatedAt - a.updatedAt)
  )

  const latestTemplateDraft = computed<SavedTemplateDraft | null>(() => recentTemplateDrafts.value[0] ?? null)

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
    composerHandoff.value = null
    savedTemplateDrafts.value = {}
    write(workspaceDraftsKey, null)
  }

  return {
    pending,
    draft,
    persisted,
    composerHandoff,
    savedTemplateDrafts,
    recentTemplateDrafts,
    latestTemplateDraft,
    bindOwner,
    setComposerHandoff,
    consumeComposerHandoff,
    saveTemplateDraft,
    getTemplateDraft,
    setPending,
    saveDraft,
    discardDraft,
    ownedTemplateId,
    reset
  }
})
