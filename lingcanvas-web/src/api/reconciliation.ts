import { requestJson } from './http'

export type CaseStatus = 'OPEN' | 'CHECKING' | 'RESOLVED' | 'MANUAL'
export type CaseAction = 'recheck' | 'escalate'

export interface Discrepancy {
  id: string
  kind: string
  source: string
  businessId: string
  status: CaseStatus
  version: number
  evidence: Record<string, string>
  createdAt: string
  checkedAt: string | null
  nextCheckAt: string | null
}

export interface CaseDetail {
  item: Discrepancy
  history: { version: number; status: CaseStatus; evidence: Record<string, string>; checkedAt: string }[]
}

const path = '/api/ops/discrepancies'

export function listDiscrepancies(criteria: Record<string, string>, cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams(criteria)
  if (cursor) query.set('cursor', cursor)
  return requestJson<{ items: Discrepancy[]; nextCursor: string | null; writesEnabled: boolean; rechecksEnabled?: boolean }>(
    `${path}?${query}`, { auth: true, signal }
  )
}

export function getDiscrepancy(id: string, signal: AbortSignal) {
  return requestJson<CaseDetail>(`${path}/${encodeURIComponent(id)}`, { auth: true, signal })
}

export function changeDiscrepancy(id: string, action: CaseAction, key: string,
  body: { version: number; reason: string }, signal: AbortSignal) {
  return requestJson<{ caseId: string; status: CaseStatus; version: number }>(
    `${path}/${encodeURIComponent(id)}/${action}`,
    { method: 'POST', auth: true, signal, body, headers: { 'Idempotency-Key': key } }
  )
}
