import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { configureHttpAuth } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import type { ApiPurchaseHistoryItem } from '@/types/api'
import PurchaseHistoryView from '@/views/PurchaseHistoryView.vue'

const json = (data: unknown) => new Response(JSON.stringify(data))
const row = (id: string, values: Partial<ApiPurchaseHistoryItem> = {}): ApiPurchaseHistoryItem => ({
  requestId: `buy-${id}`, purchaseNo: id, orderNo: null, orderType: 'NORMAL', packageId: '201',
  amountFen: 399, credits: 50, orderStatus: 'ACCEPTED', fulfillmentStatus: 'NONE',
  createdAt: '2026-12-17T00:00:00Z', expireAt: null, lookupStatus: 'AVAILABLE', ...values
})

async function fixture() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  const credits = useCreditsStore()
  const signIn = (userId: string) => {
    auth.session = { userId, token: userId, code: 'test', mobile: '19900000001', maskedLabel: userId }
    credits.bindUser(userId)
  }
  signIn('1')
  configureHttpAuth({
    getCredentials: () => auth.session && { code: auth.session.code, token: auth.session.token },
    onUnauthorized: vi.fn()
  })
  const empty = { template: '<div />' }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/credits', name: 'credits', component: empty },
    { path: '/credits/orders', name: 'purchase-history', component: PurchaseHistoryView },
    { path: '/purchases/:requestId', name: 'purchase-progress', component: empty }
  ] })
  await router.push('/credits/orders')
  return {
    credits,
    signIn,
    mountPage: () => mount(PurchaseHistoryView, { global: { plugins: [pinia, router], stubs: { Teleport: true } } })
  }
}

afterEach(() => {
  vi.restoreAllMocks()
  localStorage.clear()
})

it('reads server history in a fresh browser, distinguishes unavailable status and merges by request ID', async () => {
  const { credits, mountPage } = await fixture()
  const first = '9007199254741011'
  const second = '9007199254741013'
  credits.upsertPendingPurchase({
    idempotencyKey: `buy-${first}`, state: 'UNCERTAIN', orderType: 'NORMAL', packageId: '201',
    packageTitle: '算力套餐', packageVersion: 1, priceFen: 399, credits: 50, createdAt: '2026-12-17T00:00:00Z'
  })
  const fetch = vi.spyOn(globalThis, 'fetch')
    .mockResolvedValueOnce(json({ items: [row(first)], nextCursor: 'page-2' }))
    .mockResolvedValueOnce(json({ items: [row(second, {
      orderType: 'SECKILL', orderStatus: null, fulfillmentStatus: null, lookupStatus: 'UNAVAILABLE'
    })], nextCursor: null }))
  const wrapper = mountPage()
  await flushPromises()
  expect(localStorage.length).toBe(0)
  expect(credits.pendingPurchaseList).toEqual([])
  expect(wrapper.text()).toContain('创建订单中')
  expect(wrapper.get('.order-progress').attributes('href')).toBe(`/purchases/buy-${first}?from=orders`)
  await wrapper.get('.history-more button').trigger('click')
  await flushPromises()
  expect(fetch.mock.calls[1][0]).toBe('/api/purchases?cursor=page-2')
  expect(wrapper.text()).toContain('限时活动')
  expect(wrapper.text()).toContain('状态暂不可查')
  expect(wrapper.findAll('li')).toHaveLength(2)
  wrapper.unmount()
})

it('clears displayed rows and ignores an aborted previous-account request', async () => {
  const { signIn, mountPage } = await fixture()
  let resolveOld!: (value: Response) => void
  const old = new Promise<Response>((resolve) => { resolveOld = resolve })
  const fetch = vi.spyOn(globalThis, 'fetch').mockReturnValueOnce(old)
    .mockResolvedValueOnce(json({ items: [row('2')], nextCursor: null }))
  const wrapper = mountPage()
  signIn('2')
  expect(fetch.mock.calls[0][1]?.signal?.aborted).toBe(true)
  await flushPromises()
  resolveOld(json({ items: [row('999999999999999999')], nextCursor: 'old' }))
  await flushPromises()
  expect(wrapper.findAll('li')).toHaveLength(1)
  expect(wrapper.get('.order-progress').attributes('href')).toBe('/purchases/buy-2?from=orders')
  expect(wrapper.text()).not.toContain('999999999999999999')
  expect(wrapper.find('.history-more').exists()).toBe(false)
  wrapper.unmount()
})

it('keeps local queue and rejection results visible when an order lookup is unavailable', async () => {
  const { mountPage } = await fixture()
  vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ items: [
    row('1', { orderType: 'SECKILL', orderStatus: 'QUEUED' }),
    row('2', { orderType: 'SECKILL', orderStatus: 'REJECTED', rejectionCode: 'QUEUE_EXPIRED' }),
    row('3', { orderStatus: null, lookupStatus: 'UNAVAILABLE' })
  ], nextCursor: 'older' }))
  const wrapper = mountPage()
  await flushPromises()
  const items = wrapper.findAll('.order')
  expect(items.map(item => item.find('.status-badge').text())).toEqual(['排队中', '未取得名额', '状态暂不可查'])
  expect(items[1].text()).toContain('排队等待已超时')
  expect(wrapper.find('.history-more button').exists()).toBe(true)
  wrapper.unmount()
})

it('allows cancelling a pending-payment order directly from purchase history with confirmation', async () => {
  const { mountPage } = await fixture()
  const pendingItem = row('77', {
    orderNo: '6445703492770711998',
    orderType: 'SECKILL',
    orderStatus: 'PENDING_PAYMENT',
    amountFen: 590,
    credits: 100
  })
  const closedItem = { ...pendingItem, orderStatus: 'CLOSED' as const }
  const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    const url = String(input)
    if (url === '/api/orders/6445703492770711998/cancel' && init?.method === 'POST') {
      return new Response('', { status: 204 })
    }
    if (url.startsWith('/api/campaigns')) {
      return json([])
    }
    const cancelled = fetch.mock.calls.some(([u]) => String(u).includes('/cancel'))
    return json({ items: [cancelled ? closedItem : pendingItem], nextCursor: null })
  })

  const wrapper = mountPage()
  try {
    await flushPromises()
    expect(wrapper.get('.order-cancel-btn').text()).toBe('取消订单')
    expect(wrapper.get('.order-progress').text()).toContain('去付款')

    await wrapper.get('.order-cancel-btn').trigger('click')
    expect(wrapper.text()).toContain('确认取消这笔待付款订单')

    await wrapper.get('.confirm-foot .btn-danger').trigger('click')
    await flushPromises()

    expect(fetch.mock.calls.some(([u, init]) => String(u) === '/api/orders/6445703492770711998/cancel' && init?.method === 'POST')).toBe(true)
    expect(wrapper.get('.status-badge').text()).toBe('已关闭')
    expect(wrapper.find('.order-cancel-btn').exists()).toBe(false)
    expect(wrapper.get('.order-progress').text()).toContain('查看购买进度')
  } finally {
    wrapper.unmount()
  }
})
