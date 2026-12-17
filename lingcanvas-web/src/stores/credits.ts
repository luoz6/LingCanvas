import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { fetchCreditBalance, fetchCreditLedger } from '@/api/credits'
import type {
  ApiCreditBalance,
  ApiCreditLedgerEntry,
  ApiPurchaseStatus,
  LocalPurchaseRecord,
  PurchaseOrderType
} from '@/types/api'
import { formatApiErrorMessage } from '@/utils/errorMap'

const PURCHASES_KEY_PREFIX = 'lingcanvas.localPurchases.v1.'
const MAX_LOCAL_PURCHASES = 20

export type PendingPurchaseState = 'IN_FLIGHT' | 'UNCERTAIN'

export interface PendingPurchaseSubmission {
  idempotencyKey: string
  templateId?: string
  orderType: PurchaseOrderType
  packageId: string
  packageTitle: string
  packageVersion: number
  campaignId?: string
  priceFen: number
  credits: number
  state: PendingPurchaseState
  createdAt: string
}

export type OrderPaymentHint = 'PAYMENT_IN_FLIGHT' | 'PAID_CONFIRMED' | 'UNCERTAIN' | 'CANCEL_REQUESTED'

export const useCreditsStore = defineStore('credits', () => {
  const balance = ref<ApiCreditBalance | null>(null)
  const balanceLoading = ref(false)
  const balanceError = ref('')

  const ledger = ref<ApiCreditLedgerEntry[]>([])
  const ledgerLoading = ref(false)
  const ledgerError = ref('')

  const localPurchases = ref<LocalPurchaseRecord[]>([])

  // Keyed collection of in-flight / uncertain purchase submissions by idempotencyKey (P1: multi-purchase & mid-flight protection)
  const pendingPurchases = ref<Record<string, PendingPurchaseSubmission>>({})

  // Order-scoped payment confirmation hints persisted across route hops until server reaches terminal state (P2)
  const orderPaymentHints = ref<Record<string, OrderPaymentHint>>({})

  let boundUserId = ''
  let balanceSeq = 0
  let ledgerSeq = 0

  const pendingPurchaseList = computed<PendingPurchaseSubmission[]>(() =>
    Object.values(pendingPurchases.value).sort(
      (a, b) => new Date(b.createdAt).getTime() - new Date(a.createdAt).getTime()
    )
  )

  function bindUser(userId: string): void {
    boundUserId = userId
    localPurchases.value = []
    // Remove the legacy browser history for the account now using server history.
    try {
      localStorage.removeItem(`${PURCHASES_KEY_PREFIX}${userId}`)
    } catch {
      // Account history is still available from the server when storage is blocked.
    }
  }

  function upsertPendingPurchase(submission: PendingPurchaseSubmission): void {
    pendingPurchases.value = {
      ...pendingPurchases.value,
      [submission.idempotencyKey]: submission
    }
  }

  function removePendingPurchase(idempotencyKey: string): void {
    if (!(idempotencyKey in pendingPurchases.value)) return
    const next = { ...pendingPurchases.value }
    delete next[idempotencyKey]
    pendingPurchases.value = next
  }

  function findMatchingPendingPurchase(params: {
    orderType: PurchaseOrderType
    packageId: string
    packageVersion: number
    campaignId?: string
    priceFen: number
  }): PendingPurchaseSubmission | null {
    return (
      pendingPurchaseList.value.find(
        (item) =>
          item.orderType === params.orderType &&
          item.packageId === params.packageId &&
          item.packageVersion === params.packageVersion &&
          (item.campaignId ?? '') === (params.campaignId ?? '') &&
          item.priceFen === params.priceFen
      ) ?? null
    )
  }

  function setOrderPaymentHint(orderNo: string, hint: OrderPaymentHint): void {
    if (!orderNo) return
    orderPaymentHints.value = {
      ...orderPaymentHints.value,
      [orderNo]: hint
    }
  }

  function getOrderPaymentHint(orderNo: string | null | undefined): OrderPaymentHint | null {
    if (!orderNo) return null
    return orderPaymentHints.value[orderNo] ?? null
  }

  function clearOrderPaymentHint(orderNo: string | null | undefined): void {
    if (!orderNo || !(orderNo in orderPaymentHints.value)) return
    const next = { ...orderPaymentHints.value }
    delete next[orderNo]
    orderPaymentHints.value = next
  }

  async function refreshBalance(): Promise<ApiCreditBalance | null> {
    const seq = ++balanceSeq
    balanceLoading.value = true
    balanceError.value = ''
    try {
      const data = await fetchCreditBalance()
      if (seq !== balanceSeq) return balance.value
      balance.value = data
      return data
    } catch (err) {
      if (seq === balanceSeq) {
        balanceError.value = formatApiErrorMessage(err, '暂时无法读取算力余额。')
      }
      return null
    } finally {
      if (seq === balanceSeq) {
        balanceLoading.value = false
      }
    }
  }

  async function refreshLedger(): Promise<ApiCreditLedgerEntry[]> {
    const seq = ++ledgerSeq
    ledgerLoading.value = true
    ledgerError.value = ''
    try {
      const data = await fetchCreditLedger()
      if (seq !== ledgerSeq) return ledger.value
      ledger.value = Array.isArray(data) ? data : []
      return ledger.value
    } catch (err) {
      if (seq === ledgerSeq) {
        ledgerError.value = formatApiErrorMessage(err, '暂时无法读取算力流水。')
      }
      return ledger.value
    } finally {
      if (seq === ledgerSeq) {
        ledgerLoading.value = false
      }
    }
  }

  function recordLocalPurchase(record: LocalPurchaseRecord): void {
    if (!boundUserId) return
    const filtered = localPurchases.value.filter((item) => item.requestId !== record.requestId)
    localPurchases.value = [record, ...filtered].slice(0, MAX_LOCAL_PURCHASES)
  }

  function syncLocalPurchaseFromStatus(status: ApiPurchaseStatus): void {
    if (!boundUserId) return
    const idx = localPurchases.value.findIndex((item) => item.requestId === status.requestId)
    if (idx === -1) return
    const current = localPurchases.value[idx]
    localPurchases.value[idx] = {
      ...current,
      purchaseNo: status.purchaseNo,
      orderNo: status.orderNo,
      amountFen: status.amountFen,
      credits: status.credits,
      orderStatus: status.orderStatus,
      fulfillmentStatus: status.fulfillmentStatus
    }
  }

  function findLocalPurchaseByRequestId(requestId: string): LocalPurchaseRecord | null {
    return localPurchases.value.find((item) => item.requestId === requestId) ?? null
  }

  function findActiveCampaignPurchase(campaignId: string): LocalPurchaseRecord | null {
    return (
      localPurchases.value.find(
        (item) => item.campaignId === campaignId && item.orderStatus !== 'CLOSED'
      ) ?? null
    )
  }

  function reset(): void {
    balanceSeq += 1
    ledgerSeq += 1
    boundUserId = ''
    balance.value = null
    balanceLoading.value = false
    balanceError.value = ''
    ledger.value = []
    ledgerLoading.value = false
    ledgerError.value = ''
    localPurchases.value = []
    pendingPurchases.value = {}
    orderPaymentHints.value = {}
  }

  return {
    balance,
    balanceLoading,
    balanceError,
    ledger,
    ledgerLoading,
    ledgerError,
    localPurchases,
    pendingPurchases,
    pendingPurchaseList,
    orderPaymentHints,
    bindUser,
    upsertPendingPurchase,
    removePendingPurchase,
    findMatchingPendingPurchase,
    setOrderPaymentHint,
    getOrderPaymentHint,
    clearOrderPaymentHint,
    refreshBalance,
    refreshLedger,
    recordLocalPurchase,
    syncLocalPurchaseFromStatus,
    findLocalPurchaseByRequestId,
    findActiveCampaignPurchase,
    reset
  }
})
