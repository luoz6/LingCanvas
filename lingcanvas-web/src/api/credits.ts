import type { ApiCreditBalance, ApiCreditLedgerEntry } from '@/types/api'
import { requestJson } from './http'

export function fetchCreditBalance(): Promise<ApiCreditBalance> {
  return requestJson<ApiCreditBalance>('/api/credits', { auth: true })
}

export function fetchCreditLedger(): Promise<ApiCreditLedgerEntry[]> {
  return requestJson<ApiCreditLedgerEntry[]>('/api/credits/ledger', { auth: true })
}
