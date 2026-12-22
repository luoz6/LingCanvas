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
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore, type PendingPurchaseSubmission } from '@/stores/credits'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useUiStore } from '@/stores/ui'
import type { CampaignViewModel, CreditPackageViewModel } from '@/types/api'
import { describeLedgerEntry, enrichPackage } from '@/utils/catalogMeta'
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
function chooseTab(tab: CreditsTab) {
  // Keep the viewport filled when a shorter panel would clamp the scroll position.
  pageMinHeight.value = page.value && window.scrollY > 0
    ? `calc(100dvh - ${Math.floor(page.value.getBoundingClientRect().top)}px)`
    : undefined
  void router.replace({ path: '/credits', query: { templateId: returnTemplate.value, tab } })
}
const ticket = computed(() => catalogStore.featuredCampaign ??
  (!catalogStore.campaignsError && catalogStore.visibleCampaigns.find(c => c.phase === 'UPCOMING')))
const offline = computed(() => !!catalogStore.packagesError && !catalogStore.packages.length)
// Read-only local catalog for offline browsing. Never sent to the order API.
const samplePackages = [[201, 990, 100], [202, 2990, 350], [203, 6990, 900]].map(
  ([id, priceFen, credits], index) => enrichPackage({ packageId: String(id), priceFen, credits, version: 1 }, index))
const ledgerFilter = computed(() => {
  const { task, order } = route.query
  if (typeof task === 'string' && /^\d+$/.test(task)) return { type: 'TASK', id: task }
  if (typeof order === 'string' && /^\d+$/.test(order)) return { type: 'ORDER', id: order }
  return null
})
const entries = computed(() => creditsStore.ledger.filter(item => !ledgerFilter.value ||
  (ledgerFilter.value.type === item.bizType && ledgerFilter.value.id === item.bizId)))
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
} | null>(null)
const purchaseError = ref<{ code?: string; message: string; existingRequestId?: string } | null>(
  null
)
const submittingPurchase = ref(false)
const checkingPendingKey = ref<string | null>(null)
const retryingPendingKey = ref<string | null>(null)
const expandedLedgerIds = ref<Record<string, boolean>>({})

const showBalanceSkeleton = computed(
  () => creditsStore.balanceLoading || creditsStore.balance === null
)

function refreshOffers() {
  if (!document.hidden && catalogStore.rawCampaigns.length <= 100 && !submittingPurchase.value && !confirmTarget.value) {
    void catalogStore.loadCampaigns()
  }
}
async function refreshCampaigns() {
  if (catalogStore.campaignsLoading || catalogStore.campaignsLoadingMore) return
  window.clearTimeout(refreshFeedbackTimer)
  refreshed.value = false
  await catalogStore.loadCampaigns()
  if (disposed || catalogStore.campaignsError) return
  refreshed.value = true
  refreshFeedbackTimer = window.setTimeout(() => { refreshed.value = false }, 1800)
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

watch(activeTab, tab => {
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

function resumePurchase(id: string, campaign: boolean) {
  // The session watcher clears the previous account's dialog before resuming.
  void nextTick(() => {
    if (disposed || !authStore.isLoggedIn) return
    catalogStore.refreshClock()
    const offer = catalogStore.visibleCampaigns.find(c => c.campaignId === id)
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
  // Reuse the persisted Idempotency-Key if an identical uncertain purchase is still pending (P1-3)
  const existing = creditsStore.findMatchingPendingPurchase({
    orderType: 'NORMAL',
    packageId: pkg.packageId,
    packageVersion: pkg.version,
    priceFen: pkg.priceFen
  })
  confirmTarget.value = {
    orderType: 'NORMAL',
    title: pkg.title,
    credits: pkg.credits,
    priceFen: pkg.priceFen,
    packageId: pkg.packageId,
    packageVersion: pkg.version,
    idempotencyKey: existing?.idempotencyKey ?? createIdempotencyKey('PUR')
  }
}

function openCampaignConfirm(camp: CampaignViewModel): void {
  if (camp.phase !== 'ACTIVE' || camp.admissionAvailable === false) return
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

async function submitPurchaseRequest(
  target: PendingPurchaseSubmission,
  fromModal: boolean
): Promise<void> {
  // Login replaces the session object, even when the same account logs back in.
  const session = authStore.session
  if (!session) return
  // Guard against duplicate submission while this exact request is already in flight across route hops (P1)
  const existing = creditsStore.pendingPurchases[target.idempotencyKey]
  if (existing?.state === 'CONFLICT') {
    openPurchaseProgress(target.idempotencyKey, target.templateId)
    return
  }
  const waitMs = (existing?.retryAt ?? 0) - Date.now()
  if (waitMs > 0) {
    const message = `请在 ${Math.ceil(waitMs / 1000)} 秒后按原请求号重试。`
    if (fromModal) purchaseError.value = { code: 'CAMPAIGN_BUSY', message }
    else uiStore.pushToast(message, 'warning')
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

  // Persist IN_FLIGHT snapshot BEFORE awaiting network call (P1: mid-flight route switch protection)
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
        ...target, state: 'UNCERTAIN', retryAt: retryDeadline(err.retryAfter), verifyBeforeRetry: existing?.verifyBeforeRetry ?? false
      })
      const message = '当前请求较多，已保留原请求号。可先查单，稍后按原请求号重试。'
      if (fromModal) purchaseError.value = { code: err.code, message }
      else uiStore.pushToast(message, 'warning')
      return
    }
    const uncertain =
      !(err instanceof ApiError) || err.isNetworkError || err.status >= 500

    if (uncertain) {
      // Transition to UNCERTAIN in keyed collection so multiple pending purchases never overwrite each other (P1)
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

    creditsStore.removePendingPurchase(target.idempotencyKey)

    if (err.status === 409 && err.code === 'PRICE_CHANGED') {
      await Promise.all([catalogStore.loadPackages(), catalogStore.loadCampaigns()])
      if (authStore.session !== session || disposed) return
      if (fromModal && confirmTarget.value?.idempotencyKey !== target.idempotencyKey) return
      if (fromModal && confirmTarget.value) {
        if (target.orderType === 'SECKILL' && target.campaignId) {
          const latestCamp = catalogStore.visibleCampaigns.find(
            (c) => c.campaignId === target.campaignId
          )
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

    if (
      err.status === 409 &&
      (err.code === 'CAMPAIGN_SOLD_OUT' || err.code === 'CAMPAIGN_NOT_OPEN')
    ) {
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
  if (showcase) { confirmTarget.value = null; return }
  if (!confirmTarget.value || submittingPurchase.value) return
  const selected = confirmTarget.value
  if (selected.orderType === 'SECKILL' && !creditsStore.pendingPurchases[selected.idempotencyKey]) {
    catalogStore.refreshClock()
    const live = catalogStore.visibleCampaigns.find(c => c.campaignId === selected.campaignId)
    if (!live || live.phase !== 'ACTIVE' || live.priceFen !== selected.priceFen ||
        live.packageVersion !== selected.packageVersion || live.credits !== selected.credits || catalogStore.campaignsError) {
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
    <RouterLink v-if="returnTemplate"
      class="btn btn-ghost" :to="{ path: '/create', query: { templateId: returnTemplate } }">返回模板草稿</RouterLink>
    <div class="page-header credits-header">
      <div>
        <h1 class="page-title">算力中心</h1>
        <p class="page-subtitle">
          按需购买算力，按张结算。模拟支付，不会真实扣款。
        </p>
      </div>
      <div class="header-actions">
        <RouterLink :to="{ name: 'purchase-history', query: { templateId: returnTemplate } }" class="btn btn-secondary">
          <PhReceipt :size="16" /> 购买记录
        </RouterLink>
        <RouterLink v-if="creationStore.promptDraft.trim()" to="/create" class="btn btn-secondary">
          返回创作草稿
          <PhArrowRight :size="15" />
        </RouterLink>
      </div>
    </div>

    <CampaignTicket v-if="ticket" :offer="ticket" :overview="activeTab === 'campaigns'" @buy="openCampaignConfirm" />
    <section v-if="authStore.isLoggedIn" class="balance-panel panel" aria-label="算力余额概览">
      <div v-if="creditsStore.balanceError" class="notice-banner warning">
        {{ creditsStore.balanceError }}
        <button class="btn btn-secondary" @click="creditsStore.refreshBalance()">重试</button>
      </div>
      <div v-else class="metrics-grid">
        <div class="metric-cell">
          <div class="metric-label">可用算力</div>
          <div v-if="showBalanceSkeleton" class="skeleton metric-skeleton" />
          <div v-else class="metric-value primary tabular-nums">
            {{ creditsStore.balance!.available }} <span class="metric-unit">点</span>
          </div>

        </div>

        <div class="metric-cell">
          <div class="metric-label">冻结算力</div>
          <div v-if="showBalanceSkeleton" class="skeleton metric-skeleton" />
          <div v-else class="metric-value tabular-nums">
            {{ creditsStore.balance!.frozen }} <span class="metric-unit">点</span>
          </div>
          <div class="metric-hint">进行中任务暂冻，失败或取消自动返还</div>
        </div>

        <div class="metric-cell">
          <div class="metric-label">累计消费</div>
          <div v-if="showBalanceSkeleton" class="skeleton metric-skeleton" />
          <div v-else class="metric-value tabular-nums">
            {{ creditsStore.balance!.consumed }} <span class="metric-unit">点</span>
          </div>
          <div class="metric-hint">成功交付作品后从冻结中扣除</div>
        </div>

        <div class="metric-cell">
          <div class="metric-label">累计到账</div>
          <div v-if="showBalanceSkeleton" class="skeleton metric-skeleton" />
          <div v-else class="metric-value tabular-nums">
            {{ creditsStore.balance!.granted }} <span class="metric-unit">点</span>
          </div>
          <div class="metric-hint">套餐及活动已履约发放总额</div>
        </div>
      </div>
    </section>

    <!-- Pinia-persisted in-flight & uncertain purchase submissions (multi-request safe, P1) -->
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
                  : pending.state === 'CONFLICT' ? '原请求号已有购买记录' : '已保留原购买请求号'
              }}
            </strong>
          </div>
          <p class="pending-purchase-desc tabular-nums">
            {{ pending.packageTitle }}（{{ formatFenToYuan(pending.priceFen) }} ·
            {{ pending.credits }} 点） · 请求号
            <span class="mono">{{ pending.idempotencyKey }}</span>
          </p>
          <div v-if="pending.state !== 'IN_FLIGHT'" class="pending-purchase-actions">
            <button
              type="button"
              class="btn btn-secondary btn-sm"
              :disabled="
                checkingPendingKey === pending.idempotencyKey ||
                retryingPendingKey === pending.idempotencyKey
              "
              @click="handleCheckPendingPurchase(pending)"
            >
              {{ checkingPendingKey === pending.idempotencyKey ? '查询中…' : '查询原请求进度' }}
            </button>
            <button
              v-if="pending.state === 'UNCERTAIN'"
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="
                retryingPendingKey === pending.idempotencyKey ||
                checkingPendingKey === pending.idempotencyKey
              "
              @click="handleRetryPendingPurchase(pending)"
            >
              {{ retryingPendingKey === pending.idempotencyKey ? '重试中…' : '按原请求号安全重试' }}
            </button>
            <button
              type="button"
              class="btn btn-ghost btn-sm"
              @click="handleDismissPendingPurchase(pending)"
            >
              清除提示
            </button>
          </div>
        </div>
      </div>
    </section>

    <!-- Tabs -->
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
        <PhCheck v-if="refreshed && !catalogStore.campaignsLoading" :size="17" weight="bold" />
        <PhArrowsClockwise v-else :size="17" :class="{ 'icon-spin': catalogStore.campaignsLoading }" />
        <span role="status">{{ catalogStore.campaignsLoading ? '刷新中' : refreshed ? '已刷新' : '刷新活动' }}</span>
      </button>
    </div>

    <!-- Tab 1: Ordinary Packages -->
    <section v-if="activeTab === 'packages'" aria-label="普通算力套餐">
      <div v-if="catalogStore.packagesError" class="notice-banner warning offer-error" role="status">
        <span>{{ offline ? '离线预览 · 下方为示例套餐，连接服务后可查看实际价格并购买。' : '暂时无法更新价格，请刷新后购买。' }}</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="catalogStore.loadAllPublicCatalog()">重新连接</button>
      </div>
      <p v-if="catalogStore.packagesLoading && !catalogStore.packages.length" role="status">正在获取套餐价格…</p>
      <p v-else-if="!offline && !catalogStore.packages.length" role="status">当前没有在售套餐。</p>
      <div v-else class="packages-grid">
        <article
          v-for="(pkg, index) in offline ? samplePackages : catalogStore.packages"
          :key="pkg.packageId"
          class="package-card panel"
          :class="{ recommended: pkg.recommended }"
        >
          <div class="pkg-title-row">
            <h2 class="pkg-title">{{ pkg.title }}</h2>
            <span v-if="pkg.recommended" class="status-badge info">入门推荐</span>
          </div>
          <div class="pkg-numbers">
            <strong class="pkg-credits tabular-nums">{{ pkg.credits }} <span>点算力</span></strong>
            <svg viewBox="0 0 90 62" width="85" height="58" aria-hidden="true" class="tokens">
              <g v-for="n in Math.min(index + 2, 5)" :key="n" :transform="'translate(0 '+ (42 - n * 6) +')'">
                <path d="M16 4V10a27 10 0 0 0 54 0V4" fill="currentColor" stroke="#fff" stroke-opacity=".65" stroke-width="1.3"/>
                <ellipse cx="43" cy="4" rx="27" ry="10" fill="currentColor"/>
                <ellipse cx="43" cy="3" rx="27" ry="10" fill="#fff" opacity=".65"/>
                <ellipse cx="43" cy="3" rx="20" ry="7" stroke="currentColor" fill="none" opacity=".65"/>
                <path d="M36 4 47 -3 44 2 52 2 39 9 42 4Z" fill="currentColor"/>
              </g>
              <path d="M11 10l2 6 6 2-6 2-2 6-2-6-6-2 6-2Zm64 11 3 8 8 3-8 3-3 8-3-8-8-3 8-3Z" fill="#ffb339"/>
            </svg>
          </div>
          <p class="pkg-sub">{{ pkg.subtitle }}</p>
          <div class="pkg-price tabular-nums">{{ formatFenToYuan(pkg.priceFen) }}
            <span>约 ¥{{ (pkg.priceFen / pkg.credits / 10).toFixed(2) }} / 10 点</span>
          </div>
          <button type="button" class="btn btn-lg btn-block btn-primary" :disabled="!!catalogStore.packagesError || catalogStore.packagesLoading"
            @click="openNormalConfirm(pkg)">
            {{ offline ? '仅供预览' : '立即购买' }} · {{ formatFenToYuan(pkg.priceFen) }}
          </button>
        </article>
      </div>
    </section>

    <!-- Flash campaigns -->
    <section
      v-else-if="activeTab === 'campaigns'"
      class="campaigns-list"
      aria-label="限时抢购活动"
    >
      <div v-if="catalogStore.campaignsError" class="notice-banner warning offer-error" role="status">
        {{ catalogStore.campaignsError }}
      </div>
      <div v-if="!catalogStore.visibleCampaigns.length" class="panel no-offers">
        <PhLightning :size="36" weight="duotone" />
        <h2>{{ catalogStore.campaignsLoading ? '正在查询活动…' : catalogStore.campaignsError ? '暂时无法查询活动' : '本场活动已结束或暂无活动' }}</h2>
        <button class="btn btn-primary" @click="chooseTab('packages')">查看算力套餐</button>
      </div>
      <div class="campaigns-grid">
        <article
          v-for="camp in catalogStore.visibleCampaigns"
          :key="camp.campaignId"
          class="campaign-card panel"
          :class="{ soldout: camp.phase === 'SOLD_OUT', live: camp.phase === 'ACTIVE' }"
        >
          <div class="camp-head">
            <h2 class="camp-title">{{ catalogStore.packagesById[camp.packageId]?.title || '限时算力包' }} · {{ camp.credits }} 点</h2>
            <span v-if="camp.phase === 'ACTIVE'" class="status-badge success">进行中</span>
            <span v-else-if="camp.phase === 'UPCOMING'" class="status-badge info">即将开始</span>
            <span v-else-if="camp.phase === 'PAUSED'" class="status-badge warning">暂停受理</span>
            <span v-else class="status-badge neutral">已售罄</span>
          </div>

          <div class="camp-pricing tabular-nums">
            <span class="camp-price">{{ formatFenToYuan(camp.priceFen) }}</span>
            <span v-if="camp.originalPriceFen !== null" class="camp-origin">
              {{ formatFenToYuan(camp.originalPriceFen) }}
            </span>
            <span v-if="camp.originalPriceFen" class="save">省 {{ formatFenToYuan(camp.originalPriceFen - camp.priceFen) }}</span>
          </div>

          <div class="camp-meta">
            <div v-if="camp.phase === 'ACTIVE' && (!ticket || ticket.campaignId !== camp.campaignId)" class="camp-meta-row">
              <span>距结束</span><strong class="tabular-nums">{{ formatCountdown(Date.parse(camp.endAt) - catalogStore.clockMs + 999) }}</strong>
            </div>
            <div class="camp-meta-row">
              <span>活动时间</span>
              <span class="tabular-nums">
                {{ formatLocalDateTime(camp.startAt) }} 至 {{ formatLocalDateTime(camp.endAt) }}
              </span>
            </div>
            <div class="camp-meta-row">
              <span>剩余库存</span>
              <span class="tabular-nums">{{ camp.available }} 份</span>
            </div>
          </div>

          <div class="camp-action">
            <button
              v-if="camp.phase === 'ACTIVE'"
              type="button"
              class="btn btn-primary btn-lg btn-block"
              :disabled="!!catalogStore.campaignsError || catalogStore.campaignsLoading" @click="openCampaignConfirm(camp)"
            >
              立即抢购 · {{ formatFenToYuan(camp.priceFen) }}
            </button>
            <button
              v-else-if="camp.phase === 'UPCOMING'"
              type="button"
              class="btn btn-secondary btn-lg btn-block"
              disabled
            >
              <PhClock :size="16" />
              <span v-if="ticket && ticket.campaignId === camp.campaignId">即将开抢</span>
              <span v-else class="tabular-nums">距开始 {{ campaignStartCountdown(camp) }}</span>
            </button>
            <button v-else type="button" class="btn btn-secondary btn-lg btn-block" disabled>
              {{ camp.phase === 'PAUSED' ? '暂不可抢购' : '本场已售罄' }}
            </button>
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
          <button v-if="ledgerFilter" class="btn btn-ghost btn-sm" @click="chooseTab('ledger')">已筛选 {{ ledgerFilter.id }} · 查看全部</button>
          <p class="ledger-sub">展示最近 50 条记录，点击任意一条可展开时间与关联业务号。</p>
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
        <button
          type="button"
          class="btn btn-primary"
          @click="uiStore.openLoginModal('登录后查看你的算力流水。')"
        >
          立即登录
        </button>
      </div>
      <div v-else-if="creditsStore.ledgerLoading && creditsStore.ledger.length === 0" class="ledger-empty">
        <p>正在加载算力流水…</p>
      </div>
      <div v-else-if="creditsStore.ledgerError && creditsStore.ledger.length === 0" class="ledger-empty">
        <p>{{ creditsStore.ledgerError }}</p>
        <button type="button" class="btn btn-secondary" @click="creditsStore.refreshLedger()">
          重试
        </button>
      </div>
      <div v-else-if="!entries.length" class="ledger-empty">
        <p>{{ ledgerFilter ? '最近 50 条记录中没有对应流水。' : '暂无算力变动记录。购买套餐或完成创作后可在此查看。' }}</p>
      </div>
      <div v-else class="ledger-list">
        <div
          v-for="item in entries"
          :key="item.ledgerId"
          class="ledger-item"
        >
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
              <RouterLink v-if="item.bizType === 'TASK'" class="error-link" :to="{ path:'/create', query:{ task:item.bizId } }">查看任务</RouterLink>
              <RouterLink v-if="item.bizType === 'ORDER'" class="error-link" :to="{ path:'/credits/orders', query:{ order:item.bizId } }">查找订单</RouterLink>
              <span class="mono">关联业务号：{{ item.bizId }}</span>
              <span class="tabular-nums">记录时间：{{ formatLocalDateTime(item.createdAt) }}</span>
            </div>
          </div>
        </div>
      </div>
    </section>

    <!-- Purchase Confirmation Modal -->
    <ConfirmModal
      :open="Boolean(confirmTarget)"
      :title="confirmTarget?.orderType === 'SECKILL' ? '确认参与限时抢购' : '确认购买算力套餐'"
      :message="showcase ? '只读示例，仅展示确认流程，不会创建订单。' : '请核对实付金额与到账点数，确认后进入模拟支付。'"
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
          <span>演示支付，不会真实扣款。</span>
        </div>

        <div v-if="purchaseError" class="notice-banner danger confirm-error" role="alert">
          <div>
            <div>{{ purchaseError.message }}</div>
            <div
              v-if="purchaseError.existingRequestId"
              class="error-link-wrap"
            >
              <RouterLink
                :to="`/purchases/${purchaseError.existingRequestId}`"
                class="error-link"
                @click="confirmTarget = null"
              >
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
.header-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
}

.credits-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.balance-panel {
  padding: var(--space-6);
  margin-bottom: var(--space-5);
}

.metrics-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-5);
}

.metric-cell {
  padding-right: var(--space-4);
  border-right: 1px solid var(--border-subtle);
}

.metric-cell:last-child {
  border-right: none;
  padding-right: 0;
}

.metric-label {
  font-size: 13px;
  color: var(--text-secondary);
}

.metric-value {
  margin-top: 6px;
  font-size: 30px;
  line-height: 1.15;
  font-weight: 600;
  color: var(--text-primary);
}

.metric-value.primary {
  color: var(--brand-primary);
}

.metric-unit {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-secondary);
}

.metric-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--text-muted);
}

.metric-skeleton {
  margin-top: 10px;
  width: 96px;
  height: 30px;
}

.pending-purchase-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  margin-bottom: var(--space-5);
}

.pending-purchase-banner {
  padding: 16px 20px;
}

.pending-purchase-body {
  display: flex;
  flex-direction: column;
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
  margin-top: 4px;
}

:global(html:has(.credits-page)) {
  scrollbar-gutter: stable;
}

.credits-nav {
  position: relative;
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: 16px;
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
  height: 36px;
  width: 98px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 500;
  border: 0;
  border-radius: 9px;
  transition: background var(--transition-fast), color var(--transition-fast);
}
.refresh-campaigns:hover:not(:disabled),.refresh-campaigns:focus-visible {
  background: var(--brand-soft);
  color: var(--brand-primary);
}
.refresh-campaigns:disabled { cursor: wait; }
.refresh-campaigns.refreshed { color: var(--tone-success-text); }
.tabs-bar {
  --tab-width: min(148px, calc(100% / 3));
  position: relative;
  display: grid;
  grid-template-columns: repeat(3, var(--tab-width));
  margin-right: 104px;
}

.tabs-bar::after {
  content: '';
  position: absolute;
  left: 0;
  bottom: -1px;
  width: var(--tab-width);
  height: 2px;
  background: var(--brand-primary);
  transition: transform 180ms ease-out;
}
.tabs-bar[data-active="campaigns"]::after { transform: translateX(100%); }
.tabs-bar[data-active="ledger"]::after { transform: translateX(200%); }

@media (prefers-reduced-motion: no-preference) {
  .credits-nav + section { animation: panel-in 160ms ease-out; }
}
@keyframes panel-in {
  from { opacity: .55; }
  to { opacity: 1; }
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 12px 0;
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 16px;
  font-weight: 600;
  transition: color 150ms ease-out;
}

.tab-btn:hover {
  color: var(--text-primary);
}

.tab-btn.active {
  color: var(--brand-primary);
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  font-size: 11px;
}

.packages-grid,.campaigns-grid { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:18px; }
.package-card,.campaign-card { display:flex; flex-direction:column; padding:22px; border-radius:18px; }
.package-card.recommended,.campaign-card.live { border-color:#aa9bfe; background:linear-gradient(#f1edff,white 84%); }
.pkg-title-row,.pkg-numbers { display:flex; justify-content:space-between; align-items:center; gap:8px; }
.pkg-title { font-size:18px; margin:0; }
.pkg-numbers { margin:13px 0 2px; }
.pkg-credits { font-size:36px; line-height:1.2; }
.pkg-credits span,.pkg-price span { font-size:13px; color:var(--text-secondary); font-weight:500; }
.tokens { color:#7150d8; }
.package-card:nth-child(2) .tokens { color:#278abb; }
.package-card:nth-child(3) .tokens { color:#e4872a; }
.pkg-sub { margin:0 0 16px; font-size:13px; color:var(--text-secondary); flex:1; }
.pkg-price { font-size:23px; font-weight:650; display:flex; gap:10px; flex-wrap:wrap; align-items:baseline; padding:12px 0; border-top:1px solid var(--border-subtle); }
.offer-error { margin-bottom:14px; font-size:14px; }
.offer-error button { flex-shrink:0; }
.no-offers { padding:34px 10px; text-align:center; color:var(--brand-primary); }
.no-offers h2 { margin:12px 0 22px; font-size:18px; color:var(--text-primary); }
.save { font-size:13px; color:#a33410; background:#ffebce; padding:2px 6px; border-radius:6px; }
@media (min-width: 769px) {
  .campaigns-grid:has(> :nth-child(2):last-child) { grid-template-columns: repeat(2,minmax(0,1fr)); }
}

.campaign-card {
  gap: 14px;
}

.campaign-card.soldout {
  opacity: 0.72;
}

.camp-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.camp-title {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
}

.camp-pricing {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.camp-price {
  font-size: 28px;
  font-weight: 600;
  color: var(--brand-primary);
}

.camp-origin {
  font-size: 14px;
  color: var(--text-muted);
  text-decoration: line-through;
}

.camp-credits {
  font-size: 13px;
  color: var(--text-secondary);
}

.camp-meta {
  padding-top: var(--space-4);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 13px;
}

.camp-meta-row span:first-child { white-space:nowrap; }
.camp-meta-row span:last-child { text-align:right; text-wrap:balance; }
.camp-meta-row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  color: var(--text-secondary);
}

.camp-action {
  margin-top: auto;
}

.load-more-wrap {
  margin-top: var(--space-6);
  display: flex;
  justify-content: center;
}

.ledger-panel {
  padding: var(--space-6);
}

.ledger-head {
  padding-bottom: var(--space-4);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.ledger-sub {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--text-muted);
}

.ledger-empty {
  padding: var(--space-10) var(--space-4);
  text-align: center;
  color: var(--text-secondary);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
}

.ledger-empty p {
  margin: 0;
}

.ledger-item {
  border-bottom: 1px solid var(--border-subtle);
}

.ledger-item:last-child {
  border-bottom: none;
}

.ledger-row-btn {
  width: 100%;
  padding: 15px 4px;
  border: none;
  background: transparent;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  text-align: left;
}

.ledger-row-btn:hover {
  background: var(--bg-subtle);
}

.ledger-row-left {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.ledger-summary {
  font-size: 14px;
  color: var(--text-primary);
}

.ledger-row-right {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--text-muted);
  font-size: 13px;
  white-space: nowrap;
}

.ledger-detail {
  padding: 12px 16px 14px;
  margin-bottom: 10px;
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  font-size: 13px;
  color: var(--text-secondary);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ledger-detail-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 12px;
  color: var(--text-muted);
}

.confirm-summary {
  margin-top: 16px;
  padding: 14px 16px;
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.confirm-line {
  display: flex;
  justify-content: space-between;
  font-size: 14px;
  color: var(--text-secondary);
}

.confirm-line strong {
  color: var(--text-primary);
}

.confirm-line.highlight {
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  font-size: 15px;
}

.confirm-line.highlight strong {
  color: var(--brand-primary);
  font-size: 18px;
}

.demo-pay-note {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-muted);
}

.confirm-error {
  margin-top: 4px;
}

.error-link-wrap {
  margin-top: 6px;
}

.error-link {
  color: var(--brand-primary);
  font-weight: 500;
  text-decoration: underline;
}

.error-sub {
  margin-top: 4px;
  font-size: 12px;
}

@media (max-width: 768px) {
  .metrics-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .metric-cell {
    border-right: none;
    padding-right: 0;
  }

  .packages-grid,
  .campaigns-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .ledger-row-btn {
    flex-direction: column;
    align-items: flex-start;
  }
}
.credits-header { align-items:center; margin-bottom:18px; }
.balance-panel { padding:16px 20px; margin-bottom:14px; }
.metric-hint { display:none; }
.metric-value { font-size:23px; }
@media(max-width:950px) { .package-card,.campaign-card { padding:16px; } .tokens { width:60px; } }
@media(max-width:640px) {
  .credits-header { display:grid; grid-template-columns:auto minmax(0,1fr); gap:8px; }
  .credits-header .page-title { white-space:nowrap; }
  .credits-header>div:first-child { display:contents; }
  .credits-header .page-subtitle { grid-row:2; grid-column:1/-1; font-size:13px; margin:0; }
  .header-actions { justify-content:flex-end; }
  .header-actions .btn { padding:0 9px; min-height:36px; font-size:13px; }
  .tabs-bar { --tab-width: calc(100% / 3); margin-right:42px; }
  .refresh-campaigns { height:40px; width:40px; }
  .refresh-campaigns span { position:absolute; width:1px; height:1px; overflow:hidden; clip-path:inset(50%); }
  .tab-btn { padding:11px 0; gap:4px; font-size:14px; }
  .tab-count { padding-inline:4px; }
  .pkg-numbers { margin:4px 0; }
  .pkg-sub { margin-bottom:8px; }
  .pkg-price { padding:8px 0; }
  .metrics-grid { gap:10px; }
  .metric-value { font-size:19px; }
  .balance-panel { padding:12px; }
}
@media(max-width:450px) { .tab-btn svg { display:none; } }
@media(max-width:345px) { .tab-count { display:none; } }
</style>
