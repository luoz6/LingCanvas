<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhCaretDown,
  PhCaretUp,
  PhCheck,
  PhClock,
  PhCoins,
  PhLightning,
  PhReceipt,
  PhShieldCheck,
  PhSpinnerGap,
  PhWarningCircle
} from '@phosphor-icons/vue'
import { ApiError, retryDeadline } from '@/api/http'
import { submitPurchase } from '@/api/purchases'
import CampaignTicket from '@/components/CampaignTicket.vue'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore, type PendingPurchaseSubmission } from '@/stores/credits'
import { useUiStore } from '@/stores/ui'
import type { CampaignViewModel, CreditPackageViewModel } from '@/types/api'
import { describeLedgerEntry, enrichPackage, isCampaignEligibleForPackage } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'
import {
  createIdempotencyKey,
  formatCountdown,
  formatFenToYuan,
  formatLocalDateTime
} from '@/utils/format'

const showcase = import.meta.env.DEV && import.meta.env.MODE === 'showcase'
const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const creationStore = useCreationStore()
const creditsStore = useCreditsStore()
const uiStore = useUiStore()
const route = useRoute()
const router = useRouter()
const batchDraft = useBatchDraftStore()

const returnTemplate = computed(() => batchDraft.ownedTemplateId(route.query.templateId, authStore.session?.userId))

function openPurchaseProgress(requestId: string, templateId?: string): void {
  void router.push({
    path: `/purchases/${encodeURIComponent(requestId)}`,
    query: { templateId: batchDraft.ownedTemplateId(templateId, authStore.session?.userId) }
  })
}

type CreditsTab = 'packages' | 'campaigns' | 'ledger'
const page = ref<HTMLElement | null>(null)
const pageMinHeight = ref<string>()
const activeTab = computed<CreditsTab>(() => {
  if (route.query.tab === 'ledger') return 'ledger'
  if (route.query.tab === 'campaigns') return 'campaigns'
  return 'packages'
})

function chooseTab(tab: CreditsTab): void {
  pageMinHeight.value =
    page.value && window.scrollY > 0
      ? `calc(100dvh - ${Math.floor(page.value.getBoundingClientRect().top)}px)`
      : undefined
  void router.replace({ path: '/credits', query: { templateId: returnTemplate.value, tab } })
}

const ticket = computed(
  () =>
    catalogStore.featuredCampaign ??
    (!catalogStore.campaignsError && catalogStore.visibleCampaigns.find((c) => c.phase === 'UPCOMING'))
)

const offline = computed(() => !!catalogStore.packagesError && !catalogStore.packages.length)
const samplePackages = [
  [201, 990, 100],
  [202, 2990, 350],
  [203, 6990, 900]
].map(([id, priceFen, credits], index) =>
  enrichPackage({ packageId: String(id), priceFen, credits, version: 1 }, index)
)

const displayPackages = computed(() => (offline.value ? samplePackages : catalogStore.packages))

// V2 Live Receipt Selection State (with expired-offer lock: never silently fall back to regular price)
const selectedPackageId = ref<string>('')
const chosenPriceMode = ref<'sale' | 'normal'>('sale')
const userTouchedPriceMode = ref(false)
const chosenCampaignId = ref<string>('')
const hadActiveCampaignSelection = ref(false)
const offerInvalidReason = ref('')

watch(
  displayPackages,
  (list) => {
    if (!list.length) return
    if (!list.some((p) => p.packageId === selectedPackageId.value)) {
      selectedPackageId.value = list[0].packageId
    }
  },
  { immediate: true }
)

const selectedPackage = computed<CreditPackageViewModel | null>(
  () => displayPackages.value.find((p) => p.packageId === selectedPackageId.value) ?? displayPackages.value[0] ?? null
)

// Constraint #3: Strict packageId + packageVersion + credits + ACTIVE + stock + cacheValid matching
const selectedPkgCampaigns = computed<CampaignViewModel[]>(() => {
  if (!selectedPackage.value || offline.value) return []
  return catalogStore.eligibleCampaignsFor(selectedPackage.value.packageId)
})

// If >1 eligible campaigns match the same package, never silently default to the first; require explicit user selection.
const activeSelectedCampaign = computed<CampaignViewModel | null>(() => {
  const list = selectedPkgCampaigns.value
  if (!list.length) return null
  if (list.length === 1) return list[0]
  return list.find((c) => c.campaignId === chosenCampaignId.value) ?? null
})

watch(
  selectedPackageId,
  () => {
    hadActiveCampaignSelection.value = false
    offerInvalidReason.value = ''
    userTouchedPriceMode.value = false
    const list = selectedPkgCampaigns.value
    chosenPriceMode.value = list.length > 0 ? 'sale' : 'normal'
    chosenCampaignId.value = list.length === 1 ? list[0].campaignId : ''
    if (list.length === 1) hadActiveCampaignSelection.value = true
  },
  { immediate: true }
)

watch(selectedPkgCampaigns, (list) => {
  const hadPrevious = hadActiveCampaignSelection.value && chosenPriceMode.value === 'sale'
  const prevId = chosenCampaignId.value
  if (!list.length) {
    if (hadPrevious) {
      chosenCampaignId.value = ''
      offerInvalidReason.value =
        '当前所选限时活动已结束、售罄或状态变更，系统不会自动按原价扣款。如需继续，请手动切换为原价购买。'
      return
    }
    chosenPriceMode.value = 'normal'
    chosenCampaignId.value = ''
    offerInvalidReason.value = ''
    return
  }

  if (list.length === 1) {
    if (hadPrevious && prevId && prevId !== list[0].campaignId) {
      chosenCampaignId.value = ''
      offerInvalidReason.value = '原活动场次已失效，请确认新场次或改用原价购买。'
      return
    }
    chosenCampaignId.value = list[0].campaignId
    if (!userTouchedPriceMode.value || chosenPriceMode.value !== 'normal') {
      chosenPriceMode.value = 'sale'
      hadActiveCampaignSelection.value = true
    }
    offerInvalidReason.value = ''
    return
  }

  // >1 eligible campaigns
  if (!userTouchedPriceMode.value) chosenPriceMode.value = 'sale'
  if (prevId && !list.some((c) => c.campaignId === prevId)) {
    chosenCampaignId.value = ''
    if (hadPrevious) {
      offerInvalidReason.value = '原活动场次已失效，请重新选择一个进行中的活动场次或改用原价购买。'
    }
  }
})

function switchToNormalMode(): void {
  userTouchedPriceMode.value = true
  chosenPriceMode.value = 'normal'
  hadActiveCampaignSelection.value = false
  offerInvalidReason.value = ''
}

function switchToSaleMode(): void {
  userTouchedPriceMode.value = true
  chosenPriceMode.value = 'sale'
  offerInvalidReason.value = ''
  if (selectedPkgCampaigns.value.length === 1) {
    chosenCampaignId.value = selectedPkgCampaigns.value[0].campaignId
    hadActiveCampaignSelection.value = true
  }
}

function chooseCampaignSession(campaignId: string): void {
  chosenCampaignId.value = campaignId
  chosenPriceMode.value = 'sale'
  hadActiveCampaignSelection.value = true
  offerInvalidReason.value = ''
}

const receiptUsesCampaign = computed(
  () => chosenPriceMode.value === 'sale' && !offerInvalidReason.value && activeSelectedCampaign.value !== null
)
const receiptNeedsCampaignChoice = computed(
  () => chosenPriceMode.value === 'sale' && !offerInvalidReason.value && selectedPkgCampaigns.value.length > 1 && !activeSelectedCampaign.value
)
const receiptBlocked = computed(() => Boolean(offerInvalidReason.value) || receiptNeedsCampaignChoice.value)
const receiptPayableFen = computed(() => {
  if (!selectedPackage.value) return 0
  return receiptUsesCampaign.value && activeSelectedCampaign.value
    ? activeSelectedCampaign.value.priceFen
    : selectedPackage.value.priceFen
})
const receiptDiscountFen = computed(() => {
  if (!selectedPackage.value || !receiptUsesCampaign.value || !activeSelectedCampaign.value) return 0
  return Math.max(0, selectedPackage.value.priceFen - activeSelectedCampaign.value.priceFen)
})

interface PackagePricePresentation {
  eligible: CampaignViewModel[]
  displayPriceFen: number
  crossedPriceFen: number | null
  multiSessionUnpicked: boolean
  badgeText: string | null
  badgeTone: 'success' | 'info' | null
  unitText: string
}

function getPackagePresentation(pkg: CreditPackageViewModel): PackagePricePresentation {
  const eligible = offline.value ? [] : catalogStore.eligibleCampaignsFor(pkg.packageId)
  const isSelected = selectedPackage.value?.packageId === pkg.packageId
  const forcedNormal = isSelected && chosenPriceMode.value === 'normal'

  if (!forcedNormal && eligible.length === 1) {
    const camp = eligible[0]
    return {
      eligible,
      displayPriceFen: camp.priceFen,
      crossedPriceFen: pkg.priceFen,
      multiSessionUnpicked: false,
      badgeText: '限时优惠',
      badgeTone: 'success',
      unitText: `约 ¥${(camp.priceFen / pkg.credits / 10).toFixed(2)}/张`
    }
  }

  if (!forcedNormal && eligible.length > 1) {
    const picked = isSelected ? activeSelectedCampaign.value : null
    if (picked) {
      return {
        eligible,
        displayPriceFen: picked.priceFen,
        crossedPriceFen: pkg.priceFen,
        multiSessionUnpicked: false,
        badgeText: '限时优惠',
        badgeTone: 'success',
        unitText: `约 ¥${(picked.priceFen / pkg.credits / 10).toFixed(2)}/张`
      }
    }
    return {
      eligible,
      displayPriceFen: eligible[0].priceFen,
      crossedPriceFen: pkg.priceFen,
      multiSessionUnpicked: true,
      badgeText: `${eligible.length} 场限时活动`,
      badgeTone: 'success',
      unitText: '请在右侧选场次'
    }
  }

  return {
    eligible,
    displayPriceFen: pkg.priceFen,
    crossedPriceFen: null,
    multiSessionUnpicked: false,
    badgeText: pkg.recommended ? '最受欢迎' : null,
    badgeTone: pkg.recommended ? 'info' : null,
    unitText: `约 ¥${(pkg.priceFen / pkg.credits / 10).toFixed(2)}/张`
  }
}

function selectPackageRow(pkg: CreditPackageViewModel): void {
  selectedPackageId.value = pkg.packageId
  userTouchedPriceMode.value = false
  offerInvalidReason.value = ''
  const eligible = offline.value ? [] : catalogStore.eligibleCampaignsFor(pkg.packageId)
  chosenPriceMode.value = eligible.length > 0 ? 'sale' : 'normal'
  chosenCampaignId.value = eligible.length === 1 ? eligible[0].campaignId : ''
  hadActiveCampaignSelection.value = eligible.length === 1
}

function openPackageQuickBuy(pkg: CreditPackageViewModel): void {
  if (offline.value || catalogStore.packagesError || catalogStore.packagesLoading) return
  const wasSelected = selectedPackageId.value === pkg.packageId
  if (!wasSelected) selectPackageRow(pkg)
  const eligible = catalogStore.eligibleCampaignsFor(pkg.packageId)
  if (chosenPriceMode.value === 'sale' && eligible.length === 1) {
    openCampaignConfirm(eligible[0])
    return
  }
  if (chosenPriceMode.value === 'sale' && eligible.length > 1) {
    if (activeSelectedCampaign.value) {
      openCampaignConfirm(activeSelectedCampaign.value)
    } else {
      uiStore.pushToast('当前套餐有多场限时活动，请在右侧订单卡片明确选择场次。', 'neutral')
    }
    return
  }
  openNormalConfirm(pkg)
}

function submitFromReceipt(): void {
  if (!selectedPackage.value || offline.value || receiptBlocked.value) return
  if (receiptUsesCampaign.value && activeSelectedCampaign.value) {
    openCampaignConfirm(activeSelectedCampaign.value)
  } else {
    openNormalConfirm(selectedPackage.value)
  }
}

const ledgerFilter = computed(() => {
  const { task, order } = route.query
  if (typeof task === 'string' && /^\d+$/.test(task)) return { type: 'TASK', id: task }
  if (typeof order === 'string' && /^\d+$/.test(order)) return { type: 'ORDER', id: order }
  return null
})
const entries = computed(() =>
  creditsStore.ledger.filter(
    (item) => !ledgerFilter.value || (ledgerFilter.value.type === item.bizType && ledgerFilter.value.id === item.bizId)
  )
)

let ticker: number | null = null
const refreshed = ref(false)
let refreshFeedbackTimer: number | undefined
let disposed = false

const confirmTarget = ref<{
  orderType: 'NORMAL' | 'SECKILL'
  title: string
  credits: number
  priceFen: number
  previousPriceFen?: number
  packageId: string
  packageVersion: number
  campaignId?: string
  idempotencyKey: string
  hasLowerCampaignAvailable?: boolean
  lowerCampaignPriceFen?: number
} | null>(null)
const purchaseError = ref<{ code?: string; message: string; existingRequestId?: string } | null>(null)
const submittingPurchase = ref(false)
const checkingPendingKey = ref<string | null>(null)
const retryingPendingKey = ref<string | null>(null)
const expandedLedgerIds = ref<Record<string, boolean>>({})

const showBalanceSkeleton = computed(() => creditsStore.balanceLoading || creditsStore.balance === null)

function refreshOffers(): void {
  if (!document.hidden && catalogStore.rawCampaigns.length <= 100 && !submittingPurchase.value && !confirmTarget.value) {
    void catalogStore.loadCampaigns()
  }
}

async function refreshCampaigns(): Promise<void> {
  if (catalogStore.campaignsLoading || catalogStore.campaignsLoadingMore) return
  window.clearTimeout(refreshFeedbackTimer)
  refreshed.value = false
  await catalogStore.loadCampaigns()
  if (disposed || catalogStore.campaignsError) return
  refreshed.value = true
  refreshFeedbackTimer = window.setTimeout(() => {
    refreshed.value = false
  }, 1800)
}

onMounted(() => {
  catalogStore.refreshClock()
  void catalogStore.loadPackages()
  void catalogStore.loadCampaigns()
  if (authStore.isLoggedIn) {
    void creditsStore.refreshBalance()
    if (activeTab.value === 'ledger') void creditsStore.refreshLedger()
  }
  ticker = window.setInterval(refreshOffers, 30000)
  document.addEventListener('visibilitychange', refreshOffers)
})

onBeforeUnmount(() => {
  disposed = true
  window.clearTimeout(refreshFeedbackTimer)
  document.removeEventListener('visibilitychange', refreshOffers)
  if (ticker !== null) window.clearInterval(ticker)
})

watch(activeTab, (tab) => {
  if (tab === 'ledger' && authStore.isLoggedIn) void creditsStore.refreshLedger()
  if (tab === 'campaigns' && (catalogStore.campaignsError || !catalogStore.visibleCampaigns.length)) {
    void catalogStore.loadCampaigns()
  }
})

watch(
  () => authStore.session,
  (session) => {
    confirmTarget.value = null
    purchaseError.value = null
    submittingPurchase.value = false
    checkingPendingKey.value = null
    retryingPendingKey.value = null
    expandedLedgerIds.value = {}
    if (session) {
      void creditsStore.refreshBalance()
      if (activeTab.value === 'ledger') {
        void creditsStore.refreshLedger()
      }
    }
  }
)

function resumePurchase(id: string, campaign: boolean): void {
  void nextTick(() => {
    if (disposed || !authStore.isLoggedIn) return
    catalogStore.refreshClock()
    const offer = catalogStore.visibleCampaigns.find((c) => c.campaignId === id)
    const pkg = catalogStore.packagesById[id]
    if (campaign && offer?.phase === 'ACTIVE' && !catalogStore.campaignsError) openCampaignConfirm(offer)
    else if (!campaign && pkg && !catalogStore.packagesError) openNormalConfirm(pkg)
    else uiStore.pushToast('该选项已不可用，请重新选择。', 'warning')
  })
}

function openNormalConfirm(pkg: CreditPackageViewModel): void {
  purchaseError.value = null
  if (!authStore.isLoggedIn && !showcase) {
    uiStore.openLoginModal('登录后核对套餐和金额，确认后再下单。', () => resumePurchase(pkg.packageId, false))
    return
  }
  const existing = creditsStore.findMatchingPendingPurchase({
    orderType: 'NORMAL',
    packageId: pkg.packageId,
    packageVersion: pkg.version,
    priceFen: pkg.priceFen
  })
  const lowerOffer = catalogStore.eligibleCampaignsFor(pkg.packageId)[0]
  confirmTarget.value = {
    orderType: 'NORMAL',
    title: pkg.title,
    credits: pkg.credits,
    priceFen: pkg.priceFen,
    packageId: pkg.packageId,
    packageVersion: pkg.version,
    idempotencyKey: existing?.idempotencyKey ?? createIdempotencyKey('PUR'),
    hasLowerCampaignAvailable: Boolean(lowerOffer),
    lowerCampaignPriceFen: lowerOffer?.priceFen
  }
}

function openCampaignConfirm(camp: CampaignViewModel): void {
  if (camp.phase !== 'ACTIVE' || camp.admissionAvailable === false || camp.available <= 0) return
  purchaseError.value = null
  if (!authStore.isLoggedIn && !showcase) {
    uiStore.openLoginModal('登录后核对活动价，确认后再下单。', () => resumePurchase(camp.campaignId, true))
    return
  }
  const existing = creditsStore.findMatchingPendingPurchase({
    orderType: 'SECKILL',
    packageId: camp.packageId,
    packageVersion: camp.packageVersion,
    campaignId: camp.campaignId,
    priceFen: camp.priceFen
  })
  confirmTarget.value = {
    orderType: 'SECKILL',
    title: camp.title,
    credits: camp.credits,
    priceFen: camp.priceFen,
    packageId: camp.packageId,
    packageVersion: camp.packageVersion,
    campaignId: camp.campaignId,
    idempotencyKey: existing?.idempotencyKey ?? createIdempotencyKey('SEC')
  }
}

async function submitPurchaseRequest(target: PendingPurchaseSubmission, fromModal: boolean): Promise<void> {
  const session = authStore.session
  if (!session) return
  const existing = creditsStore.pendingPurchases[target.idempotencyKey]
  const hadUncertainPrior = Boolean(existing?.verifyBeforeRetry)
  if (existing?.state === 'CONFLICT') {
    openPurchaseProgress(target.idempotencyKey, target.templateId)
    return
  }
  const waitMs = (existing?.retryAt ?? 0) - Date.now()
  if (waitMs > 0) {
    const message = `请在 ${Math.ceil(waitMs / 1000)} 秒后按原请求号重试。`
    if (fromModal) {
      purchaseError.value = {
        code: 'CAMPAIGN_BUSY',
        message,
        existingRequestId: hadUncertainPrior ? target.idempotencyKey : undefined
      }
    } else {
      uiStore.pushToast(message, 'warning')
    }
    return
  }
  if (existing?.state === 'IN_FLIGHT') {
    const msg = '该套餐下单请求正在处理中，请等待返回结果，切勿重复下单。'
    if (fromModal) {
      purchaseError.value = { code: 'IN_FLIGHT', message: msg }
    } else {
      uiStore.pushToast(msg, 'warning')
    }
    return
  }

  creditsStore.upsertPendingPurchase({ ...target, verifyBeforeRetry: existing?.verifyBeforeRetry, state: 'IN_FLIGHT' })

  if (existing?.verifyBeforeRetry) {
    try {
      const status = await creditsStore.queryPurchaseStatus(target.idempotencyKey)
      if (authStore.session !== session) return
      creditsStore.syncLocalPurchaseFromStatus(status)
      if (!disposed) openPurchaseProgress(status.requestId, target.templateId)
      return
    } catch (err) {
      if (authStore.session !== session) return
      if (!(err instanceof ApiError) || err.status !== 404) {
        creditsStore.upsertPendingPurchase(existing)
        const message = formatApiErrorMessage(err, '暂时无法核对原购买，请稍后按原请求号查询。')
        if (fromModal) purchaseError.value = { message }
        else uiStore.pushToast(message, 'warning')
        return
      }
    }
  }

  try {
    const accepted = await submitPurchase(
      {
        orderType: target.orderType,
        packageId: target.packageId,
        campaignId: target.orderType === 'SECKILL' ? (target.campaignId ?? null) : null,
        packageVersion: target.packageVersion,
        campaignPriceFen: target.orderType === 'SECKILL' ? target.priceFen : undefined
      },
      target.idempotencyKey
    )
    if (authStore.session !== session) return

    creditsStore.removePendingPurchase(target.idempotencyKey)

    creditsStore.recordLocalPurchase({
      requestId: accepted.requestId,
      purchaseNo: accepted.purchaseNo,
      orderNo: null,
      orderType: target.orderType,
      packageId: target.packageId,
      packageTitle: target.packageTitle,
      campaignId: target.campaignId,
      amountFen: target.priceFen,
      credits: target.credits,
      orderStatus: 'SUBMITTED',
      fulfillmentStatus: 'NONE',
      createdAt: new Date().toISOString()
    })

    if (disposed) return
    if (fromModal) confirmTarget.value = null
    openPurchaseProgress(accepted.requestId, target.templateId)
  } catch (err) {
    if (authStore.session !== session) return
    if (err instanceof ApiError && err.status === 429) {
      creditsStore.upsertPendingPurchase({
        ...target,
        state: 'UNCERTAIN',
        retryAt: retryDeadline(err.retryAfter),
        verifyBeforeRetry: existing?.verifyBeforeRetry ?? false
      })
      const message = '当前请求较多，已保留原请求号。可先查单，稍后按原请求号重试。'
      if (fromModal) purchaseError.value = { code: err.code, message }
      else uiStore.pushToast(message, 'warning')
      return
    }
    const uncertain = !(err instanceof ApiError) || err.isNetworkError || err.status >= 500

    if (uncertain) {
      if (err instanceof ApiError && err.code === 'CAMPAIGN_ADMISSION_UNAVAILABLE' && target.campaignId) {
        catalogStore.pauseCampaign(target.campaignId)
        void catalogStore.loadCampaigns()
      }
      creditsStore.upsertPendingPurchase({ ...target, state: 'UNCERTAIN', verifyBeforeRetry: true })
      const msg = formatApiErrorMessage(
        err,
        '暂时无法确认下单结果，已保留原请求号。请勿更换请求号重复下单，可直接查单或按原请求号重试。'
      )
      if (fromModal) {
        purchaseError.value = { code: 'UNCERTAIN', message: msg }
      } else {
        uiStore.pushToast(msg, 'warning')
      }
      return
    }

    if (err.status === 409 && err.code === 'IDEMPOTENCY_CONFLICT') {
      creditsStore.upsertPendingPurchase({ ...target, state: 'CONFLICT' })
      const message = formatApiErrorMessage(err)
      if (fromModal) purchaseError.value = { code: err.code, message, existingRequestId: target.idempotencyKey }
      else openPurchaseProgress(target.idempotencyKey, target.templateId)
      return
    }

    // V9.2 C03: If this key previously had an unknown outcome (lost response / 5xx), a subsequent
    // 4xx refusal (e.g. SOLD_OUT or PRICE_CHANGED after a transient pre-check 404) does NOT prove
    // the earlier submission rolled back. Retain the pending record and lookup link with bounded
    // backoff, and NEVER auto-rotate idempotencyKey.
    if (hadUncertainPrior) {
      const backoffMs = Math.max(3000, retryDeadline(err.retryAfter) - Date.now())
      creditsStore.upsertPendingPurchase({
        ...target,
        state: 'UNCERTAIN',
        verifyBeforeRetry: true,
        retryAt: Date.now() + backoffMs
      })
      if (err.status === 409 && err.code === 'PRICE_CHANGED') {
        void Promise.all([catalogStore.loadPackages(), catalogStore.loadCampaigns()])
      } else if (err.status === 409 && (err.code === 'CAMPAIGN_SOLD_OUT' || err.code === 'CAMPAIGN_NOT_OPEN')) {
        void catalogStore.loadCampaigns()
      }
      const uncertainMsg =
        err.status === 409 && err.code === 'PRICE_CHANGED'
          ? '价格已变动，但原请求结果仍未核实。已保留原请求号与核对入口，请先查询原购买，切勿直接换键重复下单。'
          : '本次重试未受理，但原请求结果仍未核实。已保留原请求号与核对入口，请稍后核对原购买结果。'
      if (fromModal) {
        purchaseError.value = {
          code: err.code ?? 'UNCERTAIN',
          message: uncertainMsg,
          existingRequestId: target.idempotencyKey
        }
      } else {
        uiStore.pushToast(uncertainMsg, 'warning')
      }
      return
    }

    creditsStore.removePendingPurchase(target.idempotencyKey)

    if (err.status === 409 && err.code === 'PRICE_CHANGED') {
      await Promise.all([catalogStore.loadPackages(), catalogStore.loadCampaigns()])
      if (authStore.session !== session || disposed) return
      if (fromModal && confirmTarget.value?.idempotencyKey !== target.idempotencyKey) return
      if (fromModal && confirmTarget.value) {
        if (target.orderType === 'SECKILL' && target.campaignId) {
          const latestCamp = catalogStore.visibleCampaigns.find((c) => c.campaignId === target.campaignId)
          if (latestCamp) {
            confirmTarget.value = {
              ...confirmTarget.value,
              previousPriceFen: target.priceFen,
              priceFen: latestCamp.priceFen,
              credits: latestCamp.credits,
              packageVersion: latestCamp.packageVersion,
              idempotencyKey: createIdempotencyKey('SEC')
            }
            purchaseError.value = {
              code: 'PRICE_CHANGED',
              message: `活动价格已由 ${formatFenToYuan(target.priceFen)} 更新为 ${formatFenToYuan(latestCamp.priceFen)}，请核对新金额后再次确认。`
            }
            return
          }
        } else {
          const latestPkg = catalogStore.packagesById[target.packageId]
          if (latestPkg) {
            confirmTarget.value = {
              ...confirmTarget.value,
              previousPriceFen: target.priceFen,
              priceFen: latestPkg.priceFen,
              credits: latestPkg.credits,
              packageVersion: latestPkg.version,
              idempotencyKey: createIdempotencyKey('PUR')
            }
            purchaseError.value = {
              code: 'PRICE_CHANGED',
              message: `套餐价格已由 ${formatFenToYuan(target.priceFen)} 更新为 ${formatFenToYuan(latestPkg.priceFen)}，请核对新金额后再次确认。`
            }
            return
          }
        }
      }
    }

    if (err.status === 409 && err.code === 'ALREADY_RESERVED' && target.campaignId) {
      const local = creditsStore.findActiveCampaignPurchase(target.campaignId)
      if (fromModal) {
        purchaseError.value = {
          code: 'ALREADY_RESERVED',
          message: '你已有本场活动订单正在处理中。',
          existingRequestId: local?.requestId
        }
      } else {
        uiStore.pushToast('你已有本场活动订单正在处理中。', 'warning')
      }
      return
    }

    if (err.status === 409 && (err.code === 'CAMPAIGN_SOLD_OUT' || err.code === 'CAMPAIGN_NOT_OPEN')) {
      void catalogStore.loadCampaigns()
    }

    const msg = formatApiErrorMessage(err, '购买受理失败，请稍后重试。')
    if (fromModal) {
      purchaseError.value = { code: err.code, message: msg }
    } else {
      uiStore.pushToast(msg, 'danger')
    }
  }
}

async function handleConfirmPurchase(): Promise<void> {
  if (showcase) {
    confirmTarget.value = null
    return
  }
  if (!confirmTarget.value || submittingPurchase.value) return
  const selected = confirmTarget.value
  if (selected.orderType === 'SECKILL' && !creditsStore.pendingPurchases[selected.idempotencyKey]) {
    catalogStore.refreshClock()
    const live = catalogStore.visibleCampaigns.find((c) => c.campaignId === selected.campaignId)
    const livePkg = catalogStore.packagesById[selected.packageId]
    const strictInvalid =
      !live ||
      live.phase !== 'ACTIVE' ||
      live.admissionAvailable === false ||
      live.available <= 0 ||
      live.priceFen !== selected.priceFen ||
      live.packageVersion !== selected.packageVersion ||
      live.credits !== selected.credits ||
      catalogStore.campaignsError ||
      (livePkg && !isCampaignEligibleForPackage(live, livePkg, !catalogStore.campaignsError))
    if (strictInvalid) {
      confirmTarget.value = null
      uiStore.pushToast('活动已结束、售罄或报价有变，请重新选择。', 'warning')
      void catalogStore.loadCampaigns()
      return
    }
  }
  const session = authStore.session
  purchaseError.value = null
  submittingPurchase.value = true
  try {
    const target = confirmTarget.value
    const existing = creditsStore.pendingPurchases[target.idempotencyKey]
    await submitPurchaseRequest(
      {
        idempotencyKey: target.idempotencyKey,
        templateId: existing?.templateId ?? returnTemplate.value,
        orderType: target.orderType,
        packageId: target.packageId,
        packageTitle: target.title,
        packageVersion: target.packageVersion,
        campaignId: target.campaignId,
        priceFen: target.priceFen,
        credits: target.credits,
        state: 'IN_FLIGHT',
        createdAt: existing?.createdAt ?? new Date().toISOString()
      },
      true
    )
  } finally {
    if (authStore.session === session) submittingPurchase.value = false
  }
}

async function handleCheckPendingPurchase(pending: PendingPurchaseSubmission): Promise<void> {
  const session = authStore.session
  if (!session || pending.state === 'IN_FLIGHT') return
  checkingPendingKey.value = pending.idempotencyKey
  try {
    const status = await creditsStore.queryPurchaseStatus(pending.idempotencyKey)
    if (authStore.session !== session) return
    creditsStore.syncLocalPurchaseFromStatus(status)
    if (disposed) return
    uiStore.pushToast('已核对到原购买记录，正在前往订单进度页。', 'success')
    openPurchaseProgress(status.requestId, pending.templateId)
  } catch (err) {
    if (authStore.session !== session) return
    if (err instanceof ApiError && err.status === 404) {
      uiStore.pushToast('暂未找到订单，请稍后核对或按原请求号重试。', 'neutral')
    } else {
      uiStore.pushToast(formatApiErrorMessage(err, '暂时无法核对结果，请稍后再试。'), 'warning')
    }
  } finally {
    if (checkingPendingKey.value === pending.idempotencyKey) {
      checkingPendingKey.value = null
    }
  }
}

async function handleRetryPendingPurchase(pending: PendingPurchaseSubmission): Promise<void> {
  if (pending.state !== 'UNCERTAIN') return
  retryingPendingKey.value = pending.idempotencyKey
  try {
    await submitPurchaseRequest(pending, false)
  } finally {
    if (retryingPendingKey.value === pending.idempotencyKey) {
      retryingPendingKey.value = null
    }
  }
}

function handleDismissPendingPurchase(pending: PendingPurchaseSubmission): void {
  if (pending.state === 'IN_FLIGHT') return
  creditsStore.removePendingPurchase(pending.idempotencyKey)
  uiStore.pushToast('已清除未确认购买提示。', 'neutral')
}

function toggleLedgerRow(ledgerId: string): void {
  expandedLedgerIds.value[ledgerId] = !expandedLedgerIds.value[ledgerId]
}

function campaignStartCountdown(camp: CampaignViewModel): string {
  const diff = new Date(camp.startAt).getTime() - catalogStore.clockMs + 999
  return formatCountdown(diff)
}
</script>

<template>
  <main ref="page" class="page-container credits-page" :style="{ minHeight: pageMinHeight }">
    <RouterLink
      v-if="returnTemplate"
      class="btn btn-ghost btn-sm return-draft-link"
      :to="{ path: '/create', query: { templateId: returnTemplate } }"
    >
      ← 返回模板草稿
    </RouterLink>

    <div class="page-header credits-header">
      <div>
        <h1 class="page-title">算力中心</h1>
        <p class="page-subtitle">透明计费 · 生成失败或取消排队自动全额返还算力</p>
      </div>
      <div class="header-actions">
        <RouterLink :to="{ name: 'purchase-history', query: { templateId: returnTemplate } }" class="btn btn-secondary btn-sm">
          <PhReceipt :size="15" />
          <span>购买记录</span>
        </RouterLink>
        <RouterLink v-if="creationStore.promptDraft.trim()" to="/create" class="btn btn-secondary btn-sm">
          <span>返回创作草稿</span>
          <PhArrowRight :size="14" />
        </RouterLink>
      </div>
    </div>

    <!-- Pending Purchase Recovery Banner -->
    <section
      v-if="authStore.isLoggedIn && creditsStore.pendingPurchaseList.length > 0"
      id="pending-purchases"
      class="pending-purchase-list"
      aria-label="未确认购买请求恢复"
    >
      <div
        v-for="pending in creditsStore.pendingPurchaseList"
        :key="pending.idempotencyKey"
        class="pending-purchase-banner notice-banner"
        :class="pending.state === 'IN_FLIGHT' ? 'info' : 'warning'"
        role="alert"
      >
        <div class="pending-purchase-body">
          <div class="pending-purchase-head">
            <PhSpinnerGap v-if="pending.state === 'IN_FLIGHT'" :size="18" class="icon-spin" />
            <PhWarningCircle v-else :size="18" weight="fill" />
            <strong>
              {{
                pending.state === 'IN_FLIGHT'
                  ? '购买请求正在处理中，请勿重复下单'
                  : pending.state === 'CONFLICT'
                    ? '原请求号已有购买记录'
                    : '已保留原购买请求号'
              }}
            </strong>
          </div>
          <p class="pending-purchase-desc tabular-nums">
            {{ pending.packageTitle }}（{{ formatFenToYuan(pending.priceFen) }} · {{ pending.credits }} 点）· 请求号
            <span class="mono">{{ pending.idempotencyKey }}</span>
          </p>
          <div v-if="pending.state !== 'IN_FLIGHT'" class="pending-purchase-actions">
            <button
              type="button"
              class="btn btn-secondary btn-sm"
              :disabled="checkingPendingKey === pending.idempotencyKey || retryingPendingKey === pending.idempotencyKey"
              @click="handleCheckPendingPurchase(pending)"
            >
              {{ checkingPendingKey === pending.idempotencyKey ? '查询中…' : '查询原请求进度' }}
            </button>
            <button
              v-if="pending.state === 'UNCERTAIN'"
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="retryingPendingKey === pending.idempotencyKey || checkingPendingKey === pending.idempotencyKey"
              @click="handleRetryPendingPurchase(pending)"
            >
              {{ retryingPendingKey === pending.idempotencyKey ? '重试中…' : '按原请求号安全重试' }}
            </button>
            <button type="button" class="btn btn-ghost btn-sm" @click="handleDismissPendingPurchase(pending)">
              清除提示
            </button>
          </div>
        </div>
      </div>
    </section>

    <!-- Proposal 1 Screen 09: Clean Mercury / Tremor Light Fintech Split -->
    <div class="finance-grid">
      <div class="finance-main">
        <!-- V2 Warm Prism Balance Card (.balance-panel kept mounted for test contract) -->
        <section class="balance-panel" aria-label="算力余额概览">
          <img :src="'/welcome/hero-prism.jpg'" alt="" class="wallet-prism" aria-hidden="true" />
          <div class="account-top">
            <span class="account-label">当前可用算力</span>
            <button
              v-if="authStore.isLoggedIn"
              type="button"
              class="btn btn-secondary btn-sm ledger-jump"
              @click="chooseTab('ledger')"
            >
              查看流水 ↗
            </button>
          </div>

          <div v-if="!authStore.isLoggedIn" class="account-guest">
            <p>登录后查看当前可用、冻结与累计到账算力明细</p>
            <button type="button" class="btn btn-primary btn-sm" @click="uiStore.openLoginModal('登录后查看你的算力余额。')">
              立即登录
            </button>
          </div>
          <div v-else-if="creditsStore.balanceError" class="account-error">
            <span>{{ creditsStore.balanceError }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="creditsStore.refreshBalance()">重试</button>
          </div>
          <template v-else>
            <div class="account-main tabular-nums">
              <div v-if="showBalanceSkeleton" class="skeleton account-skeleton" />
              <template v-else>
                <div class="avail-line">
                  <b class="avail-num">{{ creditsStore.balance!.available }}</b>
                  <span class="avail-unit">点</span>
                </div>
                <span class="frozen-pill">
                  {{ creditsStore.balance!.frozen > 0 ? `另有 ${creditsStore.balance!.frozen} 点冻结中` : '当前无冻结算力' }}
                </span>
              </template>
            </div>
            <div v-if="!showBalanceSkeleton" class="account-sub tabular-nums">
              <span>累计到账 {{ creditsStore.balance!.granted }} 点 · 累计消费 {{ creditsStore.balance!.consumed }} 点</span>
            </div>
          </template>
        </section>

        <CampaignTicket v-if="ticket" :offer="ticket" :overview="activeTab === 'campaigns'" @buy="openCampaignConfirm" />

        <!-- Persistent Tabs Bar -->
        <div class="credits-nav">
          <div class="tabs-bar" role="tablist" aria-label="算力中心" :data-active="activeTab">
            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'packages'"
              class="tab-btn"
              :class="{ active: activeTab === 'packages' }"
              @click="chooseTab('packages')"
            >
              <PhCoins :size="16" />
              <span>购买算力</span>
            </button>

            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'campaigns'"
              class="tab-btn"
              :class="{ active: activeTab === 'campaigns' }"
              @click="chooseTab('campaigns')"
            >
              <PhLightning :size="16" />
              <span>限时活动</span>
              <span v-if="catalogStore.activeCampaignCount > 0" class="tab-count tabular-nums">
                {{ catalogStore.activeCampaignCount }}
              </span>
            </button>

            <button
              type="button"
              role="tab"
              :aria-selected="activeTab === 'ledger'"
              class="tab-btn"
              :class="{ active: activeTab === 'ledger' }"
              @click="chooseTab('ledger')"
            >
              <PhReceipt :size="16" />
              <span>算力流水</span>
            </button>
          </div>

          <button
            v-if="activeTab === 'campaigns'"
            type="button"
            class="refresh-campaigns"
            :class="{ refreshed: refreshed && !catalogStore.campaignsLoading }"
            :disabled="catalogStore.campaignsLoading || catalogStore.campaignsLoadingMore"
            :aria-busy="catalogStore.campaignsLoading"
            aria-label="刷新活动"
            title="刷新活动"
            @click="refreshCampaigns"
          >
            <PhCheck v-if="refreshed && !catalogStore.campaignsLoading" :size="16" weight="bold" />
            <PhArrowsClockwise v-else :size="16" :class="{ 'icon-spin': catalogStore.campaignsLoading }" />
            <span role="status">{{ catalogStore.campaignsLoading ? '刷新中' : refreshed ? '已刷新' : '刷新活动' }}</span>
          </button>
        </div>

        <!-- Tab 1: Ordinary Packages -->
        <section v-if="activeTab === 'packages'" aria-label="普通算力套餐">
          <div v-if="catalogStore.packagesError" class="notice-banner warning offer-error" role="status">
            <span>{{ offline ? '离线预览 · 下方为示例套餐，连接服务后可查看实际价格并购买。' : '暂时无法更新价格，请刷新后购买。' }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="catalogStore.loadAllPublicCatalog()">重新连接</button>
          </div>

          <div
            v-if="catalogStore.packagesLoading && !catalogStore.packages.length"
            class="packages-grid"
            role="status"
            aria-label="正在获取套餐价格"
          >
            <div v-for="n in 3" :key="n" class="skeleton-card pkg-skeleton">
              <span class="skeleton sk-title" />
              <span class="skeleton sk-price" />
            </div>
          </div>

          <p v-else-if="!offline && !catalogStore.packages.length" role="status">当前没有在售套餐。</p>

          <div v-else class="packages-grid">
            <article
              v-for="pkg in displayPackages"
              :key="pkg.packageId"
              class="package-card panel"
              :class="{ selected: selectedPackage?.packageId === pkg.packageId, recommended: pkg.recommended }"
              @click="selectPackageRow(pkg)"
            >
              <div class="pkg-left">
                <div class="pkg-radio" :class="{ checked: selectedPackage?.packageId === pkg.packageId }" aria-hidden="true" />
                <div class="pkg-info">
                  <div class="pkg-title-row">
                    <strong class="pkg-credits tabular-nums">{{ pkg.credits }} 点</strong>
                    <h2 class="pkg-title">{{ pkg.title }}</h2>
                    <span
                      v-if="getPackagePresentation(pkg).badgeText"
                      class="status-badge"
                      :class="getPackagePresentation(pkg).badgeTone === 'success' ? 'success' : 'info'"
                    >
                      {{ getPackagePresentation(pkg).badgeText }}
                    </span>
                  </div>
                  <p class="pkg-sub">{{ pkg.subtitle }}</p>
                </div>
              </div>

              <div class="pkg-right">
                <div class="pkg-price tabular-nums">
                  <div class="pkg-price-main">
                    <del v-if="getPackagePresentation(pkg).crossedPriceFen !== null" class="pkg-crossed">
                      {{ formatFenToYuan(getPackagePresentation(pkg).crossedPriceFen!) }}
                    </del>
                    <b>
                      {{
                        getPackagePresentation(pkg).multiSessionUnpicked
                          ? '选场次'
                          : formatFenToYuan(getPackagePresentation(pkg).displayPriceFen)
                      }}
                    </b>
                  </div>
                  <small>{{ getPackagePresentation(pkg).unitText }}</small>
                </div>
                <button
                  type="button"
                  class="pkg-quick-btn"
                  :disabled="!!catalogStore.packagesError || catalogStore.packagesLoading"
                  :aria-label="offline ? '离线预览' : `下单 ${pkg.title}`"
                  :title="offline ? '离线预览不可下单' : `确认下单 ${pkg.title}`"
                  @click.stop="openPackageQuickBuy(pkg)"
                >
                  <span>{{ offline ? '离线' : getPackagePresentation(pkg).crossedPriceFen !== null ? '去抢购' : '去购买' }}</span>
                </button>
              </div>
            </article>
          </div>
        </section>

        <!-- Tab 2: Flash Campaigns -->
        <section v-else-if="activeTab === 'campaigns'" class="campaigns-list" aria-label="限时抢购活动">
          <div v-if="catalogStore.campaignsError" class="notice-banner warning offer-error" role="status">
            {{ catalogStore.campaignsError }}
          </div>
          <div v-if="!catalogStore.visibleCampaigns.length" class="panel no-offers">
            <PhLightning :size="36" weight="duotone" />
            <h2>{{ catalogStore.campaignsLoading ? '正在查询活动…' : catalogStore.campaignsError ? '暂时无法查询活动' : '本场活动已结束或暂无活动' }}</h2>
            <button type="button" class="btn btn-primary" @click="chooseTab('packages')">查看算力套餐</button>
          </div>
          <div class="campaigns-grid">
            <article
              v-for="camp in catalogStore.visibleCampaigns"
              :key="camp.campaignId"
              class="campaign-card panel"
              :class="{ soldout: camp.phase === 'SOLD_OUT', live: camp.phase === 'ACTIVE' }"
            >
              <div class="camp-left">
                <div class="camp-head">
                  <h2 class="camp-title">{{ catalogStore.packagesById[camp.packageId]?.title || '限时算力包' }} · {{ camp.credits }} 点</h2>
                  <span v-if="camp.phase === 'ACTIVE'" class="status-badge success">进行中</span>
                  <span v-else-if="camp.phase === 'UPCOMING'" class="status-badge info">即将开始</span>
                  <span v-else-if="camp.phase === 'PAUSED'" class="status-badge warning">暂停受理</span>
                  <span v-else class="status-badge neutral">已售罄</span>
                  <span v-if="camp.originalPriceFen" class="save tabular-nums">省 {{ formatFenToYuan(camp.originalPriceFen - camp.priceFen) }}</span>
                </div>

                <div class="camp-meta tabular-nums">
                  <span>{{ formatLocalDateTime(camp.startAt) }} 至 {{ formatLocalDateTime(camp.endAt) }}</span>
                  <span class="camp-dot" aria-hidden="true">·</span>
                  <span>剩余 {{ camp.available }} 份</span>
                  <template v-if="camp.phase === 'ACTIVE' && (!ticket || ticket.campaignId !== camp.campaignId)">
                    <span class="camp-dot" aria-hidden="true">·</span>
                    <strong>距结束 {{ formatCountdown(Date.parse(camp.endAt) - catalogStore.clockMs + 999) }}</strong>
                  </template>
                </div>
              </div>

              <div class="camp-right">
                <div class="camp-pricing tabular-nums">
                  <span class="camp-price">{{ formatFenToYuan(camp.priceFen) }}</span>
                  <span v-if="camp.originalPriceFen !== null" class="camp-origin">{{ formatFenToYuan(camp.originalPriceFen) }}</span>
                </div>

                <div class="camp-action">
                  <button
                    v-if="camp.phase === 'ACTIVE'"
                    type="button"
                    class="btn btn-primary btn-sm camp-btn"
                    :disabled="!!catalogStore.campaignsError || catalogStore.campaignsLoading"
                    @click="openCampaignConfirm(camp)"
                  >
                    立即抢购 · {{ formatFenToYuan(camp.priceFen) }}
                  </button>
                  <button v-else-if="camp.phase === 'UPCOMING'" type="button" class="btn btn-secondary btn-sm camp-btn" disabled>
                    <PhClock :size="14" />
                    <span v-if="ticket && ticket.campaignId === camp.campaignId">即将开抢</span>
                    <span v-else class="tabular-nums">距开始 {{ campaignStartCountdown(camp) }}</span>
                  </button>
                  <button v-else type="button" class="btn btn-secondary btn-sm camp-btn" disabled>
                    {{ camp.phase === 'PAUSED' ? '暂不可抢购' : '本场已售罄' }}
                  </button>
                </div>
              </div>
            </article>
          </div>

          <div v-if="catalogStore.nextCampaignCursor" class="load-more-wrap">
            <button
              type="button"
              class="btn btn-secondary"
              :disabled="catalogStore.campaignsLoadingMore"
              @click="catalogStore.loadMoreCampaigns()"
            >
              {{ catalogStore.campaignsLoadingMore ? '加载中…' : '加载更多活动' }}
            </button>
          </div>
        </section>

        <!-- Tab 3: Credit Ledger -->
        <section v-else class="ledger-panel panel" aria-label="算力流水">
          <div class="ledger-head">
            <div>
              <h2 class="section-title">最近算力流水</h2>
              <button v-if="ledgerFilter" type="button" class="btn btn-ghost btn-sm" @click="chooseTab('ledger')">
                已筛选 {{ ledgerFilter.id }} · 查看全部
              </button>
            </div>
            <button
              v-if="authStore.isLoggedIn"
              type="button"
              class="btn btn-secondary btn-sm"
              :disabled="creditsStore.ledgerLoading"
              @click="creditsStore.refreshLedger()"
            >
              <PhArrowsClockwise :size="15" />
              <span>刷新流水</span>
            </button>
          </div>

          <div v-if="!authStore.isLoggedIn" class="ledger-empty">
            <p>登录后可查看你的算力到账、冻结、消费与解冻记录。</p>
            <button type="button" class="btn btn-primary" @click="uiStore.openLoginModal('登录后查看你的算力流水。')">
              立即登录
            </button>
          </div>
          <div v-else-if="creditsStore.ledgerLoading && creditsStore.ledger.length === 0" class="ledger-empty">
            <p>正在加载算力流水…</p>
          </div>
          <div v-else-if="creditsStore.ledgerError && creditsStore.ledger.length === 0" class="ledger-empty">
            <p>{{ creditsStore.ledgerError }}</p>
            <button type="button" class="btn btn-secondary" @click="creditsStore.refreshLedger()">重试</button>
          </div>
          <div v-else-if="!entries.length" class="ledger-empty">
            <p>{{ ledgerFilter ? '最近 50 条记录中没有对应流水。' : '暂无算力变动记录。购买套餐或完成创作后可在此查看。' }}</p>
          </div>
          <div v-else class="ledger-list">
            <div v-for="item in entries" :key="item.ledgerId" class="ledger-item">
              <button
                type="button"
                class="ledger-row-btn"
                :aria-expanded="Boolean(expandedLedgerIds[item.ledgerId])"
                @click="toggleLedgerRow(item.ledgerId)"
              >
                <div class="ledger-row-left">
                  <span class="status-badge" :class="describeLedgerEntry(item).tone">
                    {{ describeLedgerEntry(item).label }}
                  </span>
                  <span class="ledger-summary">{{ describeLedgerEntry(item).summary }}</span>
                </div>
                <div class="ledger-row-right">
                  <span class="ledger-time tabular-nums">{{ formatLocalDateTime(item.createdAt) }}</span>
                  <PhCaretUp v-if="expandedLedgerIds[item.ledgerId]" :size="15" />
                  <PhCaretDown v-else :size="15" />
                </div>
              </button>

              <div v-if="expandedLedgerIds[item.ledgerId]" class="ledger-detail">
                <div>{{ describeLedgerEntry(item).detailNote }}</div>
                <div class="ledger-detail-meta">
                  <RouterLink v-if="item.bizType === 'TASK'" class="error-link" :to="{ path: '/create', query: { task: item.bizId } }">查看任务</RouterLink>
                  <RouterLink v-if="item.bizType === 'ORDER'" class="error-link" :to="{ path: '/credits/orders', query: { order: item.bizId } }">查找订单</RouterLink>
                  <span class="mono">关联业务号：{{ item.bizId }}</span>
                  <span class="tabular-nums">记录时间：{{ formatLocalDateTime(item.createdAt) }}</span>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>

      <!-- Right Sticky Pure White Checkout Receipt Card -->
      <aside class="receipt-sidebar">
        <div class="receipt-card">
          <!-- Live Receipt Breakdown -->
          <div v-if="selectedPackage" class="receipt-body">
            <div class="receipt-head">
              <h2>本次订单</h2>
              <span class="tabular-nums receipt-pkg-pts">{{ selectedPackage.credits }} 点</span>
            </div>
            <div class="receipt-pkg-name">{{ selectedPackage.title }}</div>

            <!-- Explicit Activity vs Regular Price Toggle (Constraint #3) -->
            <div v-if="selectedPkgCampaigns.length > 0" class="price-mode-block">
              <div class="price-mode-pills" role="group" aria-label="选择购买价格方式">
                <button
                  type="button"
                  :aria-pressed="chosenPriceMode === 'sale'"
                  @click="switchToSaleMode"
                >
                  限时特惠 {{ formatFenToYuan(activeSelectedCampaign?.priceFen ?? selectedPkgCampaigns[0].priceFen) }}
                </button>
                <button
                  type="button"
                  :aria-pressed="chosenPriceMode === 'normal'"
                  @click="switchToNormalMode"
                >
                  常规原价 {{ formatFenToYuan(selectedPackage.priceFen) }}
                </button>
              </div>

              <!-- Single active campaign live availability line (V2 .ticketline) -->
              <div v-if="receiptUsesCampaign && activeSelectedCampaign" class="ticketline tabular-nums">
                进行中 · 剩余 {{ activeSelectedCampaign.available }} 份 · 每人限 1 份
              </div>

              <!-- Multiple eligible campaigns for the same package: require explicit user choice -->
              <div v-if="chosenPriceMode === 'sale' && selectedPkgCampaigns.length > 1" class="multi-campaign-picker">
                <small>当前套餐有多个进行中场次，请明确选择场次：</small>
                <button
                  v-for="camp in selectedPkgCampaigns"
                  :key="camp.campaignId"
                  type="button"
                  class="campaign-choice-btn"
                  :aria-pressed="chosenCampaignId === camp.campaignId"
                  @click="chooseCampaignSession(camp.campaignId)"
                >
                  <span>场次 #{{ camp.campaignId }} · 剩 {{ camp.available }} 份</span>
                  <strong class="tabular-nums">{{ formatFenToYuan(camp.priceFen) }}</strong>
                </button>
              </div>
            </div>
            <span v-else-if="!offerInvalidReason" class="status-badge neutral">常规购买</span>

            <!-- Expired / unavailable campaign lock notice (never silently fall back to regular price) -->
            <div v-if="offerInvalidReason" class="notice-banner warning offer-lock-notice" role="alert">
              <div class="offer-lock-stack">
                <span>{{ offerInvalidReason }}</span>
                <button type="button" class="btn btn-secondary btn-sm" @click="switchToNormalMode">
                  改用原价 {{ formatFenToYuan(selectedPackage.priceFen) }} 购买
                </button>
              </div>
            </div>

            <dl class="receipt-lines tabular-nums">
              <div class="r-line">
                <dt>常规金额</dt>
                <dd>{{ formatFenToYuan(selectedPackage.priceFen) }}</dd>
              </div>
              <div class="r-line">
                <dt>限时优惠</dt>
                <dd :class="{ discount: receiptDiscountFen > 0 }">
                  {{ receiptDiscountFen > 0 ? `- ${formatFenToYuan(receiptDiscountFen)}` : '无' }}
                </dd>
              </div>
              <div v-if="authStore.isLoggedIn && creditsStore.balance" class="r-line">
                <dt>预计到账后可用</dt>
                <dd>{{ creditsStore.balance.available }} → {{ creditsStore.balance.available + selectedPackage.credits }} 点</dd>
              </div>
            </dl>

            <div class="receipt-cut" aria-hidden="true" />

            <div class="receipt-total tabular-nums">
              <span>应付</span>
              <b>{{ receiptBlocked ? '待确认' : formatFenToYuan(receiptPayableFen) }}</b>
            </div>

            <button
              type="button"
              class="btn btn-primary btn-lg btn-block"
              :disabled="offline || !!catalogStore.packagesError || catalogStore.packagesLoading || receiptBlocked"
              @click="submitFromReceipt"
            >
              <span>
                {{
                  offline
                    ? '离线预览'
                    : offerInvalidReason
                      ? '请先确认价格方式'
                      : receiptNeedsCampaignChoice
                        ? '请先选择活动场次'
                        : receiptUsesCampaign
                          ? '确认抢购'
                          : '确认购买'
                }}
              </span>
              <PhArrowRight :size="16" weight="bold" />
            </button>
          </div>
        </div>
      </aside>
    </div>

    <!-- Purchase Confirmation Modal -->
    <ConfirmModal
      :open="Boolean(confirmTarget)"
      :title="confirmTarget?.orderType === 'SECKILL' ? '确认参与限时抢购' : '确认购买算力套餐'"
      :message="
        showcase
          ? '只读示例，仅展示确认流程，不会创建订单。'
          : confirmTarget?.orderType === 'NORMAL' && confirmTarget?.hasLowerCampaignAvailable
            ? `已选择原价购买。同款套餐当前另有 ${formatFenToYuan(confirmTarget.lowerCampaignPriceFen!)} 的限时抢购场次，确定按原价下单吗？`
            : '请核对实付金额与到账点数，确认后可在进度页选择支付方式。'
      "
      :confirm-label="showcase ? '完成预览' : confirmTarget ? `确认下单 · ${formatFenToYuan(confirmTarget.priceFen)}` : '确认下单'"
      :loading="submittingPurchase"
      @confirm="handleConfirmPurchase"
      @cancel="confirmTarget = null"
    >
      <div v-if="confirmTarget" class="confirm-summary">
        <div class="confirm-line">
          <span>选中套餐</span>
          <strong>{{ confirmTarget.title }}</strong>
        </div>
        <div class="confirm-line">
          <span>获得点数</span>
          <strong class="tabular-nums">{{ confirmTarget.credits }} 点</strong>
        </div>
        <div class="confirm-line highlight">
          <span>实付金额</span>
          <strong class="tabular-nums">{{ formatFenToYuan(confirmTarget.priceFen) }}</strong>
        </div>
        <div class="demo-pay-note">
          <PhShieldCheck :size="16" weight="duotone" />
          <span>支持支付宝沙箱与测试通道，均不会扣除真实资金。</span>
        </div>

        <div v-if="purchaseError" class="notice-banner danger confirm-error" role="alert">
          <div>
            <div>{{ purchaseError.message }}</div>
            <div v-if="purchaseError.existingRequestId" class="error-link-wrap">
              <RouterLink :to="`/purchases/${purchaseError.existingRequestId}`" class="error-link" @click="confirmTarget = null">
                前往原订单进度页 →
              </RouterLink>
            </div>
            <div v-else-if="purchaseError.code === 'ALREADY_RESERVED'" class="error-sub">
              <RouterLink
                :to="{ name: 'purchase-history', query: { templateId: returnTemplate } }"
                class="error-link"
                @click="confirmTarget = null"
              >
                在购买记录中查找原订单
              </RouterLink>
            </div>
          </div>
        </div>
      </div>
    </ConfirmModal>
  </main>
</template>

<style scoped>
:global(html:has(.credits-page)) {
  scrollbar-gutter: stable;
}

.return-draft-link {
  margin-bottom: 10px;
}

.credits-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.header-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.pending-purchase-list {
  display: grid;
  gap: 12px;
  margin-bottom: 20px;
}

.pending-purchase-banner {
  padding: 15px 18px;
}

.pending-purchase-body {
  display: grid;
  gap: 8px;
  width: 100%;
}

.pending-purchase-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pending-purchase-desc {
  margin: 0;
  font-size: 13px;
}

.pending-purchase-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

/* Two-Column Light Transaction Layout */
.finance-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.75fr) minmax(304px, 1fr);
  align-items: start;
  gap: 24px;
}

.finance-main {
  min-width: 0;
}

.credits-nav {
  position: relative;
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: 18px;
}

.tabs-bar {
  display: flex;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
}

.tabs-bar::-webkit-scrollbar {
  display: none;
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 11px 16px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 14px;
  font-weight: 550;
  white-space: nowrap;
  flex-shrink: 0;
}

.tab-btn.active {
  color: var(--brand-primary);
  border-bottom-color: var(--brand-primary);
  font-weight: 650;
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  font-size: 11.5px;
  font-weight: 700;
}

.refresh-campaigns {
  position: absolute;
  top: 50%;
  right: 0;
  transform: translateY(-50%);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 34px;
  padding: 0 11px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550;
  border: 0;
  border-radius: 9px;
}

.refresh-campaigns:hover:not(:disabled) {
  background: var(--brand-soft);
  color: var(--brand-primary);
}

.refresh-campaigns.refreshed {
  color: var(--tone-success-text);
}

/* Package Rows */
.offer-error {
  margin-bottom: 14px;
  align-items: center;
}

.packages-grid {
  display: grid;
  gap: 10px;
}

.pkg-skeleton {
  padding: 18px 20px;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.sk-title { width: 42%; height: 20px; }
.sk-price { width: 18%; height: 24px; }

.package-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 15px 18px;
  cursor: pointer;
  background: var(--bg-surface);
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.package-card:hover {
  border-color: var(--border-strong);
}

.package-card.selected {
  background: var(--bg-surface);
  border-color: var(--brand-primary);
  box-shadow: inset 0 0 0 1px var(--brand-primary), 0 4px 12px rgba(24, 24, 27, 0.05);
}

.pkg-left {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
}

.pkg-radio {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  border: 1.5px solid var(--border-strong);
  flex-shrink: 0;
  background: var(--bg-surface);
}

.pkg-radio.checked {
  border: 5px solid var(--brand-primary);
}

.pkg-info {
  min-width: 0;
  display: grid;
  gap: 4px;
}

.pkg-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.pkg-credits {
  font-size: 19px;
  font-weight: 700;
  color: var(--text-primary);
}

.pkg-title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.pkg-sub {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
}

.pkg-right {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
  flex-shrink: 0;
}

.pkg-price {
  text-align: right;
  display: grid;
  gap: 2px;
}

.pkg-price-main {
  display: inline-flex;
  align-items: baseline;
  justify-content: flex-end;
  gap: 7px;
}

.pkg-crossed {
  font-size: 13px;
  color: var(--text-muted);
}

.pkg-price b {
  font-size: 21px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.pkg-price small {
  font-size: 11.5px;
  color: var(--text-muted);
}

.pkg-quick-btn {
  min-height: 32px;
  padding: 0 12px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  transition: background-color var(--transition-fast), border-color var(--transition-fast), color var(--transition-fast);
}

.pkg-quick-btn:hover:not(:disabled) {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: #ffffff;
}

.package-card.selected .pkg-quick-btn:not(:disabled) {
  background: var(--bg-subtle);
  border-color: var(--border-strong);
}

.package-card.selected .pkg-quick-btn:hover:not(:disabled) {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: #ffffff;
}

.pkg-quick-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

/* Campaigns Rows (matches Package Rows rhythm with zero orphan gap) */
.no-offers {
  padding: 40px 20px;
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 12px;
}

.no-offers h2 {
  margin: 0;
  font-size: 17px;
}

.campaigns-grid {
  display: grid;
  grid-template-columns: 1fr;
  gap: 10px;
}

.campaign-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  background: var(--bg-surface);
}

.campaign-card.live {
  border-color: var(--border-strong);
}

.campaign-card.soldout {
  opacity: 0.68;
}

.camp-left {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 6px;
}

.camp-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.camp-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: var(--text-primary);
}

.save {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--tone-success-text);
  background: var(--tone-success-bg);
  padding: 2px 7px;
  border-radius: 6px;
}

.camp-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.camp-meta strong {
  color: var(--text-primary);
  font-weight: 650;
}

.camp-dot {
  opacity: 0.5;
}

.camp-right {
  display: grid;
  grid-template-columns: 90px 142px;
  align-items: center;
  gap: 14px;
  flex-shrink: 0;
}

.camp-pricing {
  display: grid;
  justify-items: end;
  gap: 1px;
}

.camp-price {
  font-size: 20px;
  font-weight: 700;
  line-height: 1.15;
  color: var(--text-primary);
}

.camp-origin {
  text-decoration: line-through;
  color: var(--text-muted);
  font-size: 12px;
}

.camp-action {
  display: flex;
  justify-content: flex-end;
}

.camp-btn {
  width: 142px;
  padding: 0 10px;
  font-size: 12.5px;
  white-space: nowrap;
}

.load-more-wrap {
  margin-top: 16px;
  text-align: center;
}

/* Ledger */
.ledger-panel {
  padding: 20px;
}

.ledger-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
}

.ledger-empty {
  padding: 32px 12px;
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 12px;
  color: var(--text-secondary);
}

.ledger-empty p {
  margin: 0;
}

.ledger-item {
  border-top: 1px solid var(--border-subtle);
}

.ledger-row-btn {
  width: 100%;
  padding: 13px 4px;
  border: 0;
  background: transparent;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  text-align: left;
}

.ledger-row-left,
.ledger-row-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.ledger-summary {
  font-size: 13.5px;
  font-weight: 600;
}

.ledger-time {
  font-size: 12.5px;
  color: var(--text-muted);
}

.ledger-detail {
  padding: 0 4px 14px;
  font-size: 13px;
  color: var(--text-secondary);
  display: grid;
  gap: 6px;
}

.ledger-detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: var(--text-muted);
}

/* V2 Warm Prism Wallet Card */
.balance-panel {
  position: relative;
  isolation: isolate;
  overflow: hidden;
  padding: 22px 24px;
  margin-bottom: 18px;
  background: #f4f3ef;
  border: 1px solid #e7e5df;
  border-radius: 18px;
  display: grid;
  gap: 8px;
}

.balance-panel::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  background: linear-gradient(96deg, #f4f3ef 24%, rgba(244, 243, 239, 0.88) 54%, rgba(255, 255, 255, 0.14));
  pointer-events: none;
}

.wallet-prism {
  position: absolute;
  inset: 0 0 0 auto;
  width: 72%;
  height: 100%;
  object-fit: cover;
  object-position: right 55%;
  z-index: -2;
  pointer-events: none;
}

.account-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  color: #5b5953;
}

.account-label {
  font-weight: 600;
}

.ledger-jump {
  background: rgba(255, 255, 255, 0.92);
  border-color: rgba(24, 24, 27, 0.1);
}

.account-main {
  display: flex;
  align-items: baseline;
  gap: 14px;
  flex-wrap: wrap;
}

.avail-line {
  display: flex;
  align-items: baseline;
  gap: 5px;
}

.avail-num {
  font-size: 40px;
  line-height: 1.05;
  font-weight: 750;
  letter-spacing: -0.035em;
  color: var(--text-primary);
}

.avail-unit {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-secondary);
}

.frozen-pill {
  font-size: 13px;
  font-weight: 550;
  color: #5b5953;
}

.account-sub {
  font-size: 12.5px;
  color: #6b6861;
}

.ticketline {
  font-size: 12.5px;
  font-weight: 550;
  color: #315a4a;
  background: #edf5f0;
  border: 1px solid #d5e8dd;
  padding: 10px 13px;
  border-radius: 11px;
}

.offer-lock-notice {
  padding: 10px 12px;
}

.offer-lock-stack {
  display: grid;
  gap: 8px;
  width: 100%;
  font-size: 12.5px;
}

.account-guest,
.account-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
  color: var(--text-secondary);
}

.account-guest p {
  margin: 0;
}

.account-skeleton {
  width: 110px;
  height: 36px;
}

/* Right Sticky Pure White Receipt Card */
.receipt-sidebar {
  position: sticky;
  top: calc(var(--nav-height) + 18px);
}

.receipt-card {
  border-radius: 18px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  box-shadow: 0 8px 24px rgba(24, 24, 27, 0.05);
  overflow: hidden;
}

.receipt-body {
  padding: 20px 22px 22px;
  display: grid;
  gap: 12px;
}

.receipt-body > .status-badge {
  justify-self: start;
}

.receipt-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
}

.receipt-head h2 {
  margin: 0;
  font-size: 17px;
  font-weight: 700;
  color: var(--text-primary);
}

.receipt-pkg-pts {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-secondary);
}

.receipt-pkg-name {
  font-size: 13.5px;
  font-weight: 550;
  color: var(--text-secondary);
  margin-top: -8px;
}

.price-mode-block {
  display: grid;
  gap: 8px;
}

.price-mode-pills {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 3px;
  padding: 3px;
  border-radius: 10px;
  background: var(--bg-subtle);
}

.price-mode-pills button {
  min-height: 34px;
  padding: 0 8px;
  border-radius: 8px;
  border: 0;
  background: transparent;
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.price-mode-pills button[aria-pressed='true'] {
  background: var(--bg-surface);
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.07);
}

.multi-campaign-picker {
  display: grid;
  gap: 6px;
  padding: 10px;
  border-radius: 10px;
  background: var(--bg-canvas);
  border: 1px solid var(--border-subtle);
}

.multi-campaign-picker small {
  font-size: 12px;
  color: var(--text-secondary);
}

.campaign-choice-btn {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 12.5px;
}

.campaign-choice-btn[aria-pressed='true'] {
  border-color: var(--brand-primary);
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: inset 0 0 0 1px var(--brand-primary);
}

.receipt-lines {
  margin: 0;
  display: grid;
  gap: 8px;
}

.r-line {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
}

.r-line dt {
  color: var(--text-muted);
}

.r-line dd {
  margin: 0;
  font-weight: 600;
}

.r-line dd.discount {
  color: var(--tone-success-text);
}

.receipt-cut {
  height: 1px;
  border-top: 1px dashed var(--border-strong);
  margin: 2px 0;
}

.receipt-total {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.receipt-total span {
  font-size: 14px;
  font-weight: 600;
}

.receipt-total b {
  font-size: 28px;
  font-weight: 700;
  line-height: 1.1;
  letter-spacing: -0.03em;
}

/* Confirm Modal Details */
.confirm-summary {
  margin-top: 14px;
  display: grid;
  gap: 10px;
}

.confirm-line {
  display: flex;
  justify-content: space-between;
  font-size: 13.5px;
  padding: 6px 0;
  border-bottom: 1px solid var(--border-subtle);
}

.confirm-line.highlight strong {
  font-size: 18px;
  color: var(--brand-primary);
}

.demo-pay-note {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--bg-subtle);
  font-size: 12.5px;
  color: var(--text-secondary);
}

.confirm-error {
  margin-top: 4px;
}

.error-link {
  color: var(--brand-primary);
  font-weight: 600;
}

.error-link:hover {
  text-decoration: underline;
}

@media (max-width: 920px) {
  .finance-grid {
    grid-template-columns: 1fr;
  }

  .receipt-sidebar {
    position: static;
  }
}

@media (max-width: 600px) {
  .tab-btn {
    padding: 10px 10px;
    font-size: 13.5px;
    gap: 5px;
  }

  .package-card,
  .campaign-card {
    flex-direction: column;
    align-items: stretch;
  }

  .pkg-right {
    grid-template-columns: 1fr auto;
    width: 100%;
    padding-left: 32px;
  }

  .camp-right {
    grid-template-columns: 1fr auto;
    width: 100%;
  }

  .pkg-price,
  .camp-pricing {
    text-align: left;
    justify-items: start;
  }

  .refresh-campaigns {
    position: static;
    transform: none;
    margin-top: 8px;
  }
}
</style>
