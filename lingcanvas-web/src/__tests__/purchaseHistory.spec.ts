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
  return { credits, signIn, mountPage: () => mount(PurchaseHistoryView, { global: { plugins: [pinia, router] } }) }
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
