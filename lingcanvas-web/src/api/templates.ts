import { requestBlob, requestJson } from './http'
import type { BatchAccepted, BatchDetail, BatchPreview, BatchPreviewInput, BatchSubmission, BatchSummary, CreationPage, CreationTemplate, TemplateModel } from '@/types/templates'

export function listTemplates(signal: AbortSignal) {
  return requestJson<{ items: CreationTemplate[]; demoUnitCredits?: number | null; demoBatchLimit?: number }>('/api/templates', { signal })
}

export function listTemplateModels(templateId: string, version: number, signal: AbortSignal) {
  return requestJson<{ items: TemplateModel[] }>(
    `/api/templates/${encodeURIComponent(templateId)}/models?templateVersion=${version}`,
    { auth: true, signal }
  )
}

export function previewBatch(body: BatchPreviewInput, signal: AbortSignal) {
  return requestJson<BatchPreview>('/api/batches/preview', { method: 'POST', body, auth: true, signal })
}

export function submitBatch(body: BatchSubmission, key: string, signal: AbortSignal) {
  return requestJson<BatchAccepted>('/api/batches', {
    method: 'POST', auth: true, signal, body, headers: { 'Idempotency-Key': key }
  })
}

export function findBatchByRequest(key: string, signal: AbortSignal) {
  return requestJson<BatchAccepted>(`/api/batches/by-request/${encodeURIComponent(key)}`, { auth: true, signal })
}

export function getBatch(batchId: string, signal: AbortSignal) {
  return requestJson<BatchDetail>(`/api/batches/${encodeURIComponent(batchId)}`, { auth: true, signal })
}

export function listBatches(cursor: string | null, signal: AbortSignal) {
  const query = cursor ? `?cursor=${encodeURIComponent(cursor)}` : ''
  return requestJson<CreationPage<BatchSummary>>(`/api/batches${query}`, { auth: true, signal })
}

export function cancelBatch(batchId: string, signal: AbortSignal) {
  return requestJson<BatchDetail>(`/api/batches/${encodeURIComponent(batchId)}/cancel`, {
    method: 'POST', auth: true, rawEmptyBody: true, signal
  })
}

export async function downloadBatch(batchId: string, signal: AbortSignal): Promise<Blob> {
  const blob = await requestBlob(`/api/batches/${encodeURIComponent(batchId)}/archive`, { auth: true, signal })
  const end = new Uint8Array(await blob.slice(Math.max(0, blob.size - 22)).arrayBuffer())
  // The server emits a ZIP end record with no comment only after every entry is complete.
  if (end.length !== 22 || end[0] !== 0x50 || end[1] !== 0x4b || end[2] !== 0x05 || end[3] !== 0x06) {
    throw new Error('Incomplete ZIP')
  }
  return blob
}
