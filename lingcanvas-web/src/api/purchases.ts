import type {
  ApiPaymentChannels,
  ApiPaymentResult,
  ApiPurchaseAccepted,
  ApiPurchaseHistoryPage,
  ApiPurchaseStatus,
  PurchaseSubmitPayload
} from '@/types/api'
import { ApiError, requestJson } from './http'

export function submitPurchase(
  payload: PurchaseSubmitPayload,
  idempotencyKey: string
): Promise<ApiPurchaseAccepted> {
  const body: Record<string, unknown> = {
    orderType: payload.orderType,
    packageId: payload.packageId,
    campaignId: payload.orderType === 'SECKILL' ? payload.campaignId : null,
    packageVersion: payload.packageVersion
  }
  if (payload.orderType === 'SECKILL' && payload.campaignPriceFen !== undefined) {
    body.campaignPriceFen = payload.campaignPriceFen
  }
  return requestJson<ApiPurchaseAccepted>('/api/purchases', {
    method: 'POST',
    auth: true,
    headers: { 'Idempotency-Key': idempotencyKey },
    body
  })
}

export async function fetchPurchaseStatus(requestId: string): Promise<ApiPurchaseStatus> {
  const result = await requestJson<ApiPurchaseStatus>(`/api/purchases/${encodeURIComponent(requestId)}`, {
    auth: true
  })
  if (result?.requestId !== requestId || typeof result.purchaseNo !== 'string' || typeof result.orderStatus !== 'string') {
    throw new ApiError(503, 'STATUS_UNAVAILABLE', '暂时无法确认购买进度。')
  }
  return result
}

export function fetchPurchaseHistory(cursor: string | null, signal: AbortSignal): Promise<ApiPurchaseHistoryPage> {
  const query = cursor ? `?${new URLSearchParams({ cursor })}` : ''
  return requestJson<ApiPurchaseHistoryPage>(`/api/purchases${query}`, { auth: true, signal })
}

export function fetchPaymentChannels(): Promise<ApiPaymentChannels> {
  return requestJson<ApiPaymentChannels>('/api/payments/channels')
}

export function submitMockPayment(orderNo: string, channel?: 'MOCK' | 'ALIPAY_SANDBOX'): Promise<ApiPaymentResult> {
  // OrderController strictly rejects non-empty payment bodies; omit query for default MOCK channel.
  const query = channel && channel !== 'MOCK' ? `?channel=${encodeURIComponent(channel)}` : ''
  return requestJson<ApiPaymentResult>(`/api/orders/${encodeURIComponent(orderNo)}/payments${query}`, {
    method: 'POST',
    auth: true,
    rawEmptyBody: true
  })
}

export function syncOrderPayment(orderNo: string): Promise<ApiPaymentResult> {
  return requestJson<ApiPaymentResult>(`/api/orders/${encodeURIComponent(orderNo)}/payments/sync`, {
    method: 'POST',
    auth: true,
    rawEmptyBody: true
  })
}

export function cancelOrder(orderNo: string): Promise<void> {
  return requestJson<void>(`/api/orders/${encodeURIComponent(orderNo)}/cancel`, {
    method: 'POST',
    auth: true,
    rawEmptyBody: true
  })
}
