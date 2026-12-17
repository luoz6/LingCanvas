import { defineStore } from 'pinia'
import { ref } from 'vue'
import { fetchInbox, markInboxRead, subscribeInbox, type InboxMessage } from '@/api/inbox'
import { ApiError } from '@/api/http'
import { formatApiErrorMessage } from '@/utils/errorMap'

const RECONNECT = [2000,5000,15000]

export const useInboxStore = defineStore('inbox',() => {
  const items = ref<InboxMessage[]>([])
  const unreadCount = ref(0)
  const unreadOnly = ref(false)
  const nextCursor = ref<string | null>(null)
  const loading = ref(false)
  const error = ref('')
  const reading = ref<string>()
  let session: AbortController | undefined
  let stream: AbortController | undefined
  let list: AbortController | undefined
  let timer: number | undefined
  let failures = 0
  let refreshPending = false
  let historyLoaded = false

  function olderThan(message: InboxMessage, boundary: InboxMessage): boolean {
    const time = Date.parse(message.createdAt) - Date.parse(boundary.createdAt)
    return time < 0 || time === 0 && BigInt(message.messageId) < BigInt(boundary.messageId)
  }

  async function load(append = false): Promise<void> {
    if (!session || (append && (!nextCursor.value || loading.value))) return
    if (!append && loading.value) { refreshPending = true; return }
    const current = new AbortController()
    list = current
    loading.value = true
    error.value = ''
    try {
      const result = await fetchInbox(unreadOnly.value,current.signal,append ? nextCursor.value ?? undefined : undefined)
      if (current.signal.aborted) return
      if (append) {
        const known = new Set(items.value.map(item => item.messageId))
        items.value = [...items.value,...result.items.filter(item => !known.has(item.messageId))]
          .sort((left,right) => olderThan(left,right) ? 1 : olderThan(right,left) ? -1 : 0)
        nextCursor.value = result.nextCursor
        historyLoaded = true
      } else {
        const boundary = result.items.at(-1)
        if (historyLoaded && boundary && result.nextCursor) {
          const oldHead = items.value[0]
          const known = new Set(result.items.map(item => item.messageId))
          items.value = [...result.items,...items.value.filter(item =>
            !known.has(item.messageId) && olderThan(item,boundary))]
          // More than one page of new messages can leave a gap before the retained history.
          if (oldHead && olderThan(oldHead,boundary)) nextCursor.value = result.nextCursor
        } else {
          items.value = result.items
          nextCursor.value = result.nextCursor
          historyLoaded = false
        }
      }
      unreadCount.value = result.unreadCount
    } catch (failure) {
      if (!current.signal.aborted) error.value = formatApiErrorMessage(failure,'消息暂时无法读取，请重试。')
    } finally {
      if (!current.signal.aborted) {
        loading.value = false
        if (refreshPending) { refreshPending = false; void load() }
      }
    }
  }

  function filter(value: boolean): void {
    if (unreadOnly.value === value) return
    list?.abort()
    loading.value = false
    refreshPending = false
    historyLoaded = false
    unreadOnly.value = value
    items.value = []
    nextCursor.value = null
    void load()
  }

  async function markRead(message: InboxMessage): Promise<void> {
    const current = session
    if (!current || message.readAt || reading.value) return
    reading.value = message.messageId
    try {
      const result = await markInboxRead(message.messageId,current.signal)
      if (current.signal.aborted) return
      // A listing started before the read can carry stale state.
      list?.abort()
      loading.value = false
      refreshPending = false
      unreadCount.value = result.unreadCount
      items.value = unreadOnly.value
        ? items.value.filter(item => item.messageId !== message.messageId)
        : items.value.map(item => item.messageId === message.messageId ? { ...item, readAt: result.readAt } : item)
      void load()
    } catch (failure) {
      if (!current.signal.aborted) error.value = formatApiErrorMessage(failure,'暂时无法标为已读，请重试。')
    } finally {
      if (!current.signal.aborted) reading.value = undefined
    }
  }

  function schedule(callback: () => void, delay: number): void {
    window.clearTimeout(timer)
    timer = window.setTimeout(callback,delay)
  }

  function poll(): void {
    if (!session || document.hidden) return
    void load()
    schedule(poll,30000)
  }

  async function connect(): Promise<void> {
    stream?.abort()
    const current = new AbortController()
    stream = current
    try {
      await subscribeInbox(current.signal,() => {
        if (current.signal.aborted) return
        void load()
      },() => {
        if (!current.signal.aborted) failures = 0
      })
    } catch (failure) {
      if (current.signal.aborted) return
      if (failure instanceof ApiError && failure.code === 'INBOX_STREAM_DISABLED') {
        schedule(poll,30000)
        return
      }
    }
    if (current.signal.aborted) return
    if (++failures > RECONNECT.length) { poll(); return }
    schedule(() => void connect(),RECONNECT[failures-1])
  }

  function onVisibility(): void {
    window.clearTimeout(timer)
    stream?.abort()
    if (!session || document.hidden) return
    failures = 0
    void load()
    void connect()
  }

  function bind(loggedIn: boolean): void {
    session?.abort()
    session = undefined
    list?.abort()
    stream?.abort()
    window.clearTimeout(timer)
    document.removeEventListener('visibilitychange',onVisibility)
    items.value = []
    nextCursor.value = null
    unreadCount.value = 0
    unreadOnly.value = false
    loading.value = false
    error.value = ''
    reading.value = undefined
    refreshPending = false
    historyLoaded = false
    failures = 0
    if (!loggedIn) return
    session = new AbortController()
    document.addEventListener('visibilitychange',onVisibility)
    onVisibility()
  }

  return { items, unreadCount, unreadOnly, nextCursor, loading, error, reading, load, filter, markRead, bind }
})
