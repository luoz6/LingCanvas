import { defineStore } from 'pinia'
import { onScopeDispose, ref, watch } from 'vue'
import { requestJson } from '@/api/http'
import { references } from '@/inspiration'
import { useAuthStore } from './auth'
import { useUiStore } from './ui'

const key = 'lingcanvas.referenceLikes.v1'
const endpoint = '/api/community/references'
const catalog = new Set(references.map(item => item.id))
type Reaction = { liked: boolean; likeCount: number }

function readLocal(): Set<string> {
  try {
    const ids = JSON.parse(localStorage.getItem(key) ?? '[]')
    if (Array.isArray(ids)) return new Set(ids.filter(id => catalog.has(id)))
  } catch { /* Storage may be blocked. Report on attempted write. */ }
  return new Set()
}

export const useReferenceLikes = defineStore('referenceLikes', () => {
  const auth = useAuthStore()
  const ui = useUiStore()
  const local = ref(readLocal())
  const stats = ref(new Map<string, Reaction>())
  const pending = ref(new Set<string>())
  const loading = ref(false)
  const error = ref('')
  let session = new AbortController()
  let read: AbortController | undefined

  function sync(event: StorageEvent) {
    if (!event.key || event.key === key) local.value = readLocal()
  }
  window.addEventListener('storage', sync)
  onScopeDispose(() => {
    window.removeEventListener('storage', sync)
    session.abort()
    read?.abort()
  })

  async function refresh() {
    if (loading.value || pending.value.size) return
    const current = read = new AbortController()
    loading.value = true
    error.value = ''
    try {
      const rows = await requestJson<(Reaction & { id: string })[]>(endpoint + (auth.isLoggedIn ? '/me' : ''),
        { auth: auth.isLoggedIn, signal: current.signal })
      if (!current.signal.aborted) stats.value = new Map(rows.map(row => [row.id, row]))
    } catch {
      if (!current.signal.aborted) error.value = auth.isLoggedIn ? '暂时无法同步图库点赞。' : '暂时只能查看本机点赞。'
    } finally {
      if (!current.signal.aborted) loading.value = false
    }
  }

  watch(() => auth.session, () => {
    session.abort()
    read?.abort()
    session = new AbortController()
    stats.value.clear()
    pending.value.clear()
    loading.value = false
    void refresh()
  }, { flush: 'sync' })

  function has(id: string) {
    return auth.isLoggedIn ? !!stats.value.get(id)?.liked : local.value.has(id)
  }

  function count(id: string) {
    return (stats.value.get(id)?.likeCount ?? 0) + Number(!auth.isLoggedIn && local.value.has(id))
  }

  function disabled(id: string) {
    return auth.isLoggedIn && (loading.value || !!error.value || pending.value.has(id))
  }

  async function toggle(id: string) {
    if (!catalog.has(id) || disabled(id)) return
    if (!auth.isLoggedIn) {
      const next = readLocal()
      if (!next.delete(id)) next.add(id)
      try {
        localStorage.setItem(key, JSON.stringify([...next]))
        local.value = next
        if (next.has(id)) ui.pushToast('已加入本机喜欢，登录后点赞可计入公开排名', 'success')
      } catch {
        ui.pushToast('无法保存喜欢，请允许使用本地存储。', 'danger')
      }
      return
    }
    const { signal } = session
    pending.value.add(id)
    try {
      const result = await requestJson<Reaction>(endpoint + '/' + id + '/like',
        { method: has(id) ? 'DELETE' : 'PUT', auth: true, signal })
      if (!signal.aborted) stats.value.set(id, result)
    } catch {
      if (!signal.aborted) ui.pushToast('点赞更新失败，请重试。', 'danger')
    } finally {
      if (!signal.aborted) pending.value.delete(id)
    }
  }
  return { has, count, toggle, disabled, refresh, loading, error }
})
