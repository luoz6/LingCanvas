import { flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import { useInboxStore } from '@/stores/inbox'

let credentials = 'one'
const json = (value: unknown, status = 200) => new Response(JSON.stringify(value),{ status })
const message = (id: string) => ({ messageId: id, kind: 'TASK_RESULT', title: '单图创作已结束',
  target: { type: 'TASK', id }, createdAt: '2026-12-16T11:00:00Z', readAt: null })

beforeEach(() => {
  setActivePinia(createPinia())
  credentials = 'one'
  configureHttpAuth({ getCredentials: () => ({ code: 'test', token: credentials }), onUnauthorized: vi.fn() })
  vi.spyOn(document,'hidden','get').mockReturnValue(false)
})

afterEach(() => {
  useInboxStore().bind(false)
  vi.restoreAllMocks()
  vi.useRealTimers()
})

it('ignores previous-account messages and refreshes from split SSE frames using header credentials', async () => {
  let resolveOld!: (value: Response) => void
  const oldResponse = new Promise<Response>(resolve => { resolveOld = resolve })
  const sends = new Map<string,ReadableStreamDefaultController<Uint8Array>>()
  const streamSignals = new Map<string,AbortSignal | null | undefined>()
  const listTokens: string[] = []
  const encoder = new TextEncoder()
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url,init) => {
    const token = new Headers(init?.headers).get('token')!
    if (url === '/api/messages/stream') {
      streamSignals.set(token,init?.signal)
      return new Response(new ReadableStream<Uint8Array>({
        start(controller) { sends.set(token,controller) }
      }),{ headers: { 'Content-Type': 'text/event-stream' } })
    }
    listTokens.push(token)
    if (token === 'one') return oldResponse
    return json({ items: [message('12')], nextCursor: null, unreadCount: 1 })
  })
  const inbox = useInboxStore()
  inbox.bind(true)
  await flushPromises()
  credentials = 'two'
  inbox.bind(true)
  expect(streamSignals.get('one')?.aborted).toBe(true)
  expect(inbox.items).toEqual([])
  await flushPromises()
  resolveOld(json({ items: [message('99')], unreadCount: 1 }))
  sends.get('one')!.enqueue(encoder.encode('event: inbox\ndata: {}\n\n'))
  sends.get('two')!.enqueue(encoder.encode('id: 12\r\nevent: in'))
  sends.get('two')!.enqueue(encoder.encode('box\r\ndata: {"messageId":"12"}\r\n\r\n'))
  await flushPromises()
  expect(listTokens).toEqual(['one','two','two'])
  expect(inbox.items.map(item => item.messageId)).toEqual(['12'])
  for (const controller of sends.values()) controller.close()
  await flushPromises()
})

it('falls back to 30 second polling after SSE retries and resumes on visibility', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout','clearTimeout'] })
  let disconnects = 0
  let reads = 0
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url) => {
    if (url === '/api/messages/stream') {
      disconnects++
      return json({ code: 'INBOX_STREAM_UNAVAILABLE' },503)
    }
    reads++
    return json({ items: [], unreadCount: reads, nextCursor: null })
  })
  useInboxStore().bind(true)
  await flushPromises()
  expect(disconnects).toBe(1)
  for (const delay of [2000,5000,15000]) await vi.advanceTimersByTimeAsync(delay)
  expect(disconnects).toBe(4)
  const previous = reads
  await vi.advanceTimersByTimeAsync(30000)
  expect(reads).toBeGreaterThan(previous)
  expect(disconnects).toBe(4)
  document.dispatchEvent(new Event('visibilitychange'))
  await flushPromises()
  expect(disconnects).toBe(5)
})

it('refreshes unread state after marking a message', async () => {
  let readAt: string | null = null
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url,init) => {
    if (url === '/api/messages/stream') return json({ code: 'INBOX_STREAM_DISABLED' },503)
    if (url === '/api/messages/12/read' && init?.method === 'PUT') {
      readAt = '2026-12-16T11:04:00Z'
      return json({ readAt,unreadCount: 0 })
    }
    return json({ items: readAt && String(url).includes('unreadOnly=true') ? [] : [{ ...message('12'),readAt }],
      unreadCount: Number(!readAt),nextCursor: null })
  })
  const inbox = useInboxStore()
  inbox.bind(true)
  await flushPromises()
  inbox.filter(true)
  await flushPromises()
  expect(inbox.unreadCount).toBe(1)
  await inbox.markRead(inbox.items[0])
  await flushPromises()
  expect(inbox.unreadCount).toBe(0)
  expect(inbox.items).toEqual([])
})

it('backs off and polls even when every broken stream sends an initial snapshot', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout','clearTimeout'] })
  let streams = 0
  let lists = 0
  vi.spyOn(globalThis,'fetch').mockImplementation(async url => {
    if (url === '/api/messages/stream') {
      streams++
      return new Response('event: snapshot\ndata: {"unreadCount":0}\n\n',{ headers: { 'Content-Type': 'text/event-stream' } })
    }
    lists++
    return json({ items: [], unreadCount: 0, nextCursor: null })
  })
  useInboxStore().bind(true)
  await flushPromises()
  for (const delay of [2000,5000,15000]) await vi.advanceTimersByTimeAsync(delay)
  expect(streams).toBe(4)
  const beforePolling = lists
  await vi.advanceTimersByTimeAsync(30000)
  expect(streams).toBe(4)
  expect(lists).toBe(beforePolling+1)
})

it('merges pushed and polled first pages without dropping historical rows or their cursor', async () => {
  vi.useFakeTimers({ toFake: ['setTimeout','clearTimeout'] })
  let advancing = false
  let nextHead = [message('5'),message('4')]
  let send!: ReadableStreamDefaultController<Uint8Array>
  const encoder = new TextEncoder()
  const requests = vi.spyOn(globalThis,'fetch').mockImplementation(async url => {
    if (url === '/api/messages/stream') {
      if (advancing) return json({ code: 'INBOX_STREAM_DISABLED' },503)
      return new Response(new ReadableStream<Uint8Array>({ start(controller) { send = controller } }),
        { headers: { 'Content-Type': 'text/event-stream' } })
    }
    const cursor = new URL(String(url),'http://local').searchParams.get('cursor')
    if (cursor === 'previous-head') return json({ items: [message('3'),message('2')], nextCursor: 'older', unreadCount: 5 })
    if (cursor === 'older') return json({ items: [message('1')], nextCursor: null, unreadCount: 6 })
    return json({ items: nextHead, nextCursor: advancing ? 'new-head' : 'previous-head', unreadCount: 6 })
  })
  const inbox = useInboxStore()
  inbox.bind(true)
  await flushPromises()
  await inbox.load(true)
  nextHead = [message('6'),message('5')]
  send.enqueue(encoder.encode('event: inbox\ndata: {"messageId":"6"}\n\n'))
  await flushPromises()
  expect(inbox.items.map(item => item.messageId)).toEqual(['6','5','4','3','2'])
  expect(inbox.nextCursor).toBe('older')
  advancing = true
  send.close()
  document.dispatchEvent(new Event('visibilitychange'))
  await flushPromises()
  await vi.advanceTimersByTimeAsync(30000)
  expect(inbox.items.map(item => item.messageId)).toEqual(['6','5','4','3','2'])
  await inbox.load(true)
  expect(String(requests.mock.calls.at(-1)?.[0])).toContain('cursor=older')
  expect(inbox.items.map(item => item.messageId)).toEqual(['6','5','4','3','2','1'])
  expect(inbox.nextCursor).toBeNull()
})
