<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhArrowLeft,
  PhArrowsClockwise,
  PhCheckCircle,
  PhClockCountdown,
  PhShieldCheck,
  PhSpinnerGap,
  PhWarningCircle,
  PhXCircle
} from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import { cancelOrder, submitMockPayment } from '@/api/purchases'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useUiStore } from '@/stores/ui'
import type { ApiPurchaseStatus } from '@/types/api'
import { formatApiErrorMessage, purchaseRejectionMessage } from '@/utils/errorMap'
import { formatCountdown, formatFenToYuan } from '@/utils/format'

const authStore = useAuthStore()
const creditsStore = useCreditsStore()
const uiStore = useUiStore()
const route = useRoute()
const batchDraft = useBatchDraftStore()
const returnTemplate = computed(() => batchDraft.ownedTemplateId(route.query.templateId, authStore.session?.userId))
const returnToCreation = computed(() => ({ path: '/create', query: { templateId: returnTemplate.value } }))

const requestId = computed(() => String(route.params.requestId || ''))
const statusData = ref<ApiPurchaseStatus | null>(null)
const initialLoading = ref(true)
const notFound = ref(false)
const inlineError = ref('')

const cancelling = ref(false)
const refreshing = ref(false)
const cancelModalOpen = ref(false)

// P2: Read order-scoped payment confirmation / uncertain / cancel hints from Pinia so state survives route hops
const orderPaymentHint = computed(() =>
  creditsStore.getOrderPaymentHint(statusData.value?.orderNo)
)

const nowMs = ref(Date.now())
let clockTimer: number | null = null
let pollTimer: number | null = null
let pollAttempt = 0
const pollUntil = ref(0)
const retryAt = ref(0)
let loadingStatus = false
let fetchSeq = 0
let grantedRefreshed = false
let disposed = false

const localRecord = computed(() => creditsStore.findLocalPurchaseByRequestId(requestId.value))

const remainingMs = computed(() => {
  if (!statusData.value?.expireAt) return 0
  return Math.max(0, new Date(statusData.value.expireAt).getTime() - nowMs.value)
})

const isExpiredLocally = computed(() => {
  if (!statusData.value || statusData.value.orderStatus !== 'PENDING_PAYMENT') return false
  if (!statusData.value.expireAt) return false
  return remainingMs.value <= 0
})

const isTerminal = computed(() => {
  if (!statusData.value) return false
  return (
    ['CLOSED', 'REJECTED'].includes(statusData.value.orderStatus) ||
    (statusData.value.orderStatus === 'PAID' && statusData.value.fulfillmentStatus === 'GRANTED')
  )
})
const pollingElapsed = computed(() => !isTerminal.value && pollUntil.value > 0 && nowMs.value >= pollUntil.value)

const effectivePhase = computed<
  | 'LOADING'
  | 'LOAD_ERROR'
  | 'UNAUTH'
  | 'NOT_FOUND'
  | 'ACCEPTED'
  | 'QUEUED'
  | 'REJECTED'
  | 'PENDING_PAYMENT'
  | 'PAYMENT_IN_FLIGHT'
  | 'PAYMENT_UNCERTAIN'
  | 'CLOSING'
  | 'PAID_PENDING'
  | 'PAID_GRANTED'
  | 'CLOSED'
>(() => {
  if (!authStore.isLoggedIn) return 'UNAUTH'
  if (notFound.value) return 'NOT_FOUND'
  // P2-4: Surface initial load errors explicitly instead of showing "正在创建订单" spinner
  if (!statusData.value) {
    return !initialLoading.value && inlineError.value ? 'LOAD_ERROR' : 'LOADING'
  }

  const s = statusData.value
  const hint = orderPaymentHint.value
  if (s.orderStatus === 'QUEUED' || s.orderStatus === 'REJECTED') return s.orderStatus
  if (s.orderStatus === 'PAID' && s.fulfillmentStatus === 'GRANTED') return 'PAID_GRANTED'
  if (s.orderStatus === 'PAID') return 'PAID_PENDING'
  if (s.orderStatus === 'CLOSED') return 'CLOSED'
  // P2: Persisted per-order PAID receipt stays locked into PAID_PENDING even across page navigation
  if (hint === 'PAID_CONFIRMED') return 'PAID_PENDING'
  if (hint === 'PAYMENT_IN_FLIGHT') return 'PAYMENT_IN_FLIGHT'
  if (s.orderStatus === 'CLOSING' || hint === 'CANCEL_REQUESTED' || isExpiredLocally.value) {
    return 'CLOSING'
  }
  if (hint === 'UNCERTAIN') return 'PAYMENT_UNCERTAIN'
  if (s.orderStatus === 'PENDING_PAYMENT') return 'PENDING_PAYMENT'
  return 'ACCEPTED'
})

function stopPolling(): void {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

function schedulePoll(returning = false): void {
  stopPolling()
  if (disposed || !authStore.isLoggedIn || notFound.value || isTerminal.value || loadingStatus || document.hidden) return
  const now = Date.now()
  if (now >= pollUntil.value) return

  const ceiling = [1000, 2000, 4000, 5000][Math.min(Math.max(0, pollAttempt - 1), 3)]
  const delay = pollAttempt === 0 || returning ? 300 + Math.random() * 500 : ceiling * (0.5 + Math.random() * 0.5)
  const cooldown = Math.max(0, creditsStore.nextStatusCheck(requestId.value) - now)
  const wait = Math.max(delay, cooldown) + (cooldown >= delay ? Math.random() * 500 : 0)
  if (now + wait >= pollUntil.value) return
  pollTimer = window.setTimeout(async () => {
    pollAttempt += 1
    await loadStatus(false)
    schedulePoll()
  }, wait)
}

async function loadStatus(manual = false): Promise<void> {
  if (disposed || !authStore.isLoggedIn || !requestId.value) {
    initialLoading.value = false
    return
  }
  if (document.hidden || loadingStatus || Date.now() < creditsStore.nextStatusCheck(requestId.value)) return
  const seq = ++fetchSeq
  loadingStatus = true
  if (manual) refreshing.value = true
  try {
    const data = await creditsStore.queryPurchaseStatus(requestId.value)
    if (seq !== fetchSeq) return
    statusData.value = data
    notFound.value = false
    inlineError.value = ''
    retryAt.value = 0
    creditsStore.syncLocalPurchaseFromStatus(data)

    if (data.orderStatus === 'PAID' && data.fulfillmentStatus === 'GRANTED') {
      creditsStore.clearOrderPaymentHint(data.orderNo)
      stopPolling()
      if (!grantedRefreshed) {
        grantedRefreshed = true
        void Promise.all([creditsStore.refreshBalance(), creditsStore.refreshLedger()])
      }
    } else if (data.orderStatus === 'CLOSED' || data.orderStatus === 'REJECTED') {
      creditsStore.clearOrderPaymentHint(data.orderNo)
      stopPolling()
    } else if (data.orderStatus === 'PAID' && data.orderNo) {
      creditsStore.setOrderPaymentHint(data.orderNo, 'PAID_CONFIRMED')
    }
  } catch (err) {
    if (seq !== fetchSeq) return
    retryAt.value = creditsStore.nextStatusCheck(requestId.value)
    if (err instanceof ApiError && err.status === 404) {
      if (localRecord.value || creditsStore.pendingPurchases[requestId.value]) {
        inlineError.value = '暂未查到本次购买，请保留原请求号并稍后核对。'
      } else {
        notFound.value = true
        stopPolling()
      }
    } else {
      inlineError.value = formatApiErrorMessage(err, '暂时无法确认结果，稍后再查。')
    }
  } finally {
    if (seq === fetchSeq) {
      loadingStatus = false
      initialLoading.value = false
      refreshing.value = false
    }
  }
}

function handleVisibilityChange(): void {
  if (document.hidden) {
    stopPolling()
  } else if (authStore.isLoggedIn && !isTerminal.value && !notFound.value) {
    schedulePoll(true)
  }
}

function initPage(): void {
  stopPolling()
  fetchSeq += 1
  loadingStatus = false
  cancelModalOpen.value = false
  cancelling.value = false
  refreshing.value = false
  statusData.value = null
  notFound.value = false
  inlineError.value = ''
  grantedRefreshed = false
  initialLoading.value = true
  pollAttempt = 0
  nowMs.value = Date.now()
  retryAt.value = creditsStore.nextStatusCheck(requestId.value)
  pollUntil.value = nowMs.value + 30_000

  if (!authStore.isLoggedIn) {
    initialLoading.value = false
    return
  }
  schedulePoll()
}

onMounted(() => {
  void initPage()
  clockTimer = window.setInterval(() => {
    nowMs.value = Date.now()
  }, 1000)
  document.addEventListener('visibilitychange', handleVisibilityChange)
})

onBeforeUnmount(() => {
  disposed = true
  fetchSeq += 1
  stopPolling()
  if (clockTimer !== null) window.clearInterval(clockTimer)
  document.removeEventListener('visibilitychange', handleVisibilityChange)
})

watch(
  [requestId, () => authStore.session],
  () => {
    void initPage()
  },
  { flush: 'sync' }
)

async function handlePay(): Promise<void> {
  const session = authStore.session
  const orderNo = statusData.value?.orderNo
  if (!session || !orderNo || effectivePhase.value !== 'PENDING_PAYMENT') return
  inlineError.value = ''
  // Lock before the POST. A remounted page must see the same order's pending payment.
  creditsStore.setOrderPaymentHint(orderNo, 'PAYMENT_IN_FLIGHT')
  const stillPending = () =>
    authStore.session === session && creditsStore.getOrderPaymentHint(orderNo) === 'PAYMENT_IN_FLIGHT'
  try {
    const res = await submitMockPayment(orderNo)
    // A status poll may already have confirmed payment, fulfillment or closure.
    if (!stillPending()) return
    if (res.status === 'PAID') {
      creditsStore.setOrderPaymentHint(orderNo, 'PAID_CONFIRMED')
      uiStore.pushToast('模拟支付成功，正在确认算力到账…', 'neutral')
    } else {
      creditsStore.setOrderPaymentHint(orderNo, 'UNCERTAIN')
    }
  } catch (err) {
    if (!stillPending()) return
    creditsStore.setOrderPaymentHint(orderNo, 'UNCERTAIN')
    if (disposed || statusData.value?.orderNo !== orderNo) return
    inlineError.value = formatApiErrorMessage(err, '支付结果暂未确认，请刷新进度核对。')
  }
  if (disposed || statusData.value?.orderNo !== orderNo) return
  pollAttempt = 1
  pollUntil.value = Date.now() + 30_000
  await loadStatus(false)
  schedulePoll()
}

async function handleConfirmCancel(): Promise<void> {
  const session = authStore.session
  const orderNo = statusData.value?.orderNo
  if (!session || !orderNo || effectivePhase.value !== 'PENDING_PAYMENT') return
  cancelling.value = true
  inlineError.value = ''
  try {
    await cancelOrder(orderNo)
    if (authStore.session !== session) return
    creditsStore.setOrderPaymentHint(orderNo, 'CANCEL_REQUESTED')
    if (disposed || statusData.value?.orderNo !== orderNo) return
    cancelModalOpen.value = false
    pollAttempt = 1
    pollUntil.value = Date.now() + 30_000
    await loadStatus(false)
    schedulePoll()
  } catch (err) {
    if (authStore.session !== session || statusData.value?.orderNo !== orderNo) return
    cancelModalOpen.value = false
    inlineError.value = formatApiErrorMessage(err, '取消请求未能确认结果，请稍后刷新。')
  } finally {
    if (authStore.session === session && statusData.value?.orderNo === orderNo) cancelling.value = false
  }
}

async function handleManualRefresh(): Promise<void> {
  if (isTerminal.value || loadingStatus || Date.now() < creditsStore.nextStatusCheck(requestId.value)) return
  stopPolling()
  pollAttempt = 1
  pollUntil.value = Date.now() + 30_000
  await loadStatus(true)
  schedulePoll()
}

const statusView = computed(() => {
  switch (effectivePhase.value) {
    case 'UNAUTH':
      return {
        title: '登录后查看购买进度',
        subtitle: '请使用发起本次购买的账号登录，即可继续支付或核对到账状态。',
        tone: 'neutral' as const
      }
    case 'NOT_FOUND':
      return {
        title: '未找到该购买记录',
        subtitle: '请确认你登录的是发起购买的账号，或返回算力中心重新选择套餐。',
        tone: 'neutral' as const
      }
    case 'LOAD_ERROR':
      return {
        title: '暂时无法读取购买进度',
        subtitle: inlineError.value || '暂时无法确认结果，请保留当前页面并稍后刷新。',
        tone: 'warning' as const
      }
    case 'LOADING':
      return {
        title: localRecord.value ? '已受理，正在查询' : '正在查询购买进度',
        subtitle: '正在核对本次购买的最新状态。',
        tone: 'info' as const
      }
    case 'QUEUED':
      return {
        title: '正在排队，名额待确认',
        subtitle: '名额确认后才会创建付款订单。',
        tone: 'info' as const
      }
    case 'REJECTED':
      return {
        title: '本次购买未成功',
        subtitle: purchaseRejectionMessage(statusData.value?.rejectionCode),
        tone: 'danger' as const
      }
    case 'ACCEPTED':
      return {
        title: '正在创建订单',
        subtitle: '购买请求已受理，系统正在生成付款订单，建单完成后即可发起模拟支付。',
        tone: 'info' as const
      }
    case 'PENDING_PAYMENT':
      return {
        title: '等待付款',
        subtitle: '请在倒计时结束前完成演示支付。刷新页面不会重置 15 分钟付款窗口。',
        tone: 'warning' as const
      }
    case 'PAYMENT_IN_FLIGHT':
      return {
        title: '正在提交模拟支付',
        subtitle: '支付请求已发出，请等待回执。你可以稍后返回查看进度。',
        tone: 'info' as const
      }
    case 'PAYMENT_UNCERTAIN':
      return {
        title: '正在核对支付结果',
        subtitle: '支付请求已发出但尚未收到明确回执，请勿重复付款，可点击刷新进度确认状态。',
        tone: 'warning' as const
      }
    case 'CLOSING':
      return {
        title: '正在确认订单状态',
        subtitle:
          '付款入口已收起，系统正在核对最终状态；若支付先一步成功，仍会自动进入算力到账流程。',
        tone: 'warning' as const
      }
    case 'PAID_PENDING':
      return {
        title: '支付成功，算力到账中',
        subtitle: '正在确认到账，请勿重复付款。你可以先离开此页，算力到账后再返回创作。',
        tone: 'info' as const
      }
    case 'PAID_GRANTED':
      return {
        title: `${statusData.value?.credits ?? 0} 点已到账`,
        subtitle:
          '算力已加入你的可用余额并记入流水。回到创作工作台后仍需你手动点击生成，不会自动扣点。',
        tone: 'success' as const
      }
    case 'CLOSED':
      return {
        title: '订单已关闭',
        subtitle: '本次订单已关闭，可返回算力中心重新选择套餐；活动资格以再次提交结果为准。',
        tone: 'danger' as const
      }
  }
})
</script>

<template>
  <main class="page-container purchase-page">
    <div class="back-row">
      <RouterLink
        :to="route.query.from === 'orders' ? { name: 'purchase-history', query: { templateId: returnTemplate } } : '/credits'"
        class="back-link"
      >
        <PhArrowLeft :size="16" />
        <span>{{ route.query.from === 'orders' ? '返回购买记录' : '返回算力中心' }}</span>
      </RouterLink>
    </div>

    <section class="purchase-card panel">
      <div class="status-hero" :class="statusView.tone">
        <div class="status-icon-wrap">
          <PhCheckCircle v-if="effectivePhase === 'PAID_GRANTED'" :size="36" weight="fill" />
          <PhXCircle v-else-if="effectivePhase === 'CLOSED' || effectivePhase === 'REJECTED'" :size="36" weight="duotone" />
          <PhWarningCircle
            v-else-if="
              effectivePhase === 'PAYMENT_UNCERTAIN' ||
              effectivePhase === 'NOT_FOUND' ||
              effectivePhase === 'LOAD_ERROR'
            "
            :size="36"
            weight="duotone"
          />
          <PhClockCountdown
            v-else-if="effectivePhase === 'PENDING_PAYMENT'"
            :size="36"
            weight="duotone"
          />
          <PhSpinnerGap v-else :size="36" class="icon-spin" />
        </div>
        <div class="status-text">
          <h1 class="status-title">{{ statusView.title }}</h1>
          <p class="status-sub">{{ statusView.subtitle }}</p>
        </div>
      </div>

      <div v-if="pollingElapsed && authStore.isLoggedIn && !notFound" class="purchase-body">
        <p class="notice-banner" role="status">
          可稍后回来核对结果。
          <RouterLink :to="{ name: 'purchase-history', query: { templateId: returnTemplate } }">查看购买记录</RouterLink>
        </p>
      </div>
      <div v-if="effectivePhase === 'UNAUTH'" class="missing-actions">
        <button
          type="button"
          class="btn btn-primary"
          @click="uiStore.openLoginModal('登录后查看本次购买进度并继续支付。')"
        >
          立即登录
        </button>
      </div>

      <div v-else-if="effectivePhase === 'NOT_FOUND'" class="missing-actions">
        <RouterLink to="/credits" class="btn btn-primary">返回算力中心</RouterLink>
      </div>

      <!-- P2-4: Explicit initial load failure recovery view -->
      <div v-else-if="effectivePhase === 'LOAD_ERROR'" class="purchase-body">
        <div class="notice-banner danger" role="alert">
          <span>{{ inlineError }}</span>
        </div>

        <dl class="detail-list">
          <div v-if="localRecord?.packageTitle" class="detail-row">
            <dt>所选套餐</dt>
            <dd>{{ localRecord.packageTitle }}</dd>
          </div>
          <div class="detail-row">
            <dt>请求号</dt>
            <dd class="mono">{{ requestId }}</dd>
          </div>
          <div v-if="localRecord?.purchaseNo" class="detail-row">
            <dt>购买号</dt>
            <dd class="mono">{{ localRecord.purchaseNo }}</dd>
          </div>
        </dl>

        <div class="action-bar">
          <button
            type="button"
            class="btn btn-primary btn-lg"
            :disabled="refreshing || nowMs < retryAt"
            @click="handleManualRefresh"
          >
            <PhArrowsClockwise :size="16" :class="{ 'icon-spin': refreshing }" />
            <span>{{ refreshing ? '刷新中…' : '刷新进度' }}</span>
          </button>
          <RouterLink to="/credits" class="btn btn-secondary btn-lg">
            返回算力中心
          </RouterLink>
        </div>
      </div>

      <div v-else-if="statusData" class="purchase-body">
        <div class="amount-band">
          <div class="amount-item">
            <span class="amount-label">{{ effectivePhase === 'QUEUED' || effectivePhase === 'REJECTED' ? '活动报价' : '应付金额' }}</span>
            <strong class="amount-figure tabular-nums">{{ formatFenToYuan(statusData.amountFen) }}</strong>
          </div>
          <div class="amount-divider" />
          <div class="amount-item">
            <span class="amount-label">{{ effectivePhase === 'QUEUED' || effectivePhase === 'REJECTED' ? '套餐点数' : '到账点数' }}</span>
            <strong class="amount-figure credits tabular-nums">+{{ statusData.credits }} 点</strong>
          </div>
          <div v-if="effectivePhase === 'PENDING_PAYMENT' && statusData.expireAt" class="amount-divider" />
          <div v-if="effectivePhase === 'PENDING_PAYMENT' && statusData.expireAt" class="amount-item">
            <span class="amount-label">付款剩余时间</span>
            <strong class="amount-figure countdown tabular-nums">{{ formatCountdown(remainingMs) }}</strong>
          </div>
        </div>

        <div v-if="effectivePhase !== 'QUEUED' && effectivePhase !== 'REJECTED'" class="demo-banner">
          <PhShieldCheck :size="16" weight="duotone" />
          <span>演示支付，不会真实扣款。</span>
        </div>

        <div v-if="inlineError" class="notice-banner danger" role="alert">
          <span>{{ inlineError }}</span>
        </div>

        <dl class="detail-list">
          <div v-if="localRecord?.packageTitle" class="detail-row">
            <dt>所选套餐</dt>
            <dd>{{ localRecord.packageTitle }}</dd>
          </div>
          <div class="detail-row">
            <dt>请求号</dt>
            <dd class="mono">{{ statusData.requestId }}</dd>
          </div>
          <div class="detail-row">
            <dt>购买号</dt>
            <dd class="mono">{{ statusData.purchaseNo }}</dd>
          </div>
          <div v-if="statusData.orderNo || effectivePhase === 'ACCEPTED'" class="detail-row">
            <dt>订单号</dt>
            <dd class="mono">{{ statusData.orderNo || '建单中…' }}</dd>
          </div>
          <div v-if="effectivePhase === 'PAID_GRANTED' && creditsStore.balance" class="detail-row">
            <dt>当前可用余额</dt>
            <dd class="tabular-nums">
              <strong>{{ creditsStore.balance.available }} 点</strong>
            </dd>
          </div>
        </dl>

        <div class="action-bar">
          <RouterLink v-if="effectivePhase === 'REJECTED'" class="btn btn-primary btn-lg"
            :to="{ name: 'credits', query: { tab: 'campaigns', templateId: returnTemplate } }">
            查看活动与最新报价
          </RouterLink>
          <template v-else-if="effectivePhase === 'PENDING_PAYMENT'">
            <button
              type="button"
              class="btn btn-primary btn-lg"
              :disabled="!statusData.orderNo"
              @click="handlePay"
            >
              模拟支付 {{ formatFenToYuan(statusData.amountFen) }}
            </button>
            <button
              type="button"
              class="btn btn-secondary btn-lg"
              :disabled="!statusData.orderNo"
              @click="cancelModalOpen = true"
            >
              取消订单
            </button>
          </template>

          <template
            v-else-if="
              effectivePhase === 'ACCEPTED' || effectivePhase === 'QUEUED' ||
              effectivePhase === 'PAYMENT_IN_FLIGHT' ||
              effectivePhase === 'CLOSING' ||
              effectivePhase === 'PAYMENT_UNCERTAIN' ||
              effectivePhase === 'PAID_PENDING'
            "
          >
            <button
              type="button"
              class="btn btn-secondary btn-lg"
              :disabled="refreshing || nowMs < retryAt"
              @click="handleManualRefresh"
            >
              <PhArrowsClockwise :size="16" :class="{ 'icon-spin': refreshing }" />
              <span>{{ refreshing ? '刷新中…' : '刷新进度' }}</span>
            </button>
            <RouterLink
              v-if="effectivePhase === 'PAID_PENDING'"
              :to="returnToCreation"
              class="btn btn-ghost btn-lg"
            >
              先回工作台等待
            </RouterLink>
          </template>

          <template v-else-if="effectivePhase === 'PAID_GRANTED'">
            <RouterLink v-if="statusData?.orderNo" class="btn btn-secondary"
              :to="{ path:'/credits', query:{ tab:'ledger', order:statusData.orderNo, templateId:returnTemplate } }">查看到账流水</RouterLink>
            <RouterLink :to="returnToCreation" class="btn btn-primary btn-lg">
              {{ returnTemplate ? '返回模板继续创作' : '返回创作' }}
            </RouterLink>
            <RouterLink to="/credits?tab=ledger" class="btn btn-secondary btn-lg">
              查看算力流水
            </RouterLink>
          </template>

          <template v-else-if="effectivePhase === 'CLOSED'">
            <RouterLink to="/credits" class="btn btn-primary btn-lg">
              返回算力套餐
            </RouterLink>
            <RouterLink to="/create" class="btn btn-secondary btn-lg">
              返回工作台
            </RouterLink>
          </template>
        </div>
      </div>

      <div v-else class="missing-actions">
        <div class="loading-row">
          <PhSpinnerGap :size="18" class="icon-spin" />
          <span>正在查询购买进度…</span>
        </div>
      </div>
    </section>

    <ConfirmModal
      :open="cancelModalOpen"
      title="确认取消本次订单？"
      message="取消后将收起付款入口并向服务端确认关单。如果支付已在服务端先一步成功，订单仍会按到账流程处理。"
      confirm-label="确认取消订单"
      cancel-label="继续付款"
      danger
      :loading="cancelling"
      @confirm="handleConfirmCancel"
      @cancel="cancelModalOpen = false"
    />
  </main>
</template>

<style scoped>
.purchase-page {
  max-width: 760px;
}

.back-row {
  margin-bottom: var(--space-4);
}

.back-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  color: var(--text-secondary);
}

.back-link:hover {
  color: var(--text-primary);
}

.purchase-card {
  overflow: hidden;
}

.status-hero {
  padding: var(--space-6);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: flex-start;
  gap: 16px;
}

.status-hero.info {
  background: var(--tone-info-bg);
  color: var(--tone-info-text);
}

.status-hero.warning {
  background: var(--tone-warning-bg);
  color: var(--tone-warning-text);
}

.status-hero.success {
  background: var(--tone-success-bg);
  color: var(--tone-success-text);
}

.status-hero.danger {
  background: var(--tone-danger-bg);
  color: var(--tone-danger-text);
}

.status-hero.neutral {
  background: var(--bg-subtle);
  color: var(--text-secondary);
}

.status-icon-wrap {
  flex-shrink: 0;
  margin-top: 2px;
}

.status-title {
  margin: 0;
  font-size: 22px;
  font-weight: 600;
  line-height: 1.3;
}

.status-sub {
  margin: 6px 0 0;
  font-size: 14px;
  opacity: 0.92;
  line-height: 1.55;
}

.purchase-body {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.amount-band {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-5);
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
}

.amount-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  flex: 1;
}

.amount-label {
  font-size: 12px;
  color: var(--text-muted);
}

.amount-figure {
  font-size: 26px;
  line-height: 1.15;
  font-weight: 600;
  color: var(--text-primary);
}

.amount-figure.credits {
  color: var(--brand-primary);
}

.amount-figure.countdown {
  color: var(--tone-warning-text);
}

.amount-divider {
  width: 1px;
  height: 40px;
  background: var(--border-subtle);
}

.demo-banner {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text-secondary);
}

.detail-list {
  margin: 0;
  border-top: 1px solid var(--border-subtle);
}

.detail-row {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  gap: 16px;
  padding: 12px 0;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 14px;
}

.detail-row dt {
  color: var(--text-muted);
  flex-shrink: 0;
}

.detail-row dd {
  margin: 0;
  color: var(--text-primary);
  text-align: right;
  word-break: break-all;
}

.action-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 4px;
}

.missing-actions {
  padding: var(--space-6);
}

.loading-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--text-secondary);
  font-size: 14px;
}

@media (max-width: 640px) {
  .amount-band {
    flex-direction: column;
    align-items: flex-start;
  }

  .amount-divider {
    width: 100%;
    height: 1px;
  }

  .action-bar .btn {
    width: 100%;
  }
}
</style>
