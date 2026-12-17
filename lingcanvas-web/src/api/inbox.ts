import { requestEventStream, requestJson } from './http'

export interface InboxMessage {
  messageId: string
  kind: 'TASK_RESULT' | 'BATCH_RESULT' | 'CREDIT_GRANTED' | 'ASSET_REVIEW' | 'POST_REVIEW'
  title: string
  target: { type: 'TASK' | 'BATCH' | 'ORDER' | 'ASSET'; id: string }
  createdAt: string
  readAt: string | null
}

export function fetchInbox(unreadOnly: boolean, signal: AbortSignal, cursor?: string) {
  const query = new URLSearchParams({ unreadOnly: String(unreadOnly) })
  if (cursor) query.set('cursor',cursor)
  return requestJson<{ items: InboxMessage[]; nextCursor: string | null; unreadCount: number }>(
    `/api/messages?${query}`,{ auth: true, signal })
}

export function markInboxRead(id: string, signal: AbortSignal) {
  return requestJson<{ readAt: string; unreadCount: number }>(
    `/api/messages/${encodeURIComponent(id)}/read`,{ method: 'PUT', auth: true, signal })
}

export async function subscribeInbox(signal: AbortSignal, onHint: () => void, onHeartbeat: () => void): Promise<void> {
  const stream = await requestEventStream('/api/messages/stream',signal)
  const reader = stream.pipeThrough(new TextDecoderStream()).getReader()
  let pending = ''
  let event = ''
  try {
    for (;;) {
      const { value,done } = await reader.read()
      if (done) return
      pending += value
      let end = pending.indexOf('\n')
      while (end !== -1) {
        const line = pending.slice(0,end).replace(/\r$/,'')
        pending = pending.slice(end+1)
        if (line.startsWith(':') && line.slice(1).trim() === 'heartbeat') onHeartbeat()
        else if (line.startsWith('event:')) event = line.slice(6).trim()
        else if (!line) {
          if (event === 'snapshot' || event === 'inbox') onHint()
          event = ''
        }
        end = pending.indexOf('\n')
      }
      if (pending.length > 8192) throw new Error('Inbox stream line exceeded limit')
    }
  } finally {
    try { await reader.cancel() } catch { /* transport already closed */ }
    reader.releaseLock()
  }
}
