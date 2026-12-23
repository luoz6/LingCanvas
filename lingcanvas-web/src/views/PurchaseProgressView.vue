<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhArrowLeft,
  PhArrowsClockwise,
  PhCheck,
  PhCheckCircle,
  PhClockCountdown,
  PhShieldCheck,
  PhSpinnerGap,
  PhWarningCircle,
  PhXCircle
} from '@phosphor-icons/vue'
import { ApiError } from '@/api/http'
import { cancelOrder, fetchPaymentChannels, submitMockPayment, syncOrderPayment } from '@/api/purchases'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCreditsStore } from '@/stores/credits'
import { useUiStore } from '@/stores/ui'
import type { ApiPaymentChannels, ApiPurchaseStatus } from '@/types/api'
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
const syncingAlipay = ref(false)
const cancelModalOpen = ref(false)
const paymentChannels = ref<ApiPaymentChannels>({
  mockEnabled: true,
  alipaySandboxEnabled: false,
  defaultChannel: 'MOCK'
})
const selectedChannel = ref<'MOCK' | 'ALIPAY_SANDBOX'>('MOCK')
const alipayLaunched = ref(false)
const alipayFormHtml = ref('')

function openAlipayFormInNewTab(formHtml: string): boolean {
  const popup = window.open('', '_blank')
  if (!popup) return false
  popup.document.open()
  popup.document.write(
    `<!DOCTYPE html><html><head><meta charset="utf-8"><title>正在跳转支付宝沙箱收银台…</title></head><body>${formHtml}</body></html>`
  )
  popup.document.close()
  return true
}

const orderPaymentHint = computed(() => creditsStore.getOrderPaymentHint(statusData.value?.orderNo))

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
  if (!statusData.value) {
    return !initialLoading.value && inlineError.value ? 'LOAD_ERROR' : 'LOADING'
  }

  const s = statusData.value
  const hint = orderPaymentHint.value
  if (s.orderStatus === 'QUEUED' || s.orderStatus === 'REJECTED') return s.orderStatus
  if (s.orderStatus === 'PAID' && s.fulfillmentStatus === 'GRANTED') return 'PAID_GRANTED'
  if (s.orderStatus === 'PAID') return 'PAID_PENDING'
  if (s.orderStatus === 'CLOSED') return 'CLOSED'
  if (hint === 'PAID_CONFIRMED') return 'PAID_PENDING'
  if (hint === 'PAYMENT_IN_FLIGHT') return 'PAYMENT_IN_FLIGHT'
  if (s.orderStatus === 'CLOSING' || hint === 'CANCEL_REQUESTED' || isExpiredLocally.value) {
    return 'CLOSING'
  }
  if (hint === 'UNCERTAIN') return 'PAYMENT_UNCERTAIN'
  if (s.orderStatus === 'PENDING_PAYMENT') return 'PENDING_PAYMENT'
  return 'ACCEPTED'
})

// Dynamic timeline steps adapting cleanly to Seckill vs Normal & terminal states
const isSeckillFlow = computed(
  () =>
    localRecord.value?.orderType === 'SECKILL' ||
    effectivePhase.value === 'QUEUED' ||
    effectivePhase.value === 'REJECTED' ||
    requestId.value.startsWith('SEC-')
)

const timelineSteps = computed(() => {
  const phase = effectivePhase.value
  if (phase === 'REJECTED') {
    return [
      { key: 'q', label: '排队受理', state: 'done' as const },
      { key: 'x', label: '未获名额', state: 'current' as const }
    ]
  }
  if (phase === 'CLOSED') {
    const base = isSeckillFlow.value
      ? [
          { key: 'q', label: '排队受理', state: 'done' as const },
          { key: 'a', label: '创建订单', state: 'done' as const },
          { key: 'b', label: '等待付款', state: 'done' as const },
          { key: 'y', label: '订单关闭', state: 'current' as const }
        ]
      : [
          { key: 'a', label: '创建订单', state: 'done' as const },
          { key: 'b', label: '等待付款', state: 'done' as const },
          { key: 'y', label: '订单关闭', state: 'current' as const }
        ]
    return base
  }

  const raw: { key: string; label: string }[] = isSeckillFlow.value
    ? [
        { key: 'QUEUED', label: '排队受理' },
        { key: 'ACCEPTED', label: '创建订单' },
        { key: 'PENDING_PAYMENT', label: '待付款' },
        ...(phase === 'PAYMENT_UNCERTAIN' || phase === 'CLOSING' || phase === 'PAYMENT_IN_FLIGHT'
          ? [{ key: 'VERIFY', label: '支付核对' }]
          : []),
        { key: 'PAID_PENDING', label: '已支付' },
        { key: 'PAID_GRANTED', label: '算力到账' }
      ]
    : [
        { key: 'ACCEPTED', label: '创建订单' },
        { key: 'PENDING_PAYMENT', label: '待付款' },
        ...(phase === 'PAYMENT_UNCERTAIN' || phase === 'CLOSING' || phase === 'PAYMENT_IN_FLIGHT'
          ? [{ key: 'VERIFY', label: '支付核对' }]
          : []),
        { key: 'PAID_PENDING', label: '已支付' },
        { key: 'PAID_GRANTED', label: '算力到账' }
      ]

  const activeKey =
    phase === 'PAYMENT_UNCERTAIN' || phase === 'CLOSING' || phase === 'PAYMENT_IN_FLIGHT' ? 'VERIFY' : phase
  const activeIdx = raw.findIndex((step) => step.key === activeKey)

  return raw.map((step, idx) => ({
    ...step,
    state: (activeIdx < 0 ? 'upcoming' : idx < activeIdx ? 'done' : idx === activeIdx ? 'current' : 'upcoming') as
      | 'done'
      | 'current'
      | 'upcoming'
  }))
})

const paymentSummaryLabel = computed(() => {
  switch (effectivePhase.value) {
    case 'PAID_PENDING':
    case 'PAID_GRANTED':
      return statusData.value ? `已支付 ${formatFenToYuan(statusData.value.amountFen)}` : '已支付'
    case 'PAYMENT_IN_FLIGHT':
    case 'PAYMENT_UNCERTAIN':
    case 'CLOSING':
      return '结果核对中（已暂停再次付款）'
    case 'PENDING_PAYMENT':
      return '待付款'
    default:
      return '未付款'
  }
})

const grantSummaryLabel = computed(() => {
  switch (effectivePhase.value) {
    case 'PAID_GRANTED':
      return `已发放 ${statusData.value?.credits ?? 0} 点`
    case 'PAID_PENDING':
      return '算力发放中'
    default:
      return '尚未发放'
  }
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

function loadPaymentChannelsIfAuthed(): void {
  if (!authStore.isLoggedIn) return
  void fetchPaymentChannels()
    .then((channels) => {
      paymentChannels.value = channels
      selectedChannel.value =
        channels.defaultChannel === 'ALIPAY_SANDBOX' && channels.alipaySandboxEnabled ? 'ALIPAY_SANDBOX' : 'MOCK'
    })
    .catch(() => {
      // Fallback to mock payment when channel discovery is unavailable.
    })
}

onMounted(() => {
  void initPage()
  loadPaymentChannelsIfAuthed()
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
    loadPaymentChannelsIfAuthed()
  },
  { flush: 'sync' }
)

async function handlePay(): Promise<void> {
  const session = authStore.session
  const orderNo = statusData.value?.orderNo
  if (!session || !orderNo || effectivePhase.value !== 'PENDING_PAYMENT') return
  inlineError.value = ''
  const chosen = selectedChannel.value
  if (chosen === 'ALIPAY_SANDBOX' && !paymentChannels.value.alipaySandboxEnabled) {
    inlineError.value = '支付宝沙箱密钥尚未配置，请在 deploy/ai/.env 填写 AI_ALIPAY_* 后重启支付服务，或切换使用模拟支付。'
    return
  }
  creditsStore.setOrderPaymentHint(orderNo, 'PAYMENT_IN_FLIGHT')
  const stillPending = () =>
    authStore.session === session && creditsStore.getOrderPaymentHint(orderNo) === 'PAYMENT_IN_FLIGHT'
  try {
    const res = await submitMockPayment(orderNo, chosen)
    if (!stillPending()) return
    if (res.status === 'PAID') {
      creditsStore.setOrderPaymentHint(orderNo, 'PAID_CONFIRMED')
      uiStore.pushToast(
        chosen === 'ALIPAY_SANDBOX' ? '支付宝沙箱付款已确认，正在发放算力…' : '模拟支付成功，正在确认算力到账…',
        'neutral'
      )
    } else if (res.status === 'PAYING' && res.payAction === 'REDIRECT_FORM' && res.payPayload) {
      alipayLaunched.value = true
      alipayFormHtml.value = res.payPayload
      creditsStore.setOrderPaymentHint(orderNo, 'UNCERTAIN')
      const opened = openAlipayFormInNewTab(res.payPayload)
      if (opened) {
        uiStore.pushToast('已在新标签页打开支付宝沙箱收银台，付款完成后点击「核对支付状态」即可到账。', 'neutral')
      } else {
        inlineError.value = '浏览器拦截了新标签页弹窗，请点击下方「重新打开收银台」按钮。'
      }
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
  pollUntil.value = Date.now() + 180_000
  await loadStatus(false)
  schedulePoll()
}

async function handleSyncAlipay(): Promise<void> {
  const orderNo = statusData.value?.orderNo
  if (!orderNo || syncingAlipay.value) return
  syncingAlipay.value = true
  inlineError.value = ''
  try {
    const res = await syncOrderPayment(orderNo)
    if (res.status === 'PAID') {
      creditsStore.setOrderPaymentHint(orderNo, 'PAID_CONFIRMED')
      uiStore.pushToast('已核对到支付宝沙箱付款成功，正在发放算力…', 'success')
    } else if (res.status === 'CLOSED') {
      uiStore.pushToast('支付宝侧交易已关闭。', 'warning')
    } else {
      uiStore.pushToast('尚未收到支付宝付款完成回执，请确认已在沙箱收银台完成付款。', 'neutral')
    }
    await loadStatus(true)
  } catch (err) {
    inlineError.value = formatApiErrorMessage(err, '暂时无法向支付宝沙箱查单，请稍后重试。')
  } finally {
    syncingAlipay.value = false
  }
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
        subtitle: '名额确认后才会创建付款订单。你可以离开，稍后在购买记录中查看结果。',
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
        subtitle: '购买请求已受理，系统正在生成付款订单，建单完成后即可发起付款。',
        tone: 'info' as const
      }
    case 'PENDING_PAYMENT':
      return {
        title: '等待付款',
        subtitle: '请核对套餐与金额并在倒计时结束前付款。刷新页面不会重置 15 分钟付款窗口。',
        tone: 'warning' as const
      }
    case 'PAYMENT_IN_FLIGHT':
      return {
        title: '正在提交模拟支付',
        subtitle: '支付请求已发出，请等待回执。付款入口已暂停以防重复扣款。',
        tone: 'info' as const
      }
    case 'PAYMENT_UNCERTAIN':
      return {
        title: '正在核对支付结果',
        subtitle: '暂时未收到明确回执，已暂停付款入口。请勿重复付款，可点击刷新进度确认状态。',
        tone: 'warning' as const
      }
    case 'CLOSING':
      return {
        title: '正在确认订单状态',
        subtitle: '付款入口已收起，系统正在核对最终状态；若支付先一步成功，仍会自动进入算力到账流程。',
        tone: 'warning' as const
      }
    case 'PAID_PENDING':
      return {
        title: '支付成功，算力到账中',
        subtitle: '已确认付款，算力仍在发放中，请勿重复付款。你可以先离开，稍后在算力流水确认入账。',
        tone: 'info' as const
      }
    case 'PAID_GRANTED':
      return {
        title: `${statusData.value?.credits ?? 0} 点已到账`,
        subtitle: '算力已加入你的可用余额并记入流水。回到创作工作台后仍需你手动点击生成，不会自动扣点。',
        tone: 'success' as const
      }
    case 'CLOSED':
      return {
        title: '订单已关闭',
        subtitle: '原订单已关闭且无法继续付款。如仍需购买，请返回算力中心重新选择套餐。',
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

    <!-- V2 Split Progress Shell: Left Dark Timeline + Right White Action Panel -->
    <section class="paths-shell">
      <aside class="timeline-aside" aria-label="交易进度时间线">
        <div class="aside-head">
          <small>{{ isSeckillFlow ? '限时抢购' : '常规购买' }}</small>
          <h2>
            {{ localRecord?.packageTitle || '算力套餐' }}
            <span v-if="statusData" class="tabular-nums">· {{ statusData.credits }} 点</span>
          </h2>
        </div>

        <ol class="order-stepper" aria-label="交易步骤">
          <li
            v-for="(step, idx) in timelineSteps"
            :key="step.key"
            :class="step.state"
            :aria-current="step.state === 'current' ? 'step' : undefined"
          >
            <span class="step-dot">
              <PhCheck v-if="step.state === 'done'" :size="15" weight="bold" />
              <template v-else>{{ idx + 1 }}</template>
            </span>
            <b>{{ step.label }}</b>
          </li>
        </ol>

        <div class="aside-foot tabular-nums">
          <small>{{ effectivePhase === 'QUEUED' || effectivePhase === 'REJECTED' ? '活动报价' : '套餐金额' }}</small>
          <strong>{{ statusData ? formatFenToYuan(statusData.amountFen) : localRecord ? formatFenToYuan(localRecord.amountFen) : '待确认' }}</strong>
        </div>
      </aside>

      <div class="progress-body" aria-live="polite">
        <div class="status-header">
          <span class="status-symbol" :class="statusView.tone">
            <PhCheckCircle v-if="effectivePhase === 'PAID_GRANTED'" :size="30" weight="fill" />
            <PhShieldCheck v-else-if="effectivePhase === 'UNAUTH'" :size="30" weight="duotone" />
            <PhXCircle v-else-if="effectivePhase === 'CLOSED' || effectivePhase === 'REJECTED'" :size="30" weight="duotone" />
            <PhWarningCircle
              v-else-if="
                effectivePhase === 'PAYMENT_UNCERTAIN' ||
                effectivePhase === 'NOT_FOUND' ||
                effectivePhase === 'LOAD_ERROR' ||
                effectivePhase === 'CLOSING'
              "
              :size="30"
              weight="duotone"
            />
            <PhClockCountdown v-else-if="effectivePhase === 'PENDING_PAYMENT'" :size="30" weight="duotone" />
            <PhSpinnerGap v-else :size="30" class="icon-spin" />
          </span>

          <span v-if="effectivePhase === 'PENDING_PAYMENT' && statusData?.expireAt" class="countdown-chip tabular-nums">
            剩余 {{ formatCountdown(remainingMs) }}
          </span>
        </div>

        <div class="status-copy">
          <h1 class="status-title">{{ statusView.title }}</h1>
          <p class="status-sub">{{ statusView.subtitle }}</p>
        </div>

        <div v-if="pollingElapsed && authStore.isLoggedIn && !notFound" class="notice-banner info" role="status">
          <span>可稍后回来核对结果。</span>
          <RouterLink :to="{ name: 'purchase-history', query: { templateId: returnTemplate } }" class="inline-link">
            查看购买记录
          </RouterLink>
        </div>

        <!-- UNAUTH / NOT_FOUND / LOAD_ERROR -->
        <div v-if="effectivePhase === 'UNAUTH'" class="action-bar">
          <button
            type="button"
            class="btn btn-primary btn-lg"
            @click="uiStore.openLoginModal('登录后查看本次购买进度并继续支付。')"
          >
            立即登录
          </button>
        </div>

        <div v-else-if="effectivePhase === 'NOT_FOUND'" class="action-bar">
          <RouterLink to="/credits" class="btn btn-primary btn-lg">返回算力中心</RouterLink>
        </div>

        <template v-else-if="effectivePhase === 'LOAD_ERROR'">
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
            <RouterLink to="/credits" class="btn btn-secondary btn-lg">返回算力中心</RouterLink>
          </div>
        </template>

        <!-- Active / Terminal Purchase Details -->
        <template v-else-if="statusData">
          <dl class="detail-list">
            <div class="detail-row">
              <dt>订单号</dt>
              <dd class="mono">{{ statusData.orderNo || '尚未生成' }}</dd>
            </div>
            <div class="detail-row">
              <dt>付款状态</dt>
              <dd>{{ paymentSummaryLabel }}</dd>
            </div>
            <div class="detail-row">
              <dt>算力发放</dt>
              <dd>{{ grantSummaryLabel }}</dd>
            </div>
            <div v-if="effectivePhase === 'PAID_GRANTED' && creditsStore.balance" class="detail-row">
              <dt>当前可用余额</dt>
              <dd class="tabular-nums highlight-balance">{{ creditsStore.balance.available }} 点</dd>
            </div>
            <div class="detail-row muted-row">
              <dt>请求号 / 购买号</dt>
              <dd class="mono">{{ statusData.requestId }} · {{ statusData.purchaseNo }}</dd>
            </div>
          </dl>

          <!-- Payment Channel Picker only while PENDING_PAYMENT -->
          <div v-if="effectivePhase === 'PENDING_PAYMENT'" class="channel-picker" role="radiogroup" aria-label="选择支付方式">
            <button
              type="button"
              class="channel-option"
              :class="{ selected: selectedChannel === 'ALIPAY_SANDBOX', disabled: !paymentChannels.alipaySandboxEnabled }"
              :aria-checked="selectedChannel === 'ALIPAY_SANDBOX'"
              role="radio"
              @click="selectedChannel = 'ALIPAY_SANDBOX'"
            >
              <strong>支付宝沙箱支付</strong>
              <span>{{ paymentChannels.alipaySandboxEnabled ? '支持沙箱账号在线真实流程付款' : '待配置 AI_ALIPAY_* 密钥启用' }}</span>
            </button>
            <button
              v-if="paymentChannels.mockEnabled"
              type="button"
              class="channel-option"
              :class="{ selected: selectedChannel === 'MOCK' }"
              :aria-checked="selectedChannel === 'MOCK'"
              role="radio"
              @click="selectedChannel = 'MOCK'"
            >
              <strong>本地快速模拟支付</strong>
              <span>开发测试一键秒付，不产生真实扣款</span>
            </button>
          </div>

          <div v-if="inlineError" class="notice-banner danger" role="alert">
            <span>{{ inlineError }}</span>
          </div>

          <div class="action-bar">
            <RouterLink
              v-if="effectivePhase === 'REJECTED'"
              class="btn btn-primary btn-lg"
              :to="{ name: 'credits', query: { tab: 'campaigns', templateId: returnTemplate } }"
            >
              查看活动与最新报价
            </RouterLink>

            <template v-else-if="effectivePhase === 'PENDING_PAYMENT'">
              <button
                type="button"
                class="btn btn-primary btn-lg"
                :disabled="!statusData.orderNo || (selectedChannel === 'ALIPAY_SANDBOX' && !paymentChannels.alipaySandboxEnabled)"
                @click="handlePay"
              >
                {{ selectedChannel === 'ALIPAY_SANDBOX' ? '前往支付宝沙箱支付' : '模拟支付' }} {{ formatFenToYuan(statusData.amountFen) }}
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
                effectivePhase === 'ACCEPTED' ||
                effectivePhase === 'QUEUED' ||
                effectivePhase === 'PAYMENT_IN_FLIGHT' ||
                effectivePhase === 'CLOSING' ||
                effectivePhase === 'PAYMENT_UNCERTAIN' ||
                effectivePhase === 'PAID_PENDING'
              "
            >
              <button
                v-if="
                  effectivePhase === 'PAYMENT_UNCERTAIN' &&
                  statusData.orderNo &&
                  (alipayLaunched || paymentChannels.alipaySandboxEnabled)
                "
                type="button"
                class="btn btn-primary btn-lg"
                :disabled="syncingAlipay"
                @click="handleSyncAlipay"
              >
                <PhArrowsClockwise :size="16" :class="{ 'icon-spin': syncingAlipay }" />
                <span>{{ syncingAlipay ? '向支付宝查单中…' : '我已完成付款 · 立即核对' }}</span>
              </button>
              <button
                v-if="effectivePhase === 'PAYMENT_UNCERTAIN' && alipayFormHtml"
                type="button"
                class="btn btn-secondary btn-lg"
                @click="openAlipayFormInNewTab(alipayFormHtml)"
              >
                重新打开沙箱收银台
              </button>
              <button
                type="button"
                class="btn btn-secondary btn-lg"
                :disabled="refreshing || nowMs < retryAt"
                @click="handleManualRefresh"
              >
                <PhArrowsClockwise :size="16" :class="{ 'icon-spin': refreshing }" />
                <span>{{ refreshing ? '刷新中…' : '刷新进度' }}</span>
              </button>
              <RouterLink v-if="effectivePhase === 'PAID_PENDING'" :to="returnToCreation" class="btn btn-ghost btn-lg">
                先回工作台等待
              </RouterLink>
            </template>

            <template v-else-if="effectivePhase === 'PAID_GRANTED'">
              <RouterLink :to="returnToCreation" class="btn btn-primary btn-lg">
                {{ returnTemplate ? '返回模板继续创作' : '返回创作' }}
              </RouterLink>
              <RouterLink
                v-if="statusData?.orderNo"
                class="btn btn-secondary btn-lg"
                :to="{ path: '/credits', query: { tab: 'ledger', order: statusData.orderNo, templateId: returnTemplate } }"
              >
                查看到账流水
              </RouterLink>
              <RouterLink v-else to="/credits?tab=ledger" class="btn btn-secondary btn-lg">
                查看算力流水
              </RouterLink>
            </template>

            <template v-else-if="effectivePhase === 'CLOSED'">
              <RouterLink to="/credits" class="btn btn-primary btn-lg">返回算力套餐</RouterLink>
              <RouterLink to="/create" class="btn btn-secondary btn-lg">返回工作台</RouterLink>
            </template>
          </div>
        </template>

        <div v-else class="loading-row">
          <PhSpinnerGap :size="18" class="icon-spin" />
          <span>正在查询购买进度…</span>
        </div>
      </div>
    </section>

    <ConfirmModal
      :open="cancelModalOpen"
      title="确认取消这笔订单？"
      message="取消后原订单将关闭且不可继续支付；若是限时活动订单，名额资格以重新抢购结果为准。"
      confirm-label="确认取消订单"
      danger
      :loading="cancelling"
      @confirm="handleConfirmCancel"
      @cancel="cancelModalOpen = false"
    />
  </main>
</template>

<style scoped>
.purchase-page {
  max-width: 1060px;
}

.back-row {
  margin-bottom: 18px;
}

.back-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.back-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
}

/* Proposal 1 Screen 10: Light Neutral Split Card */
.paths-shell {
  display: grid;
  grid-template-columns: 296px minmax(0, 1fr);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: 22px;
  box-shadow: 0 12px 36px rgba(24, 24, 27, 0.06);
  overflow: hidden;
}

/* Left Soft Neutral Timeline Pane (replaces dark purple gradient) */
.timeline-aside {
  background: var(--bg-sidebar);
  box-shadow: inset -1px 0 0 var(--border-subtle);
  color: var(--text-primary);
  padding: 28px 26px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 24px;
}

.aside-head small {
  font-size: 12px;
  font-weight: 550;
  color: var(--text-muted);
}

.aside-head h2 {
  margin: 6px 0 0;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.35;
  color: var(--text-primary);
}

.order-stepper {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
}

.order-stepper li {
  position: relative;
  display: flex;
  align-items: center;
  gap: 13px;
  min-height: 56px;
  color: var(--text-muted);
  font-size: 13.5px;
  font-weight: 500;
}

.order-stepper li:not(:last-child)::before {
  content: '';
  position: absolute;
  top: 50%;
  bottom: -50%;
  left: 14px;
  width: 1px;
  background: var(--border-default);
}

.step-dot {
  position: relative;
  z-index: 1;
  width: 29px;
  height: 29px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  color: var(--text-muted);
  font-size: 12px;
  font-weight: 700;
  flex-shrink: 0;
}

.order-stepper li.done {
  color: var(--text-secondary);
}

.order-stepper li.done .step-dot {
  background: var(--tone-success-bg);
  border-color: var(--tone-success-border);
  color: var(--tone-success-text);
}

.order-stepper li.current {
  color: var(--text-primary);
  font-weight: 650;
}

.order-stepper li.current .step-dot {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: var(--brand-on-primary);
  box-shadow: 0 0 0 4px rgba(24, 24, 27, 0.1);
}

.aside-foot {
  border-top: 1px solid var(--border-subtle);
  padding-top: 16px;
  display: flex;
  align-items: baseline;
  justify-content: space-between;
}

.aside-foot small {
  font-size: 12.5px;
  color: var(--text-muted);
}

.aside-foot strong {
  font-size: 26px;
  font-weight: 800;
  letter-spacing: -0.025em;
  color: var(--text-primary);
}

/* Right Action Body */
.progress-body {
  padding: clamp(22px, 3.2vw, 42px);
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 18px;
  min-height: 490px;
  background: var(--bg-surface);
}

.status-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.status-symbol {
  width: 50px;
  height: 50px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: var(--bg-subtle);
  color: var(--text-primary);
}

.status-symbol.success {
  background: var(--tone-success-bg);
  color: var(--tone-success-text);
}

.status-symbol.warning {
  background: var(--tone-warning-bg);
  color: var(--tone-warning-text);
}

.status-symbol.danger {
  background: var(--tone-danger-bg);
  color: var(--tone-danger-text);
}

.countdown-chip {
  padding: 5px 12px;
  border-radius: var(--radius-pill);
  background: var(--tone-warning-bg);
  border: 1px solid var(--tone-warning-border);
  color: var(--tone-warning-text);
  font-size: 12.5px;
  font-weight: 700;
}

.status-title {
  margin: 0;
  font-size: clamp(22px, 2vw, 27px);
  font-weight: 750;
  line-height: 1.3;
  letter-spacing: -0.025em;
  color: var(--text-primary);
}

.status-sub {
  margin: 7px 0 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.7;
  max-width: 54ch;
}

.inline-link {
  color: var(--text-primary);
  font-weight: 600;
  text-decoration: underline;
}

.detail-list {
  margin: 0;
  padding: 16px 18px;
  border-radius: 12px;
  background: var(--bg-canvas);
  border: 1px solid var(--border-subtle);
  display: grid;
  gap: 10px;
}

.detail-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 14px;
  font-size: 13px;
}

.detail-row dt {
  color: var(--text-muted);
  flex-shrink: 0;
}

.detail-row dd {
  margin: 0;
  font-weight: 600;
  color: var(--text-primary);
  text-align: right;
  word-break: break-all;
}

.detail-row.muted-row {
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
  font-size: 12px;
  color: var(--text-muted);
}

.detail-row.muted-row dd {
  font-weight: 500;
  color: var(--text-secondary);
}

.highlight-balance {
  color: var(--tone-success-text);
  font-weight: 700;
}

.channel-picker {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 10px;
}

.channel-option {
  padding: 14px 16px;
  border-radius: 12px;
  border: 1.5px solid var(--border-default);
  background: var(--bg-surface);
  text-align: left;
  display: grid;
  gap: 4px;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.channel-option:hover:not(.disabled) {
  border-color: var(--border-strong);
}

.channel-option strong {
  font-size: 14px;
  color: var(--text-primary);
}

.channel-option span {
  font-size: 12px;
  color: var(--text-muted);
}

.channel-option.selected {
  border-color: var(--brand-primary);
  background: var(--bg-surface);
  box-shadow: inset 0 0 0 1px var(--brand-primary), 0 4px 12px rgba(24, 24, 27, 0.05);
}

.channel-option.disabled {
  opacity: 0.55;
}

.demo-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.action-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.loading-row {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--text-muted);
}

@media (max-width: 820px) {
  .paths-shell {
    grid-template-columns: 1fr;
  }

  .timeline-aside {
    box-shadow: none;
    border-bottom: 1px solid var(--border-subtle);
    padding: 18px;
    gap: 16px;
  }

  .order-stepper {
    display: flex;
    justify-content: space-between;
    gap: 4px;
  }

  .order-stepper li {
    flex: 1;
    flex-direction: column;
    justify-content: center;
    text-align: center;
    gap: 6px;
    min-height: 0;
    font-size: 11.5px;
  }

  .order-stepper li:not(:last-child)::before {
    top: 14px;
    bottom: auto;
    left: 50%;
    width: 100%;
    height: 1px;
  }

  .progress-body {
    min-height: 0;
  }

  .action-bar .btn {
    flex: 1;
  }
}
</style>
