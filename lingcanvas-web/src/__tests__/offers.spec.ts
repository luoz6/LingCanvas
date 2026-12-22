import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { createRouter, createMemoryHistory } from 'vue-router'
import { router as appRouter } from '@/router'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { enrichCampaign, enrichPackage } from '@/utils/catalogMeta'
import CreditsView from '@/views/CreditsView.vue'

const session = { userId: '1', code:'test', token:'test', mobile:'13800000001', maskedLabel:'138****0001' }
const pkg = { packageId:'201', version:1, priceFen:990, credits:100 }
const start = Date.parse('2026-05-01T08:00:00Z')
const sale = { campaignId:'901', packageId:'201', packageVersion:1, credits:100, priceFen:590,
  available:3, startAt:new Date(start).toISOString(), endAt:new Date(start + 60000).toISOString() }
const reply = (value: unknown) => new Response(JSON.stringify(value))
function service() {
  return vi.spyOn(globalThis,'fetch').mockImplementation(async url => {
    if (String(url).startsWith('/api/campaigns')) return reply([sale])
    if (url === '/api/packages') return reply([pkg])
    if (url === '/api/tasks' || String(url).startsWith('/api/credits/ledger')) return reply([])
    if (url === '/api/purchases') return reply({ requestId:'test', purchaseNo:'45' })
    return reply({ available:20, frozen:0, consumed:0, granted:20 })
  })
}
afterEach(() => {
  vi.restoreAllMocks()
  sessionStorage.clear()
})

it('opens and ends offers at the indicated instants and only compares the same package version', () => {
  const products = { 201: enrichPackage(pkg,0) }
  expect(enrichCampaign(sale, products, start - 1)?.phase).toBe('UPCOMING')
  expect(enrichCampaign(sale, products, start)).toMatchObject({ phase:'ACTIVE', originalPriceFen:990 })
  expect(enrichCampaign({ ...sale, available:0 }, products, start)?.phase).toBe('SOLD_OUT')
  expect(enrichCampaign({ ...sale, packageVersion:2 }, products, start)?.originalPriceFen).toBeNull()
  expect(enrichCampaign({ ...sale, credits:90 }, products, start)?.originalPriceFen).toBeNull()
  expect(enrichCampaign(sale, products, start + 60000)).toBeNull()
  expect(enrichCampaign({ ...sale, endAt:'bad' }, products, start)).toBeNull()
})

it('coalesces duplicate startup requests across views and shell', async () => {
  const fetch = service()
  const catalog = useCatalogStore(createPinia())
  await Promise.all([catalog.loadAllPublicCatalog(),catalog.loadAllPublicCatalog()])
  expect(fetch).toHaveBeenCalledTimes(3)
})

async function open() {
  const pinia = createPinia()
  const router = createRouter({ history:createMemoryHistory(), routes:[
    {path:'/credits',name:'credits',component:CreditsView},
    {path:'/credits/orders',name:'purchase-history',component:CreditsView},
    {path:'/purchases/:id',component:CreditsView}
  ] })
  await router.push('/credits')
  useAuthStore(pinia).init()
  const wrapper = mount(CreditsView,{ global:{plugins:[pinia,router],stubs:{ Teleport:true }} })
  await flushPromises()
  return { wrapper,pinia,router }
}

it('keeps the offer, balance and tab bar mounted when switching credit panels', async () => {
  vi.spyOn(Date,'now').mockReturnValue(start + 1000)
  const fetch = service()
  const { wrapper,pinia,router } = await open()
  try {
    useAuthStore(pinia).session = session
    await flushPromises()
    const fixed = () => ['.ticket','.balance-panel','.tabs-bar'].map(selector => wrapper.get(selector).element)
    const original = fixed()
    const tabs = wrapper.findAll('[role="tab"]')
    for (const index of [1,2,0]) {
      await tabs[index].trigger('click')
      await flushPromises()
      expect(router.currentRoute.value.query.tab).toBe(['packages','campaigns','ledger'][index])
      expect(tabs[index].attributes('aria-selected')).toBe('true')
      expect(wrapper.find(['.packages-grid','.campaigns-grid','.ledger-panel'][index]).exists()).toBe(true)
      fixed().forEach((element,i) => expect(element).toBe(original[i]))
    }
    expect(fetch.mock.calls.filter(([url]) => String(url).startsWith('/api/campaigns'))).toHaveLength(1)
  } finally { wrapper.unmount() }
})

it('keeps one purchase action per live offer and refreshes stock from the toolbar', async () => {
  vi.spyOn(Date,'now').mockReturnValue(start + 1000)
  const fetch = service()
  const { wrapper,router } = await open()
  try {
    await router.replace('/credits?tab=campaigns')
    await flushPromises()
    expect(wrapper.find('.ticket button').exists()).toBe(false)
    expect(wrapper.get('.ticket').text()).not.toContain('¥5.90')
    expect(wrapper.findAll('button').filter(btn => btn.text().includes('立即抢购'))).toHaveLength(1)
    expect(wrapper.get('.camp-action button').text()).toContain('¥5.90')
    const refresh = wrapper.get('.credits-nav .refresh-campaigns')
    fetch.mockResolvedValueOnce(reply([{ ...sale, available:2 }]))
    await refresh.trigger('click')
    await flushPromises()
    expect(refresh.text()).toBe('已刷新')
    expect(wrapper.get('.camp-meta').text()).toContain('2 份')
    expect(fetch.mock.calls.some(([url]) => url === '/api/purchases')).toBe(false)
    await router.replace('/credits')
    await flushPromises()
    expect(wrapper.get('.ticket button').text()).toBe('立即抢购')
    expect(wrapper.find('.refresh-campaigns').exists()).toBe(false)
  } finally { wrapper.unmount() }
})

it('preserves scroll between credit tabs and still handles page entry and pending orders', () => {
  const scroll = appRouter.options.scrollBehavior!
  const route = (path: string) => {
    const resolved = appRouter.resolve(path)
    return { ...resolved, name: resolved.name ?? undefined }
  }
  const packages = route('/credits')
  const campaigns = route('/credits?tab=campaigns')
  expect(scroll(campaigns, packages, null)).toBe(false)
  expect(scroll(route('/credits?tab=packages'), campaigns, null)).toBe(false)
  expect(scroll(campaigns, route('/'), null)).toEqual({ top:0 })
  expect(scroll(route('/credits#pending-purchases'), campaigns, null)).toEqual({ el:'#pending-purchases' })
})

it.each([false,true])('continues after login with explicit confirmation, expired=%s', async expired => {
  const clock = vi.spyOn(Date,'now').mockReturnValue(start + 1000)
  const fetch = service()
  const { wrapper,pinia } = await open()
  try {
    expect(wrapper.get('.ticket').text()).toContain('立省 ¥4.00')
    await wrapper.get('.ticket button').trigger('click')
    const ui = useUiStore(pinia)
    expect(ui.loginModal.open).toBe(true)
    useAuthStore(pinia).session = session
    ui.completeLoginModal()
    await flushPromises()
    expect(wrapper.get('.confirm-summary').text()).toContain('¥5.90')
    const posted = () => fetch.mock.calls.filter(([url]) => url === '/api/purchases')
    expect(posted()).toHaveLength(0)
    if (expired) clock.mockReturnValue(start + 60000)
    await wrapper.get('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()
    expect(posted()).toHaveLength(expired ? 0 : 1)
    if (!expired) expect(JSON.parse(String(posted()[0][1]?.body))).toMatchObject({
      orderType:'SECKILL', campaignId:'901', campaignPriceFen:590, packageId:'201', packageVersion:1
    })
  } finally { wrapper.unmount() }
})

it('keeps offline example prices read-only and hides raw HTTP errors', async () => {
  vi.spyOn(globalThis,'fetch').mockImplementation(async () =>
    new Response('', { status:500, statusText:'Internal Server Error' }))
  const { wrapper } = await open()
  try {
    expect(wrapper.text()).toContain('离线预览')
    expect(wrapper.text()).not.toContain('Internal Server Error')
    expect(wrapper.get('.package-card button').attributes('disabled')).toBeDefined()
    expect(wrapper.find('.ticket').exists()).toBe(false)
  } finally { wrapper.unmount() }
})

it('restores independent drafts after reload and clears them on identity change', () => {
  const original = useCreationStore(createPinia())
  original.bindDraft('')
  original.promptDraft = '星空'
  original.referenceId = 'starlight'
  original.selectedAppId = '102'
  expect(original.promptDraft).toBe('')
  original.promptDraft = '白瓷杯'
  original.bindDraft('1')
  const fresh = useCreationStore(createPinia())
  fresh.bindDraft('1')
  expect(fresh.promptDraft).toBe('白瓷杯')
  fresh.selectedAppId = '101'
  expect(fresh.promptDraft).toBe('星空')
  expect(fresh.referenceId).toBe('starlight')
  fresh.bindDraft('2')
  expect(fresh.promptDraft).toBe('')
  expect(fresh.draftFor('102')).toBe('')
  expect(sessionStorage.getItem('lingcanvas.workbench.v1')).toBeNull()
})

it('restores interrupted submissions as uncertain for the same owner, without submitting again', async () => {
  const fetch = service()
  function boot() {
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.session = session
    auth.init()
    return auth
  }
  boot()
  const createdAt = new Date(start).toISOString()
  useCreditsStore().upsertPendingPurchase({ ...pkg, orderType:'NORMAL', idempotencyKey:'PUR-1',
    packageVersion:1, packageTitle:'示例', state:'IN_FLIGHT', createdAt })
  useCreationStore().pendingSubmission = { idempotencyKey:'TASK-1', modelId:'301', prompt:'日落',
    pricingVersion:1, costCredits:10, state:'IN_FLIGHT', createdAt }
  const auth = boot()
  await flushPromises()
  expect(useCreationStore().pendingSubmission).toMatchObject({ idempotencyKey:'TASK-1', state:'UNCERTAIN' })
  expect(useCreditsStore().pendingPurchaseList[0]).toMatchObject({ idempotencyKey:'PUR-1', state:'UNCERTAIN' })
  expect(fetch.mock.calls.some(([,init]) => init?.method === 'POST')).toBe(false)
  auth.logout()
  expect(sessionStorage.getItem('lingcanvas.pending.v1')).toBeNull()
})
