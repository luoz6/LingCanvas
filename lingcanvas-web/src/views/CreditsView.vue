<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhCaretDown,
  PhCaretUp,
  PhClock,
  PhCoins,
  PhLightning,
  PhReceipt,
  PhShieldCheck,
  PhSpinnerGap,
  PhWarningCircle
} from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import { fetchPurchaseStatus, submitPurchase } from '@/api/purchases'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore, type PendingPurchaseSubmission } from '@/stores/credits'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useUiStore } from '@/stores/ui'
import type { CampaignViewModel, CreditPackageViewModel } from '@/types/api'
import { describeLedgerEntry } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'
import {
  createIdempotencyKey,
  formatCountdown,
  formatFenToYuan,
  formatLocalDateTime
} from '@/utils/format'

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
const activeTab = ref<CreditsTab>('packages')
const nowMs = ref(Date.now())
let ticker: number | null = null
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

function syncTabFromQuery(): void {
  const q = route.query.tab as string | undefined
  if (q === 'campaigns' && catalogStore.visibleCampaigns.length > 0) {
    activeTab.value = 'campaigns'
  } else if (q === 'ledger') {
    activeTab.value = 'ledger'
  } else if (q === 'packages') {
    activeTab.value = 'packages'
  }
}

onMounted(async () => {
  await Promise.all([catalogStore.loadPackages(), catalogStore.loadCampaigns()])
  if (disposed) return
  syncTabFromQuery()
  if (authStore.isLoggedIn) {
    void creditsStore.refreshBalance()
    if (activeTab.value === 'ledger') {
      void creditsStore.refreshLedger()
    }
  }
  ticker = window.setInterval(() => {
    nowMs.value = Date.now()
    catalogStore.refreshClock()
  }, 1000)
})

onBeforeUnmount(() => {
  disposed = true
  if (ticker !== null) window.clearInterval(ticker)
})

watch(() => route.query.tab, syncTabFromQuery)

watch(activeTab, (tab) => {
  if (tab === 'ledger' && authStore.isLoggedIn) {
    void creditsStore.refreshLedger()
  }
  if (tab === 'campaigns') {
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

watch(
  () => catalogStore.visibleCampaigns.length,
  (len) => {
    if (len === 0 && activeTab.value === 'campaigns') {
      activeTab.value = 'packages'
    }
  }
)

function openNormalConfirm(pkg: CreditPackageViewModel): void {
  purchaseError.value = null
  if (!authStore.isLoggedIn) {
    uiStore.openLoginModal('登录后即可选择套餐并进入模拟支付流程。')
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
  purchaseError.value = null
  if (!authStore.isLoggedIn) {
    uiStore.openLoginModal('登录后即可参与限时算力活动。')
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
  creditsStore.upsertPendingPurchase({ ...target, state: 'IN_FLIGHT' })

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
      orderStatus: 'ACCEPTED',
      fulfillmentStatus: 'NONE',
      createdAt: new Date().toISOString()
    })

    if (disposed) return
    if (fromModal) confirmTarget.value = null
    openPurchaseProgress(accepted.requestId, target.templateId)
  } catch (err) {
    if (authStore.session !== session) return
    const uncertain =
      !(err instanceof ApiError) || err.isNetworkError || err.status >= 500

    if (uncertain) {
      // Transition to UNCERTAIN in keyed collection so multiple pending purchases never overwrite each other (P1)
      creditsStore.upsertPendingPurchase({ ...target, state: 'UNCERTAIN' })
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

    // Confirmed 4xx rejection from server -> safe to remove this specific key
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
  if (!confirmTarget.value) return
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
    const status = await fetchPurchaseStatus(pending.idempotencyKey)
    if (authStore.session !== session) return
    creditsStore.recordLocalPurchase({
      requestId: status.requestId,
      purchaseNo: status.purchaseNo,
      orderNo: status.orderNo,
      orderType: pending.orderType,
      packageId: pending.packageId,
      packageTitle: pending.packageTitle,
      campaignId: pending.campaignId,
      amountFen: status.amountFen,
      credits: status.credits,
      orderStatus: status.orderStatus,
      fulfillmentStatus: status.fulfillmentStatus,
      createdAt: pending.createdAt
    })
    creditsStore.removePendingPurchase(pending.idempotencyKey)
    if (disposed) return
    uiStore.pushToast('已核对到原购买记录，正在前往订单进度页。', 'success')
    openPurchaseProgress(status.requestId, pending.templateId)
  } catch (err) {
    if (authStore.session !== session) return
    if (err instanceof ApiError && err.status === 404) {
      creditsStore.removePendingPurchase(pending.idempotencyKey)
      uiStore.pushToast('服务端确认原请求未建单，已释放原请求号，可重新选择套餐。', 'neutral')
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
  if (pending.state === 'IN_FLIGHT') return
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
  const diff = new Date(camp.startAt).getTime() - nowMs.value
  return formatCountdown(diff)
}

</script>

<template>
  <main class="page-container">
    <RouterLink v-if="returnTemplate"
      class="btn btn-ghost" :to="{ path: '/create', query: { templateId: returnTemplate } }">返回模板草稿</RouterLink>
    <div class="page-header credits-header">
      <div>
        <h1 class="page-title">算力中心</h1>
        <p class="page-subtitle">
          查看可用与冻结算力，选择套餐或限时活动补充点数。本环境仅提供演示支付，不会产生真实扣款。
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

    <!-- Balance Summary Strip -->
    <section class="balance-panel panel" aria-label="算力余额概览">
      <div v-if="!authStore.isLoggedIn" class="guest-balance-row">
        <div>
          <div class="guest-balance-title">当前为访客模式，可先浏览算力套餐与限时活动</div>
          <div class="guest-balance-sub">登录后即可查看当前可用点数、冻结状态与近 50 条算力流水。</div>
        </div>
        <button
          type="button"
          class="btn btn-primary"
          @click="uiStore.openLoginModal('登录后查看你的算力余额、流水记录并购买套餐。')"
        >
          登录查看余额
        </button>
      </div>

      <div v-else class="metrics-grid">
        <div class="metric-cell">
          <div class="metric-label">可用算力</div>
          <div v-if="showBalanceSkeleton" class="skeleton metric-skeleton" />
          <div v-else class="metric-value primary tabular-nums">
            {{ creditsStore.balance!.available }} <span class="metric-unit">点</span>
          </div>
          <div class="metric-hint">可直接用于提交新创作任务</div>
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
                  : '上次购买请求结果未知，已保留原请求号'
              }}
            </strong>
          </div>
          <p class="pending-purchase-desc tabular-nums">
            {{ pending.packageTitle }}（{{ formatFenToYuan(pending.priceFen) }} ·
            {{ pending.credits }} 点） · 请求号
            <span class="mono">{{ pending.idempotencyKey }}</span>
          </p>
          <div v-if="pending.state === 'UNCERTAIN'" class="pending-purchase-actions">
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
    <div class="tabs-bar" role="tablist">
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'packages'"
        class="tab-btn"
        :class="{ active: activeTab === 'packages' }"
        @click="activeTab = 'packages'"
      >
        <PhCoins :size="16" />
        <span>普通套餐</span>
      </button>

      <button
        v-if="catalogStore.visibleCampaigns.length > 0"
        type="button"
        role="tab"
        :aria-selected="activeTab === 'campaigns'"
        class="tab-btn"
        :class="{ active: activeTab === 'campaigns' }"
        @click="activeTab = 'campaigns'"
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
        @click="activeTab = 'ledger'"
      >
        <PhReceipt :size="16" />
        <span>算力流水</span>
      </button>
    </div>

    <!-- Tab 1: Ordinary Packages -->
    <section v-if="activeTab === 'packages'" aria-label="普通算力套餐">
      <div v-if="catalogStore.packagesError && catalogStore.packages.length === 0" class="notice-banner danger" role="alert">
        <span>{{ catalogStore.packagesError }}</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="catalogStore.loadPackages()">
          <PhArrowsClockwise :size="15" />
          <span>重试</span>
        </button>
      </div>

      <div v-else class="packages-grid">
        <article
          v-for="pkg in catalogStore.packages"
          :key="pkg.packageId"
          class="package-card panel"
          :class="{ recommended: pkg.recommended }"
        >
          <div class="pkg-top">
            <div class="pkg-title-row">
              <h2 class="pkg-title">{{ pkg.title }}</h2>
              <span v-if="pkg.recommended" class="status-badge info">推荐起步</span>
            </div>
            <p class="pkg-sub">{{ pkg.subtitle }}</p>
          </div>

          <div class="pkg-numbers">
            <div class="pkg-credits tabular-nums">
              {{ pkg.credits }} <span>点</span>
            </div>
            <div class="pkg-price tabular-nums">
              {{ formatFenToYuan(pkg.priceFen) }}
            </div>
            <div class="pkg-unit-hint tabular-nums">
              约可创作 {{ Math.floor(pkg.credits / 10) }} 张演示作品 · 模拟支付
            </div>
          </div>

          <button
            type="button"
            class="btn btn-lg btn-block"
            :class="pkg.recommended ? 'btn-primary' : 'btn-secondary'"
            @click="openNormalConfirm(pkg)"
          >
            选择此套餐
          </button>
        </article>
      </div>
    </section>

    <!-- Tab 2: Flash Campaigns (hidden completely when empty) -->
    <section
      v-else-if="activeTab === 'campaigns' && catalogStore.visibleCampaigns.length > 0"
      class="campaigns-list"
      aria-label="限时抢购活动"
    >
      <div class="campaign-disclaimer">
        剩余份数为查询时的库存快照，最终是否抢购成功以服务端受理结果为准。
      </div>
      <div class="campaigns-grid">
        <article
          v-for="camp in catalogStore.visibleCampaigns"
          :key="camp.campaignId"
          class="campaign-card panel"
          :class="{ soldout: camp.phase === 'SOLD_OUT' }"
        >
          <div class="camp-head">
            <h2 class="camp-title">{{ camp.title }}</h2>
            <span v-if="camp.phase === 'ACTIVE'" class="status-badge success">进行中</span>
            <span v-else-if="camp.phase === 'UPCOMING'" class="status-badge info">即将开始</span>
            <span v-else class="status-badge neutral">已售罄</span>
          </div>

          <div class="camp-pricing tabular-nums">
            <span class="camp-price">{{ formatFenToYuan(camp.priceFen) }}</span>
            <span v-if="camp.originalPriceFen !== null" class="camp-origin">
              {{ formatFenToYuan(camp.originalPriceFen) }}
            </span>
            <span class="camp-credits">含 {{ camp.credits }} 点</span>
          </div>

          <div class="camp-meta">
            <div class="camp-meta-row">
              <span>活动时间</span>
              <span class="tabular-nums">
                {{ formatLocalDateTime(camp.startAt) }} 至 {{ formatLocalDateTime(camp.endAt) }}
              </span>
            </div>
            <div class="camp-meta-row">
              <span>当前剩余快照</span>
              <span class="tabular-nums">{{ camp.available }} 份</span>
            </div>
          </div>

          <div class="camp-action">
            <button
              v-if="camp.phase === 'ACTIVE'"
              type="button"
              class="btn btn-primary btn-lg btn-block"
              @click="openCampaignConfirm(camp)"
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
              <span class="tabular-nums">距开始 {{ campaignStartCountdown(camp) }}</span>
            </button>
            <button v-else type="button" class="btn btn-secondary btn-lg btn-block" disabled>
              本场已售罄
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
      <div v-else-if="creditsStore.ledger.length === 0" class="ledger-empty">
        <p>暂无算力变动记录。购买套餐或完成创作后，流水会按时间倒序展示在这里。</p>
      </div>
      <div v-else class="ledger-list">
        <div
          v-for="item in creditsStore.ledger"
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
      message="请核对以下实付金额与到账点数。确认后将创建订单并进入模拟支付流程。"
      :confirm-label="confirmTarget ? `确认下单 · ${formatFenToYuan(confirmTarget.priceFen)}` : '确认下单'"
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
              v-if="purchaseError.code === 'ALREADY_RESERVED' && purchaseError.existingRequestId"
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

.guest-balance-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.guest-balance-title {
  font-size: 16px;
  font-weight: 600;
}

.guest-balance-sub {
  margin-top: 4px;
  font-size: 14px;
  color: var(--text-secondary);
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

.tabs-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: var(--space-6);
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 12px 16px;
  border: none;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 14px;
  font-weight: 500;
  margin-bottom: -1px;
}

.tab-btn:hover {
  color: var(--text-primary);
}

.tab-btn.active {
  color: var(--brand-primary);
  border-bottom-color: var(--brand-primary);
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  font-size: 11px;
}

.packages-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-5);
}

.package-card {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: var(--space-6);
}

.package-card.recommended {
  border-color: var(--brand-soft-border);
  box-shadow: 0 0 0 1px var(--brand-soft-border);
}

.pkg-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.pkg-title {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
}

.pkg-sub {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--text-secondary);
}

.pkg-numbers {
  padding: var(--space-4) 0;
  border-top: 1px solid var(--border-subtle);
  border-bottom: 1px solid var(--border-subtle);
}

.pkg-credits {
  font-size: 32px;
  font-weight: 600;
  line-height: 1.15;
}

.pkg-credits span {
  font-size: 15px;
  font-weight: 500;
  color: var(--text-secondary);
}

.pkg-price {
  margin-top: 8px;
  font-size: 20px;
  font-weight: 600;
  color: var(--brand-primary);
}

.pkg-unit-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--text-muted);
}

.campaign-disclaimer {
  margin-bottom: var(--space-4);
  font-size: 13px;
  color: var(--text-muted);
}

.campaigns-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-5);
}

.campaign-card {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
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
</style>
