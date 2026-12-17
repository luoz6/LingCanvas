import type {
  ApiApplication,
  ApiCampaign,
  ApiCreditPackage,
  CampaignCursor
} from '@/types/api'
import { requestJson, requestJsonWithHeaders } from './http'

export function fetchApplications(): Promise<ApiApplication[]> {
  return requestJson<ApiApplication[]>('/api/applications')
}

export function fetchPackages(): Promise<ApiCreditPackage[]> {
  return requestJson<ApiCreditPackage[]>('/api/packages')
}

export interface FetchCampaignsParams {
  limit?: number
  cursor?: CampaignCursor | null
  availableOnly?: boolean
}

export interface CampaignsPageResult {
  items: ApiCampaign[]
  nextCursor: CampaignCursor | null
}

export async function fetchCampaignsPage(
  params: FetchCampaignsParams = {}
): Promise<CampaignsPageResult> {
  const query = new URLSearchParams()
  if (params.limit !== undefined) {
    query.set('limit', String(params.limit))
  }
  if (params.availableOnly) {
    query.set('availableOnly', 'true')
  }
  if (params.cursor) {
    query.set('afterStartAt', params.cursor.afterStartAt)
    query.set('afterCampaignId', params.cursor.afterCampaignId)
  }

  const qs = query.toString()
  const url = qs ? `/api/campaigns?${qs}` : '/api/campaigns'
  const { data, headers } = await requestJsonWithHeaders<ApiCampaign[]>(url)

  const nextStart = headers.get('X-Next-Campaign-Start')
  const nextId = headers.get('X-Next-Campaign-Id')
  const nextCursor =
    nextStart && nextId ? { afterStartAt: nextStart, afterCampaignId: nextId } : null

  return {
    items: Array.isArray(data) ? data : [],
    nextCursor
  }
}
