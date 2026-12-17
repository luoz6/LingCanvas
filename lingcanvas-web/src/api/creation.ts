import type {
  ApiModelQuote,
  ApiTaskAccepted,
  ApiTaskView,
  ModelCapabilities,
  TaskSubmitPayload
} from '@/types/api'
import { requestJson } from './http'
import type { CreationAsset, CreationPage, TaskRecipe } from '@/types/templates'

export function fetchModelQuote(
  modelId: string,
  signal?: AbortSignal
): Promise<ApiModelQuote> {
  return requestJson<ApiModelQuote>(`/api/models/${encodeURIComponent(modelId)}/quote`, {
    auth: true,
    signal
  })
}

export function fetchModelCapabilities(modelId: string, signal?: AbortSignal): Promise<ModelCapabilities> {
  return requestJson<ModelCapabilities>(`/api/models/${encodeURIComponent(modelId)}/capabilities`, { auth: true, signal })
}

export function submitCreationTask(
  payload: TaskSubmitPayload,
  idempotencyKey: string
): Promise<ApiTaskAccepted> {
  return requestJson<ApiTaskAccepted>('/api/tasks', {
    method: 'POST',
    auth: true,
    headers: { 'Idempotency-Key': idempotencyKey },
    body: {
      modelId: payload.modelId,
      pricingVersion: payload.pricingVersion,
      prompt: payload.prompt,
      width: payload.width,
      height: payload.height,
      sourceTaskId: payload.sourceTaskId,
      sourcePostId: payload.sourcePostId,
      sourceRevision: payload.sourceRevision,
      routingPolicy: payload.routingPolicy,
      capabilityVersion: payload.capabilityVersion
    }
  })
}

export function fetchTaskRecipe(taskId: string, signal?: AbortSignal): Promise<TaskRecipe> {
  return requestJson<TaskRecipe>(`/api/tasks/${encodeURIComponent(taskId)}/recipe`, { auth: true, signal })
}

export function fetchAssetRecipe(assetId: string, signal?: AbortSignal) {
  return requestJson<{ taskId: string; recipe: TaskRecipe }>(`/api/assets/${encodeURIComponent(assetId)}/recipe`, { auth: true, signal })
}

export function listOwnedAssets(cursor: string | null, signal: AbortSignal) {
  const query = cursor ? `?cursor=${encodeURIComponent(cursor)}` : ''
  return requestJson<CreationPage<CreationAsset>>(`/api/assets${query}`, { auth: true, signal })
}

export function fetchTasks(signal?: AbortSignal): Promise<ApiTaskView[]> {
  return requestJson<ApiTaskView[]>('/api/tasks', { auth: true, signal })
}

export function fetchTaskById(taskId: string, signal?: AbortSignal): Promise<ApiTaskView> {
  return requestJson<ApiTaskView>(`/api/tasks/${encodeURIComponent(taskId)}`, {
    auth: true,
    signal
  })
}

export function cancelTask(taskId: string): Promise<ApiTaskView> {
  return requestJson<ApiTaskView>(`/api/tasks/${encodeURIComponent(taskId)}/cancel`, {
    method: 'POST',
    auth: true,
    rawEmptyBody: true
  })
}
