<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { PhArrowLeft, PhArrowRight, PhArrowsClockwise } from '@phosphor-icons/vue'
import { cancelOrder, fetchPurchaseHistory } from '@/api/purchases'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCatalogStore } from '@/stores/catalog'
import { useCreditsStore } from '@/stores/credits'
import { useUiStore } from '@/stores/ui'
import type { ApiPurchaseHistoryItem } from '@/types/api'
import { formatApiErrorMessage, purchaseRejectionMessage } from '@/utils/errorMap'
import { formatFenToYuan, formatLocalDateTime } from '@/utils/format'

const auth = useAuthStore()
const catalog = useCatalogStore()
const credits = useCreditsStore()
const ui = useUiStore()
const draft = useBatchDraftStore()
const route = useRoute()
const templateId = computed(() => draft.ownedTemplateId(route.query.templateId, auth.session?.userId))
const items = ref<ApiPurchaseHistoryItem[]>([])
const order = computed(() => typeof route.query.order === 'string' && /^\d+$/.test(route.query.order) ? route.query.order : '')
const matching = computed(() => order.value ? items.value.filter(item => item.orderNo === order.value) : items.value)
const cursor = ref<string | null>(null)
const loading = ref(false)
const error = ref('')
const cancelTarget = ref<ApiPurchaseHistoryItem | null>(null)
const cancellingOrderNo = ref<string | null>(null)
let request: AbortController | undefined

const pending = computed(() => {
  const recorded = new Set(items.value.map((item) => item.requestId))
  return credits.pendingPurchaseList.filter((submission) => !recorded.has(submission.idempotencyKey))
})
const hasUnavailable = computed(() => items.value.some((item) => item.lookupStatus === 'UNAVAILABLE'))

async function load(append = false): Promise<void> {
  const session = auth.session
  if (!session || loading.value || (append && !cursor.value)) return
  const current = new AbortController()
  request = current
  loading.value = true
  error.value = ''
  try {
    const page = await fetchPurchaseHistory(append ? cursor.value : null, current.signal)
    if (request !== current || auth.session !== session) return
    if (append) {
      const seen = new Set(items.value.map((item) => item.requestId))
      items.value = [...items.value, ...page.items.filter((item) => !seen.has(item.requestId))]
    } else {
      items.value = page.items
    }
    cursor.value = page.nextCursor
    for (const item of page.items) {
      if (credits.pendingPurchases[item.requestId]?.state !== 'IN_FLIGHT') {
        credits.removePendingPurchase(item.requestId)
      }
    }
  } catch (err) {
    if (request === current && auth.session === session) {
      error.value = formatApiErrorMessage(err, '暂时无法读取购买记录，请重试。')
    }
  } finally {
    if (request === current) {
      request = undefined
      loading.value = false
    }
  }
}

watch(() => auth.session, (session) => {
  request?.abort()
  request = undefined
  items.value = []
  cursor.value = null
  loading.value = false
  error.value = ''
  cancelTarget.value = null
  cancellingOrderNo.value = null
  if (session) void load()
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => {
  request?.abort()
  request = undefined
})

function canCancelOrder(item: ApiPurchaseHistoryItem): boolean {
  return item.lookupStatus !== 'UNAVAILABLE' && item.orderStatus === 'PENDING_PAYMENT' && Boolean(item.orderNo)
}

async function confirmCancelOrder(): Promise<void> {
  const session = auth.session
  const target = cancelTarget.value
  const orderNo = target?.orderNo
  if (!session || !target || !orderNo || cancellingOrderNo.value) return
  cancellingOrderNo.value = orderNo
  try {
    await cancelOrder(orderNo)
    if (auth.session !== session) return
    credits.setOrderPaymentHint(orderNo, 'CANCEL_REQUESTED')
    cancelTarget.value = null
    ui.pushToast('已提交取消订单，正在刷新最新状态。', 'success')
    if (target.orderType === 'SECKILL') {
      void catalog.loadCampaigns()
    }
    await load()
  } catch (err) {
    if (auth.session !== session) return
    cancelTarget.value = null
    ui.pushToast(formatApiErrorMessage(err, '暂时无法取消该订单，请刷新查看最新状态。'), 'warning')
    await load()
  } finally {
    if (cancellingOrderNo.value === orderNo) {
      cancellingOrderNo.value = null
    }
  }
}

function status(item: ApiPurchaseHistoryItem): { label: string; tone: string } {
  if (item.lookupStatus === 'UNAVAILABLE') return { label: '状态暂不可查', tone: 'warning' }
  switch (item.orderStatus) {
    case 'QUEUED': return { label: '排队中', tone: 'neutral' }
    case 'REJECTED': return { label: '未取得名额', tone: 'danger' }
    case 'ACCEPTED': return { label: '创建订单中', tone: 'neutral' }
    case 'PENDING_PAYMENT': return { label: '待付款', tone: 'warning' }
    case 'CLOSING': return { label: '确认状态中', tone: 'neutral' }
    case 'CLOSED': return { label: '已关闭', tone: 'neutral' }
    case 'PAID': return item.fulfillmentStatus === 'GRANTED'
      ? { label: '已到账', tone: 'success' }
      : { label: '到账确认中', tone: 'neutral' }
    default: return { label: '状态暂不可查', tone: 'warning' }
  }
}
</script>

<template>
  <main class="page-container history-page">
    <RouterLink class="btn btn-ghost back" :to="{ name: 'credits', query: { templateId } }">
      <PhArrowLeft :size="16" aria-hidden="true" />
      返回算力中心
    </RouterLink>
    <header class="page-header history-header">
      <h1 class="page-title">购买记录</h1>
      <button v-if="auth.isLoggedIn" type="button" class="btn btn-secondary btn-sm" :disabled="loading" @click="load()">
        <PhArrowsClockwise :size="15" :class="{ 'icon-spin': loading }" aria-hidden="true" />
        刷新记录
      </button>
    </header>

    <section v-if="!auth.isLoggedIn" class="panel history-state">
      <h2>登录后查看购买记录</h2>
      <button type="button" class="btn btn-primary" @click="ui.openLoginModal('登录后查看你的购买记录。')">
        登录
      </button>
    </section>
    <template v-else>
      <div v-if="order" class="notice-banner info history-notice">
        <span>查找订单 {{ order }}{{ !loading && !matching.length ? (cursor ? '，请加载更早记录' : '，未找到匹配记录') : '' }}</span>
        <RouterLink :to="{ path:'/credits/orders', query:{ templateId } }">全部订单</RouterLink>
      </div>
      <div v-if="pending.length" class="notice-banner warning history-notice">
        <span>还有 {{ pending.length }} 笔本次会话的购买请求待核对。</span>
        <RouterLink :to="{ name: 'credits', query: { templateId }, hash: '#pending-purchases' }">
          查看未确认请求
        </RouterLink>
      </div>
      <p v-if="hasUnavailable" class="notice-banner warning history-notice" role="status">
        部分订单暂时无法核对。可刷新记录，或打开原购买进度重新查询。
      </p>
      <p v-if="error" class="notice-banner danger history-notice" role="alert">{{ error }}</p>
      <div v-if="loading && !items.length" class="panel history-state" role="status">正在读取购买记录…</div>
      <section v-else-if="!items.length && !error" class="panel history-state">
        <h2>还没有购买记录</h2>
        <RouterLink class="btn btn-secondary" :to="{ name: 'credits', query: { templateId } }">
          查看算力套餐
        </RouterLink>
      </section>
      <ul v-else-if="items.length" class="panel order-list" aria-label="购买记录" :aria-busy="loading">
        <li v-for="item in matching" :key="item.requestId" class="order">
          <div class="order-heading">
            <div class="order-title">
              <h2>{{ item.orderType === 'SECKILL' ? '限时活动' : '算力套餐' }}</h2>
              <time :datetime="item.createdAt">{{ formatLocalDateTime(item.createdAt) }}</time>
            </div>
            <span class="status-badge" :class="status(item).tone">{{ status(item).label }}</span>
          </div>
          <dl class="order-facts">
            <div><dt>购买单号</dt><dd class="mono">{{ item.purchaseNo }}</dd></div>
            <div v-if="item.orderNo"><dt>订单号</dt><dd class="mono">{{ item.orderNo }}</dd></div>
          </dl>
          <p v-if="item.orderStatus === 'REJECTED'" class="order-rejection">{{ purchaseRejectionMessage(item.rejectionCode) }}</p>
          <div class="order-footer">
            <span class="order-amount tabular-nums">{{ formatFenToYuan(item.amountFen) }} <span>{{ item.credits }} 点</span></span>
            <div class="order-actions">
              <button
                v-if="canCancelOrder(item)"
                type="button"
                class="btn btn-secondary btn-sm order-cancel-btn"
                :disabled="cancellingOrderNo === item.orderNo"
                @click="cancelTarget = item"
              >
                {{ cancellingOrderNo === item.orderNo ? '取消中…' : '取消订单' }}
              </button>
              <RouterLink
                class="order-progress"
                :class="{ 'btn btn-primary btn-sm order-pay-btn': canCancelOrder(item) }"
                :to="{ name: 'purchase-progress', params: { requestId: item.requestId }, query: { from: 'orders', templateId } }"
              >
                {{ canCancelOrder(item) ? '去付款' : '查看购买进度' }}
                <PhArrowRight :size="14" aria-hidden="true" />
              </RouterLink>
            </div>
          </div>
        </li>
      </ul>
      <div v-if="cursor && (!order || !matching.length)" class="history-more">
        <button type="button" class="btn btn-secondary" :disabled="loading" @click="load(true)">
          {{ loading ? '读取中…' : '加载更早记录' }}
        </button>
      </div>
    </template>

    <ConfirmModal
      :open="Boolean(cancelTarget)"
      title="确认取消这笔待付款订单？"
      :message="
        cancelTarget?.orderType === 'SECKILL'
          ? '取消后订单将关闭并释放本次限时活动占座名额。若你已在支付宝侧完成扣款，系统将自动核对不会重复扣费。'
          : '取消后订单将关闭，如需算力可重新在算力中心下单。'
      "
      confirm-label="确认取消订单"
      danger
      :loading="Boolean(cancellingOrderNo)"
      @confirm="confirmCancelOrder"
      @cancel="cancelTarget = null"
    />
  </main>
</template>

<style scoped>
.history-page { max-width: 960px; }
.back { margin-bottom: var(--space-3); padding-inline: 0.5rem; color: var(--text-secondary); }
.history-header { display: flex; align-items: center; justify-content: space-between; gap: 0.75rem; }
.history-header button { flex: none; }
.history-notice { margin-bottom: 1rem; flex-wrap: wrap; }
.history-notice a, .order-progress:not(.order-pay-btn) { color: var(--text-primary); font-weight: 600; }
.history-notice a:hover, .order-progress:not(.order-pay-btn):hover { text-decoration: underline; }
.history-state { display: grid; justify-items: center; gap: 1rem; padding: 3rem 1rem; text-align: center; }
.history-state h2 { font-size: 1.1rem; margin: 0; }
.order-list { list-style: none; margin: 0; padding: 0 1.5rem; }
.order { padding: 1.15rem 0; }
.order + .order { border-top: 1px solid var(--border-subtle); }
.order-heading, .order-footer { display: flex; align-items: center; justify-content: space-between; gap: 0.75rem; flex-wrap: wrap; }
.order-title { display: flex; align-items: baseline; flex-wrap: wrap; gap: 0.25rem 0.75rem; }
.order-title h2 { margin: 0; font-size: 1.05rem; }
.order-title time, .order-facts dt, .order-amount span { color: var(--text-secondary); font-size: 0.8rem; }
.order-heading .status-badge { flex: none; }
.order-facts { display: flex; flex-wrap: wrap; gap: 0.35rem 1.5rem; margin: 0.65rem 0; }
.order-facts div { display: flex; flex-wrap: wrap; align-items: baseline; gap: 0.2rem 0.45rem; }
.order-facts dd { margin: 0; font-size: 0.8rem; overflow-wrap: anywhere; }
.order-rejection { color: var(--text-secondary); font-size: 0.875rem; }
.order-amount { font-weight: 700; }
.order-amount span { margin-inline-start: 0.4rem; font-weight: 500; }
.order-actions { display: inline-flex; align-items: center; gap: 0.5rem; flex-wrap: wrap; }
.order-progress { display: inline-flex; align-items: center; gap: 0.3rem; min-height: 2rem; font-size: 0.85rem; }
.order-pay-btn { text-decoration: none; }
.history-more { display: flex; justify-content: center; margin-top: 1.25rem; }
@media (max-width: 560px) {
  .history-header { align-items: flex-start; flex-direction: column; }
  .order-list { padding: 0 1rem; }
  .order-facts { flex-direction: column; }
}
</style>
