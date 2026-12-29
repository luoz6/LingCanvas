import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createRouter, createMemoryHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import CreditsView from '@/views/CreditsView.vue'

const session = { userId: '1', code: 'test', token: 'test', mobile: '13800000001', maskedLabel: '138****0001' }
const pkg = { packageId: '201', version: 1, priceFen: 990, credits: 100 }
const start = Date.parse('2026-05-01T08:00:00Z')
const sale = {
  campaignId: '901',
  packageId: '201',
  packageVersion: 1,
  credits: 100,
  priceFen: 590,
  available: 3,
  startAt: new Date(start).toISOString(),
  endAt: new Date(start + 60000).toISOString()
}

const jsonReply = (value: unknown, status = 200) =>
  new Response(JSON.stringify(value), {
    status,
    headers: { 'Content-Type': 'application/json' }
  })

async function mountCreditsView() {
  const pinia = createPinia()
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/credits', name: 'credits', component: CreditsView },
      { path: '/credits/orders', name: 'purchase-history', component: CreditsView },
      { path: '/purchases/:id', name: 'purchase-detail', component: CreditsView }
    ]
  })
  await router.push('/credits')
  const auth = useAuthStore(pinia)
  auth.session = session
  auth.init()
  const wrapper = mount(CreditsView, {
    global: { plugins: [pinia, router], stubs: { Teleport: true } }
  })
  await flushPromises()
  return { wrapper, pinia, router, credits: useCreditsStore(pinia) }
}

afterEach(() => {
  vi.restoreAllMocks()
  sessionStorage.clear()
})

describe('V9.2 C03: CreditsView uncertain purchase retry & pending record preservation', () => {
  it('lost response -> pre-check 404 -> retry hits SOLD_OUT -> preserves pending record & lookup entry -> original purchase later queryable', async () => {
    let now = start + 1000
    vi.spyOn(Date, 'now').mockImplementation(() => now)

    let postCount = 0
    let getStatusCount = 0
    const seenKeys: string[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
      const target = String(url)
      if (target.startsWith('/api/campaigns')) return jsonReply([sale])
      if (target === '/api/packages') return jsonReply([pkg])
      if (target === '/api/tasks' || target.startsWith('/api/credits/ledger')) return jsonReply([])
      if (target === '/api/credits/balance') return jsonReply({ available: 20, frozen: 0, consumed: 0, granted: 20 })
      if (target === '/api/purchases' && init?.method === 'POST') {
        const headers = new Headers(init.headers)
        seenKeys.push(headers.get('Idempotency-Key') ?? '')
        postCount += 1
        if (postCount === 1) {
          throw new TypeError('Failed to fetch') // Lost response / network drop
        }
        return jsonReply({ code: 'CAMPAIGN_SOLD_OUT', message: '活动已售罄' }, 409)
      }
      if (target.startsWith('/api/purchases/')) {
        getStatusCount += 1
        if (getStatusCount === 1) {
          return jsonReply({ code: 'PURCHASE_NOT_FOUND', message: '未找到购买' }, 404)
        }
        const reqId = decodeURIComponent(target.slice('/api/purchases/'.length))
        return jsonReply({
          requestId: reqId,
          purchaseNo: '777001',
          orderNo: null,
          orderStatus: 'QUEUED',
          fulfillmentStatus: 'NONE',
          expireAt: null,
          amountFen: 590,
          credits: 100,
          rejectionCode: null
        })
      }
      return jsonReply({})
    })

    const { wrapper, credits, router } = await mountCreditsView()
    try {
      // Open seckill confirm modal & submit -> first POST loses response.
      await wrapper.get('.ticket button').trigger('click')
      await flushPromises()
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(postCount).toBe(1)
      const originalKey = seenKeys[0]
      expect(originalKey).toBeTruthy()
      expect(credits.pendingPurchases[originalKey]).toMatchObject({
        idempotencyKey: originalKey,
        state: 'UNCERTAIN',
        verifyBeforeRetry: true
      })

      // Retry with original key -> pre-check GET returns 404 -> POST hits 409 CAMPAIGN_SOLD_OUT.
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(getStatusCount).toBe(1)
      expect(postCount).toBe(2)
      expect(seenKeys[1]).toBe(originalKey)

      // C03 critical invariant: pending record is NOT removed, keeps verifyBeforeRetry=true + bounded backoff + lookup link!
      expect(credits.pendingPurchases[originalKey]).toBeDefined()
      expect(credits.pendingPurchases[originalKey]).toMatchObject({
        idempotencyKey: originalKey,
        state: 'UNCERTAIN',
        verifyBeforeRetry: true
      })
      expect((credits.pendingPurchases[originalKey].retryAt ?? 0) - now).toBeGreaterThanOrEqual(3000)
      expect(wrapper.find('.error-link').exists()).toBe(true)

      // Later the original purchase commits and becomes queryable -> clicking check recovers it cleanly!
      now += 4000
      const checkBtn = wrapper.findAll('#pending-purchases button').find((b) => b.text().includes('查询原请求进度'))
      expect(checkBtn).toBeDefined()
      await checkBtn!.trigger('click')
      await flushPromises()

      expect(getStatusCount).toBe(2)
      expect(credits.pendingPurchases[originalKey]).toBeUndefined()
      expect(credits.findLocalPurchaseByRequestId(originalKey)).toMatchObject({
        requestId: originalKey,
        purchaseNo: '777001',
        orderStatus: 'QUEUED'
      })
      expect(router.currentRoute.value.path).toBe(`/purchases/${originalKey}`)
    } finally {
      wrapper.unmount()
    }
  })

  it('lost response -> pre-check 404 -> retry hits PRICE_CHANGED -> retains original key without rotating and recovers original purchase later', async () => {
    let now = start + 1000
    vi.spyOn(Date, 'now').mockImplementation(() => now)

    let postCount = 0
    let getStatusCount = 0
    const seenKeys: string[] = []
    const repricedSale = { ...sale, priceFen: 650, packageVersion: 2 }

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
      const target = String(url)
      if (target.startsWith('/api/campaigns')) return jsonReply([postCount >= 2 ? repricedSale : sale])
      if (target === '/api/packages') return jsonReply([pkg])
      if (target === '/api/tasks' || target.startsWith('/api/credits/ledger')) return jsonReply([])
      if (target === '/api/credits/balance') return jsonReply({ available: 20, frozen: 0, consumed: 0, granted: 20 })
      if (target === '/api/purchases' && init?.method === 'POST') {
        const headers = new Headers(init.headers)
        seenKeys.push(headers.get('Idempotency-Key') ?? '')
        postCount += 1
        if (postCount === 1) {
          return jsonReply({ code: 'PURCHASE_RESULT_UNKNOWN', message: '结果未知' }, 503)
        }
        return jsonReply({ code: 'PRICE_CHANGED', message: '价格已变动' }, 409)
      }
      if (target.startsWith('/api/purchases/')) {
        getStatusCount += 1
        if (getStatusCount === 1) {
          return jsonReply({ code: 'PURCHASE_NOT_FOUND', message: '未找到购买' }, 404)
        }
        const reqId = decodeURIComponent(target.slice('/api/purchases/'.length))
        return jsonReply({
          requestId: reqId,
          purchaseNo: '888002',
          orderNo: '999002',
          orderStatus: 'PENDING_PAYMENT',
          fulfillmentStatus: 'NONE',
          expireAt: new Date(start + 900000).toISOString(),
          amountFen: 590,
          credits: 100,
          rejectionCode: null
        })
      }
      return jsonReply({})
    })

    const { wrapper, credits } = await mountCreditsView()
    try {
      await wrapper.get('.ticket button').trigger('click')
      await flushPromises()
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      const originalKey = seenKeys[0]
      expect(credits.pendingPurchases[originalKey]?.verifyBeforeRetry).toBe(true)

      // Retry -> pre-check 404 -> POST hits 409 PRICE_CHANGED.
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(postCount).toBe(2)
      expect(seenKeys[1]).toBe(originalKey)
      // Must NOT delete pending record and must NOT rotate key!
      expect(credits.pendingPurchases[originalKey]).toMatchObject({
        idempotencyKey: originalKey,
        state: 'UNCERTAIN',
        verifyBeforeRetry: true
      })
      expect(wrapper.find('.error-link').exists()).toBe(true)

      // Advance past backoff and click retry again -> pre-check GET now returns 200 and recovers original purchase WITHOUT a 3rd POST!
      now += 4000
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(postCount).toBe(2)
      expect(getStatusCount).toBe(2)
      expect(credits.pendingPurchases[originalKey]).toBeUndefined()
      expect(credits.findLocalPurchaseByRequestId(originalKey)).toMatchObject({
        purchaseNo: '888002',
        orderNo: '999002',
        orderStatus: 'PENDING_PAYMENT'
      })
    } finally {
      wrapper.unmount()
    }
  })

  it('first-time explicit PRICE_CHANGED still clears pending and rotates idempotency key as before', async () => {
    vi.spyOn(Date, 'now').mockReturnValue(start + 1000)

    let postCount = 0
    const seenKeys: string[] = []
    const repricedSale = { ...sale, priceFen: 650, packageVersion: 2 }
    const repricedPkg = { ...pkg, version: 2 }

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
      const target = String(url)
      if (target.startsWith('/api/campaigns')) return jsonReply([postCount >= 1 ? repricedSale : sale])
      if (target === '/api/packages') return jsonReply([postCount >= 1 ? repricedPkg : pkg])
      if (target === '/api/tasks' || target.startsWith('/api/credits/ledger')) return jsonReply([])
      if (target === '/api/credits/balance') return jsonReply({ available: 20, frozen: 0, consumed: 0, granted: 20 })
      if (target === '/api/purchases' && init?.method === 'POST') {
        const headers = new Headers(init.headers)
        seenKeys.push(headers.get('Idempotency-Key') ?? '')
        postCount += 1
        if (postCount === 1) {
          return jsonReply({ code: 'PRICE_CHANGED', message: '价格已变动' }, 409)
        }
        return jsonReply({ requestId: seenKeys[1], purchaseNo: '555001' }, 202)
      }
      return jsonReply({})
    })

    const { wrapper, credits } = await mountCreditsView()
    try {
      await wrapper.get('.ticket button').trigger('click')
      await flushPromises()
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(postCount).toBe(1)
      expect(credits.pendingPurchaseList).toHaveLength(0)

      // Confirm updated price -> must submit with a freshly rotated idempotencyKey!
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()

      expect(postCount).toBe(2)
      expect(seenKeys[1]).not.toBe(seenKeys[0])
      expect(credits.findLocalPurchaseByRequestId(seenKeys[1])?.purchaseNo).toBe('555001')
    } finally {
      wrapper.unmount()
    }
  })
})
