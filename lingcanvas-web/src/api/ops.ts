import { requestBlob, requestJson } from './http'

export interface OpsIdentity {
  roles: Array<{ role: 'VIEWER' | 'REVIEWER' | 'OPERATOR' | 'FINANCE' | 'AUDITOR'; expiresAt: string | null }>
}

export interface OpsOverviewQuery {
  from?: string
  to?: string
  providerId?: string
  modelId?: string
}

export interface OpsOverview {
  asOf: string
  timezone: string
  from: string
  to: string
  costFromDay: string
  costToDayExclusive: string
  accepted: number | null
  succeeded: number | null
  failed: number | null
  queued: number | null
  waitP95Ms: number | null
  waitSamples: number | null
  unclaimed: number | null
  missingTerminalTime: number | null
  frozenCredits: number | null
  confirmedCostMicros: number | null
  reservedCostMicros: number | null
  unavailableMetrics: string[]
  channel?: { attempts: number; succeeded: number; failed: number; executionP95Ms: number | null; breaker: string | null } | null
}

export interface OpsFilterOption { id: string; name: string }

export function fetchOpsFilters(signal: AbortSignal) {
  return requestJson<{ models: OpsFilterOption[]; providers: OpsFilterOption[] }>('/api/ops/filters', { auth: true, signal })
}

export function fetchOpsIdentity(signal: AbortSignal): Promise<OpsIdentity> {
  return requestJson('/api/ops/me', { auth: true, signal })
}

export function fetchOpsOverview(criteria: OpsOverviewQuery, signal: AbortSignal): Promise<OpsOverview> {
  const query = new URLSearchParams()
  if (criteria.from) query.set('from', criteria.from)
  if (criteria.to) query.set('to', criteria.to)
  if (criteria.providerId) query.set('providerId', criteria.providerId)
  if (criteria.modelId) query.set('modelId', criteria.modelId)
  return requestJson(`/api/ops/overview${query.size ? `?${query}` : ''}`, { auth: true, signal })
}

export type ReviewKind = 'ASSET' | 'POST'
export type ReviewAction = 'APPROVE' | 'REJECT' | 'BLOCK' | 'UNBLOCK'

export interface ReviewItem {
  id: string
  version: number
  status: string
  title: string | null
  submittedAt: string
}

export interface ReviewDetail {
  item: ReviewItem
  canPreview: boolean
  publicReason: string | null
  category: string | null
  tags: string[]
  recipe: { prompt: string; modelId: string; width: number; height: number } | null
  history: Array<{ version: number; decision: string; reviewerId: string; publicReason: string | null; reason: string; at: string }>
  historyTruncated: boolean
  writesEnabled: boolean
}

export interface ReviewInput {
  version: number
  action: ReviewAction
  reason: string
  publicReason: string
}

function reviewPath(kind: ReviewKind, id: string): string {
  return `/api/ops/reviews/${kind}/${encodeURIComponent(id)}`
}

export function fetchReviewQueue(kind: ReviewKind, status: string, cursor: string | null, signal: AbortSignal):
Promise<{ items: ReviewItem[]; nextCursor: string | null }> {
  const query = new URLSearchParams({ kind, status })
  if (cursor) query.set('cursor', cursor)
  return requestJson(`/api/ops/reviews?${query}`, { auth: true, signal })
}

export function fetchReview(kind: ReviewKind, id: string, signal: AbortSignal): Promise<ReviewDetail> {
  return requestJson(reviewPath(kind, id), { auth: true, signal })
}

export function fetchReviewImage(kind: ReviewKind, id: string, version: number, signal: AbortSignal): Promise<Blob> {
  return requestBlob(`${reviewPath(kind, id)}/image?version=${version}`, { auth: true, signal })
}

export function submitReview(kind: ReviewKind, id: string, key: string, input: ReviewInput, signal: AbortSignal):
Promise<{ status: string; version: number }> {
  return requestJson(`${reviewPath(kind, id)}/decision`, {
    auth: true, method: 'POST', headers: { 'Idempotency-Key': key }, body: input, signal
  })
}

export interface OpsTask {
  taskId: string
  batchId: string | null
  modelId: string
  providerId: string | null
  status: string
  costCredits: number
  createdAt: string
  terminalAt: string | null
  publicFailureCode: string | null
  deliveryStatus: string
}

export interface OpsTaskDetail {
  task: OpsTask
  attempts: Array<{
    attemptId: string; attemptNo: number; providerId: string; status: string; createdAt: string
    authorizedAt: string | null; updatedAt: string; nextCheckAt: string | null; slotStatus: string | null
    costStatus: string | null; budgetDay: string | null; estimatedCostMicros: number | null; actualCostMicros: number | null
    decision?: OpsRouteDecision | null
  }>
  ledgerActions: Array<{
    action: string; deltaAvailable: number; deltaFrozen: number; deltaConsumed: number; createdAt: string
  }>
  decision: OpsRouteDecision | null
}

export interface OpsRouteDecision {
  policy: string
  chosenProvider: string
  shadowProvider: string | null
  reasonCode: string
  statsAt: string
  candidates: Array<{
    providerId: string; priority: number; etaMs: number; estimatedMicros: number; errorRate: number
    sampleCount: number; currentLimit: number; availableSlots: number; reason: string
  }>
}

export interface OpsAuditState {
  status: string | null
  version: number | null
  role: string | null
  expiresAt: string | null
  revokedAt: string | null
  hardLimit: number | null
  costCredits: number | null
}

export interface OpsAudit {
  auditId: string
  actorId: string
  action: string
  target: string
  reason: string
  before: OpsAuditState | null
  after: OpsAuditState | null
  result: string
  traceId: string
  createdAt: string
}

export function fetchDiagnostics(section: 'tasks' | 'audit', criteria: Record<string, string>, cursor: string | null, signal: AbortSignal):
Promise<{ items: Array<OpsTask | OpsAudit>; nextCursor: string | null }> {
  const query = new URLSearchParams(criteria)
  if (cursor) query.set('cursor', cursor)
  return requestJson(`/api/ops/${section}?${query}`, { auth: true, signal })
}

export function fetchTaskDiagnostics(taskId: string, signal: AbortSignal): Promise<OpsTaskDetail> {
  return requestJson(`/api/ops/tasks/${encodeURIComponent(taskId)}`, { auth: true, signal })
}

export interface OpsChannel {
  providerId: string
  name: string
  status: string
  version: number
  physicalSlots: number
  hardLimit: number
  currentLimit: number
  occupied: number
  isolated: number
  adapterAvailable: boolean
  adaptive: boolean
  breaker: string | null
  breakerOpenUntil?: string | null
  cooldownUntil: string | null
  remainingBudgetMicros: number | null
  lastSampleAt: string | null
}

export interface OpsModelPrice {
  modelId: string
  name: string
  version: number
  costCredits: number
}

export interface OpsChannels {
  items: OpsChannel[]
  models: OpsModelPrice[]
  writesEnabled: boolean
}

export type OpsChannelCommand =
  | { kind: 'channel'; id: string; input: { version: number; reason: string; enabled: boolean; hardLimit: number } }
  | { kind: 'price'; id: string; input: { version: number; reason: string; costCredits: number } }

export function fetchOpsChannels(signal: AbortSignal): Promise<OpsChannels> {
  return requestJson('/api/ops/channels', { auth: true, signal })
}

export function submitChannelCommand(command: OpsChannelCommand, key: string, signal: AbortSignal):
Promise<{ status: string; version: number }> {
  const path = command.kind === 'channel' ? `/channels/${command.id}` : `/models/${command.id}/prices`
  return requestJson(`/api/ops${path}`, {
    auth: true, method: command.kind === 'channel' ? 'PUT' : 'POST',
    headers: { 'Idempotency-Key': key }, body: command.input, signal
  })
}
