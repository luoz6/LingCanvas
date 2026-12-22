import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import PrivateImage from '@/components/PrivateImage.vue'
import RecipeEditor from '@/components/RecipeEditor.vue'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useMediaStore } from '@/stores/media'
import CreateView from '@/views/CreateView.vue'
import CreditsView from '@/views/CreditsView.vue'
import PurchaseProgressView from '@/views/PurchaseProgressView.vue'
import TemplateWorkbench from '@/views/TemplateWorkbench.vue'
import { fallbackModelQuote } from '@/utils/catalogMeta'

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers }
  })
}

function createTestRouter(initialPath = '/') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'plaza', component: { template: '<div />' } },
      { path: '/create', name: 'create', component: CreateView },
      { path: '/credits', name: 'credits', component: CreditsView },
      { path: '/credits/orders', name: 'purchase-history', component: { template: '<div />' } },
      { path: '/purchases/:requestId', name: 'purchase-progress', component: PurchaseProgressView },
      { path: '/library', name: 'library', component: { template: '<div />' } },
      { path: '/works/:assetId', name: 'work-detail', component: { template: '<div />' } }
    ]
  })
  void router.push(initialPath)
  return router
}

function seedLoggedInSession(pinia: ReturnType<typeof createPinia>) {
  setActivePinia(pinia)
  const authStore = useAuthStore()
  authStore.session = {
    userId: '99001',
    code: 'TEST_CHANNEL',
    token: 'test-jwt-token',
    mobile: '13800138000',
    maskedLabel: '138****8000'
  }
  authStore.init()
  const catalogStore = useCatalogStore()
  catalogStore.applications = [
    {
      appId: '101',
      title: '灵感插画',
      description: '从一句描述开始创作插画',
      cover: null,
      modelIds: ['301'],
      coverUrl: '/samples/illustration-sample.jpg',
      examplePrompt: '山间的晨光穿过薄雾',
      placeholderPrompt: '描述画面',
      guidanceHint: '建议包含主体与画风'
    }
  ]
  catalogStore.packages = [
    {
      packageId: '201',
      version: 1,
      priceFen: 990,
      credits: 100,
      title: '轻享体验包',
      subtitle: '适合首次体验',
      recommended: true
    }
  ]
  return { authStore, catalogStore }
}

it('replays a lost remix submission with its original key and source after Retry-After', async () => {
  const sent: { key: string | null; body: string }[] = []
  const clock = vi.spyOn(Date,'now').mockReturnValue(10000)
  vi.spyOn(globalThis,'fetch').mockImplementation(async (input,init) => {
    const url = String(input)
    if (url === '/api/tasks' && init?.method === 'POST') {
      const key = new Headers(init.headers).get('Idempotency-Key')
      sent.push({ key, body: String(init.body) })
      if (sent.length === 1) throw new Error('response lost')
      if (sent.length === 2) return jsonResponse({code:'GATEWAY_BUSY'},429,{'Retry-After':'3'})
      return jsonResponse({requestId:key,taskId:'9003',status:'SUCCEEDED',costCredits:10},202)
    }
    if (url === '/api/tasks') return jsonResponse(sent.length < 3 ? [] : [
      {taskId:'9003',status:'SUCCEEDED',costCredits:10,createdAt:'2026-12-16T10:00:00Z',assets:[]}
    ])
    if (url === '/api/models/301/quote') return jsonResponse({modelId:'301',pricingVersion:1,costCredits:10})
    if (url === '/api/models/302/quote') return jsonResponse({code:'MODEL_UNAVAILABLE'},404)
    if (url === '/api/credits') return jsonResponse({available:100,frozen:0,granted:100,consumed:0})
    return jsonResponse([])
  })
  const pinia = createPinia()
  seedLoggedInSession(pinia)
  const router = createTestRouter('/create?remix=1')
  await router.isReady()
  const editor = mount(RecipeEditor,{props:{communityRecipe:{
    postId:'700',revision:4,prompt:'保留原图描述',modelId:'301',width:768,height:768
  }},global:{plugins:[pinia,router],stubs:{Teleport:true}}})
  await flushPromises()
  await editor.get('.recipe-panel .btn-primary').trigger('click')
  await editor.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(editor.text()).toContain('按原请求号重试')
  editor.unmount()
  await router.push('/create')
  const workbench = mount(CreateView,{global:{plugins:[pinia,router]}})
  try {
    await flushPromises()
    const retry = () => workbench.get('.pending-recovery-actions .btn-secondary').trigger('click')
    await retry()
    await flushPromises()
    expect(useCreationStore().pendingSubmission).toMatchObject({idempotencyKey:sent[0].key,sourcePostId:'700',sourceRevision:4,retryAt:13000})
    await retry()
    await flushPromises()
    expect(sent).toHaveLength(2)
    clock.mockReturnValue(13001)
    await retry()
    await flushPromises()
    expect(sent).toEqual([sent[0],sent[0],sent[0]])
    expect(useCreationStore().activeTaskId).toBe('9003')
    expect(useCreationStore().pendingSubmission).toBeNull()
  } finally {
    workbench.unmount()
    useCreationStore().resetUserData(true)
    vi.restoreAllMocks()
  }
})

it('keeps the task opened from an inbox link outside the recent 50 results', async () => {
  const historical = {taskId:'700',status:'SUCCEEDED',costCredits:10,createdAt:'2026-12-15T00:00:00Z',
    assets:[{assetId:'710',imageIndex:0,mediaType:'image/png'}]}
  const latest = Array.from({length:50},(_,index) => ({
    taskId:String(800+index),status:index === 0 ? 'RUNNING' : 'SUCCEEDED',costCredits:10,
    createdAt:'2026-12-16T11:00:00Z',assets:[]
  }))
  vi.spyOn(globalThis,'fetch').mockImplementation(async input => {
    const url = String(input)
    if (url === '/api/tasks') return jsonResponse(latest)
    if (url === '/api/tasks/700') return jsonResponse(historical)
    if (url === '/api/assets/710') return new Response(new Uint8Array([1,2,3]),{headers:{'Content-Type':'image/png'}})
    if (url === '/api/models/301/quote') return jsonResponse({modelId:'301',pricingVersion:1,costCredits:10})
    if (url === '/api/models/302/quote') return jsonResponse({code:'MODEL_UNAVAILABLE'},404)
    if (url === '/api/credits') return jsonResponse({available:100,frozen:0,granted:100,consumed:0})
    return jsonResponse([])
  })
  const pinia = createPinia()
  seedLoggedInSession(pinia)
  const router = createTestRouter('/create?task=700')
  await router.isReady()
  const wrapper = mount(CreateView,{global:{plugins:[pinia,router],stubs:{PrivateImage:true}}})
  const creation = useCreationStore()
  try {
    await flushPromises()
    await creation.refreshTasks()
    await flushPromises()
    expect(creation.tasks).toHaveLength(50)
    expect(creation.tasks.some(task => task.taskId === '700')).toBe(false)
    expect(creation.activeTaskDetail).toMatchObject({taskId:'700',status:'SUCCEEDED'})
    expect(wrapper.find('a[href^="/works/710"]').exists()).toBe(true)
    await router.push('/create?task=800')
    await flushPromises()
    expect(creation.activeTaskDetail?.taskId).toBe('800')
    expect(wrapper.find('a[href^="/works/710"]').exists()).toBe(false)
  } finally {
    wrapper.unmount()
    creation.resetUserData(true)
    vi.restoreAllMocks()
  }
})

it.each([['99001',true],['99002',false]])('binds an expired remix request to its original account when %s logs in',
  async (nextUser,restore) => {
    let attempts = 0
    vi.spyOn(globalThis,'fetch').mockImplementation(async (input,init) => {
      const url = String(input)
      if (url === '/api/tasks' && init?.method === 'POST') {
        if (++attempts === 1) throw new Error('response lost')
        return jsonResponse({code:'UNAUTHORIZED'},401)
      }
      if (url === '/bff/auth/login') return jsonResponse({userId:nextUser,code:'TEST_CHANNEL',token:'new-token'})
      if (url === '/api/credits') return jsonResponse({available:100,frozen:0,granted:100,consumed:0})
      if (url.includes('/quote')) return jsonResponse({code:'MODEL_UNAVAILABLE'},404)
      return jsonResponse([])
    })
    const { authStore } = seedLoggedInSession(createPinia())
    const creation = useCreationStore()
    const request = {idempotencyKey:'TASK-session-replay',sourcePostId:'700',sourceRevision:4,prompt:'原描述',
      quote:{...fallbackModelQuote('301'),pricingVersion:1}}
    try {
      await creation.submitTask(request)
      await creation.submitTask(request)
      expect(authStore.session).toBeNull()
      expect(creation.pendingSubmission).toBeNull()
      expect((await authStore.loginWithPassword({mobile:'13800138000',password:'fixture password'})).ok).toBe(true)
      if (restore) expect(creation.pendingSubmission).toMatchObject({
        idempotencyKey:'TASK-session-replay',sourcePostId:'700',sourceRevision:4,state:'UNCERTAIN'
      })
      else expect(creation.pendingSubmission).toBeNull()
    } finally {
      authStore.logout()
      vi.restoreAllMocks()
    }
  })

it('restores an owned template after granted purchase and waits for a fresh preview', async () => {
  const requests = vi.spyOn(globalThis, 'fetch').mockImplementation(async input => {
    const url = String(input)
    if (url === '/api/packages') return jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }])
    if (url === '/api/campaigns' || url === '/api/tasks' || url.startsWith('/api/credits/ledger')) return jsonResponse([])
    if (url === '/api/credits') return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
    if (url === '/api/purchases') return jsonResponse({ requestId: 'REQ-TEMPLATE', purchaseNo: 'PUR-1' }, 202)
    if (url.endsWith('/REQ-TEMPLATE')) return jsonResponse({
      requestId: 'REQ-TEMPLATE', purchaseNo: 'PUR-1', orderNo: 'ORD-1', orderStatus: 'PAID',
      fulfillmentStatus: 'GRANTED', amountFen: 990, credits: 100
    })
    if (url === '/api/templates') return jsonResponse({ items: [{
      templateId: '1001', version: 2, title: '商品场景',
      fields: [{ key: 'subject', label: '主体', required: true, maxLength: 80 }],
      styles: [{ key: 'warm', label: '暖色', description: '' }]
    }] })
    if (url.includes('/1001/models?')) return jsonResponse({ items: [{ modelId: '301', mode: 'DEMO', maxBatchSize: 6 }] })
    return jsonResponse({})
  })
  const pinia = createPinia()
  seedLoggedInSession(pinia)
  const draft = useBatchDraftStore()
  draft.saveDraft('99001', { templateId: '1001', templateVersion: 1, modelId: '301', fields: { subject: '白瓷杯' }, styles: ['warm'] })
  const router = createTestRouter('/credits?templateId=1001')
  await router.isReady()
  const global = { plugins: [pinia, router], stubs: { Teleport: true } }
  const purchase = mount(CreditsView, { global })
  await flushPromises()
  await purchase.get('.package-card button').trigger('click')
  await purchase.get('.confirm-foot .btn-primary').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.fullPath).toBe('/purchases/REQ-TEMPLATE?templateId=1001')
  purchase.unmount()

  const progress = mount(PurchaseProgressView, { global })
  await waitForPurchaseDetails(progress)
  const destination = progress.findAll('a').find(link => link.text() === '返回模板继续创作')
  expect(destination?.attributes('href')).toBe('/create?templateId=1001')
  await router.push('/purchases/REQ-TEMPLATE?templateId=https://example.com')
  expect(progress.findAll('a').find(link => link.text() === '返回创作')?.attributes('href')).toBe('/create')
  await router.push('/create?templateId=1001')
  progress.unmount()

  const workbench = mount(TemplateWorkbench, { props: { templateId: '1001' }, global })
  await flushPromises()
  expect((workbench.get('textarea').element as HTMLTextAreaElement).value).toBe('白瓷杯')
  expect(workbench.text()).toContain('预览报价')
  expect(workbench.find('.batch-confirm').exists()).toBe(false)
  expect(requests.mock.calls.some(([url]) => String(url).startsWith('/api/batches'))).toBe(false)
  workbench.unmount()
})

function deferredResponse() {
  let resolve!: (response: Response) => void
  const promise = new Promise<Response>((done) => { resolve = done })
  return { promise, resolve }
}

async function waitForPurchaseDetails(wrapper: ReturnType<typeof mount>) {
  await vi.waitFor(() => expect(wrapper.find('.detail-list').exists()).toBe(true), { timeout: 1600 })
}

describe('LingCanvas frontend regressions', () => {
  beforeEach(() => {
    vi.restoreAllMocks()
    sessionStorage.clear()
    localStorage.clear()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  // -------------------------------------------------------------------------
  // P1-1: Quote fetch failure must disable generate and never silently submit
  // -------------------------------------------------------------------------
  it('P1-1: disables submit on quote 503 and requires explicit review when quote recovers at higher price', async () => {
    let quoteAttempts = 0
    let submitCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.endsWith('/capabilities')) return jsonResponse({ code: 'NOT_FOUND' }, 404)
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      }
      if (url.includes('/api/models/301/quote')) {
        quoteAttempts += 1
        if (quoteAttempts <= 2) {
          return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
        }
        return jsonResponse({ modelId: '301', pricingVersion: 2, costCredits: 30 })
      }
      if (url.includes('/api/models/302/quote')) {
        return jsonResponse({ code: 'MODEL_UNAVAILABLE' }, 404)
      }
      if (url.includes('/api/tasks')) {
        if (url.endsWith('/api/tasks')) {
          return jsonResponse([])
        }
      }
      submitCalls += 1
      return jsonResponse({ requestId: 'x', taskId: 't1', status: 'QUEUED', costCredits: 30 }, 202)
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    const wrapper = mount(CreateView, {
      global: { plugins: [pinia, router] }
    })
    await flushPromises()

    const creationStore = useCreationStore()
    creationStore.promptDraft = '清晨的山谷小屋'
    await flushPromises()

    // Primary button must be disabled and NOT display fake "10 点"
    const submitBtn = wrapper.find('.submit-section .btn-primary')
    expect((submitBtn.element as HTMLButtonElement).disabled).toBe(true)
    expect(submitBtn.text()).toContain('请先获取有效报价')
    expect(submitBtn.text()).not.toContain('10 点')

    // Click "重查报价" -> recovers at 30 点, must display 30 点 and NOT auto-submit
    const retryBtn = wrapper.find('.quote-error-banner button')
    expect(retryBtn.exists()).toBe(true)
    await retryBtn.trigger('click')
    await flushPromises()

    expect(submitCalls).toBe(0)
    const updatedBtn = wrapper.find('.submit-section .btn-primary')
    expect((updatedBtn.element as HTMLButtonElement).disabled).toBe(false)
    expect(updatedBtn.text()).toContain('生成图片 · 30 点')
    wrapper.unmount()
  })

  it.each(['legacy', 'structured'])('P1-1b: requires confirmation for a %s price change', async (format) => {
    let quoteVersion = 1
    let submitCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      }
      if (url.includes('/api/models/301/quote')) {
        return jsonResponse({
          modelId: '301',
          pricingVersion: quoteVersion,
          costCredits: quoteVersion === 1 ? 10 : 30
        })
      }
      if (url.includes('/api/models/302/quote')) {
        return jsonResponse({ code: 'MODEL_UNAVAILABLE' }, 404)
      }
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        submitCalls += 1
        const quote = { modelId: '301', pricingVersion: 2, costCredits: 30 }
        return jsonResponse(
          {
            code: 'PRICE_CHANGED',
            ...(format === 'legacy' ? { quote } : { details: { quote }, traceId: 'trace-id' })
          },
          409
        )
      }
      return jsonResponse([])
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    const wrapper = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()

    const creationStore = useCreationStore()
    creationStore.promptDraft = '水彩小屋'
    await flushPromises()

    // Submit at 10 -> backend returns 409 PRICE_CHANGED (30)
    quoteVersion = 2
    await wrapper.find('.submit-section .btn-primary').trigger('click')
    await flushPromises()
    expect(submitCalls).toBe(1)

    // Submit button must now be disabled until user clicks "确认新报价"
    const disabledBtn = wrapper.find('.submit-section .btn-primary')
    expect((disabledBtn.element as HTMLButtonElement).disabled).toBe(true)
    expect(wrapper.text()).toContain('原报价 10 点 → 最新报价 30 点')

    // Click "确认新报价" -> unlocks button with 30 点, does NOT auto-submit
    await wrapper.find('.notice-banner.warning button').trigger('click')
    await flushPromises()
    expect(submitCalls).toBe(1)
    const readyBtn = wrapper.find('.submit-section .btn-primary')
    expect((readyBtn.element as HTMLButtonElement).disabled).toBe(false)
    expect(readyBtn.text()).toContain('生成图片 · 30 点')
    wrapper.unmount()
  })

  it.each(['FIXED', 'AUTO'])('refreshes to sole %s after a stale capability response and waits for a new click', async (strategy) => {
    const submitted: { key: string | null; body: Record<string, unknown> }[] = []
    const firstVersion = 'a'.repeat(64)
    const latestVersion = 'b'.repeat(64)
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.endsWith('/api/models/301/capabilities')) {
        return jsonResponse({
          modelId: '301', mode: 'DEMO', sizes: [{ width: 768, height: 768 }],
          maxPromptLength: 2000, maxBatchSize: 6,
          strategies: submitted.length ? [strategy] : ['FIXED', 'AUTO', 'FAST', 'ECONOMY'],
          capabilityVersion: submitted.length ? latestVersion : firstVersion
        })
      }
      if (url.endsWith('/quote')) return jsonResponse({ modelId: '301', pricingVersion: 1, costCredits: 10 })
      if (url.includes('/api/credits')) return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        submitted.push({ key: new Headers(init.headers).get('Idempotency-Key'), body: JSON.parse(String(init.body)) })
        if (submitted.length === 1) return jsonResponse({ code: 'CAPABILITY_CHANGED' }, 409)
        return jsonResponse({ taskId: '999', status: 'SUCCEEDED', costCredits: 10 }, 202)
      }
      return jsonResponse([])
    })
    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()
    const wrapper = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()
    useCreationStore().promptDraft = '窗边水彩插画'
    await wrapper.get('#creation-routing-policy').setValue('ECONOMY')
    await wrapper.get('.submit-section .btn-primary').trigger('click')
    await flushPromises()
    expect(submitted).toHaveLength(1)
    expect(submitted[0].body).toMatchObject({ routingPolicy: 'ECONOMY', capabilityVersion: firstVersion, pricingVersion: 1 })
    expect(wrapper.find('#creation-routing-policy').exists()).toBe(false)
    expect(wrapper.text()).toContain('模型能力已更新')
    await wrapper.get('.submit-section .btn-primary').trigger('click')
    await flushPromises()
    expect(submitted).toHaveLength(2)
    expect(submitted[1].key).not.toBe(submitted[0].key)
    if (strategy === 'AUTO') {
      expect(submitted[1].body).toMatchObject({ routingPolicy: 'AUTO', capabilityVersion: latestVersion })
    } else {
      expect(submitted[1].body).not.toHaveProperty('routingPolicy')
      expect(submitted[1].body).not.toHaveProperty('capabilityVersion')
    }
    wrapper.unmount()
  })

  // -------------------------------------------------------------------------
  // P1-2: Rapid model switch 301 -> 302 (slow) -> 301 must not submit 302
  // -------------------------------------------------------------------------
  it('P1-2: ignores stale slow quote when rapidly switching models 301 -> 302 -> 301', async () => {
    const slow302Holder: { resolve: ((res: Response) => void) | null } = { resolve: null }
    let submittedBody: Record<string, unknown> | null = null
    let initial302Probed = false

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = String(input)
      if (url.includes('/api/credits')) {
        return Promise.resolve(jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 }))
      }
      if (url.includes('/api/models/301/quote')) {
        return Promise.resolve(jsonResponse({ modelId: '301', pricingVersion: 1, costCredits: 10 }))
      }
      if (url.includes('/api/models/302/quote')) {
        if (!initial302Probed) {
          initial302Probed = true
          return Promise.resolve(jsonResponse({ modelId: '302', pricingVersion: 1, costCredits: 20 }))
        }
        return new Promise<Response>((resolve, reject) => {
          slow302Holder.resolve = resolve
          init?.signal?.addEventListener('abort', () => {
            reject(new DOMException('Aborted', 'AbortError'))
          })
        })
      }
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        submittedBody = JSON.parse(String(init.body)) as Record<string, unknown>
        return Promise.resolve(
          jsonResponse({ requestId: 'r1', taskId: '8001', status: 'QUEUED', costCredits: 10 }, 202)
        )
      }
      if (url.endsWith('/api/tasks')) {
        return Promise.resolve(jsonResponse([]))
      }
      return Promise.resolve(jsonResponse({}))
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    const wrapper = mount(CreateView, {
      global: { plugins: [pinia, router] }
    })
    await flushPromises()

    const creationStore = useCreationStore()
    creationStore.wanTrialAvailable = true
    creationStore.promptDraft = '水彩松林晨雾'
    await flushPromises()

    // Rapid switch: 301 -> 302 (slow) -> 301
    creationStore.selectedModelId = '302'
    await flushPromises()
    creationStore.selectedModelId = '301'
    await flushPromises()

    // Even if the slow 302 promise tries to resolve afterward, it must not overwrite 301
    slow302Holder.resolve?.(jsonResponse({ modelId: '302', pricingVersion: 9, costCredits: 20 }))
    await flushPromises()

    const submitBtn = wrapper.find('.submit-section .btn-primary')
    expect(submitBtn.text()).toContain('生成图片 · 10 点')
    await submitBtn.trigger('click')
    await flushPromises()

    expect(submittedBody).not.toBeNull()
    expect(submittedBody!.modelId).toBe('301')
    expect(submittedBody!.pricingVersion).toBe(1)
    wrapper.unmount()
  })

  // -------------------------------------------------------------------------
  // P1-3 (Creation): Cross-page retry after 503 preserves original Idempotency-Key
  // -------------------------------------------------------------------------
  it('P1-3 (Creation): preserves Idempotency-Key in Pinia across route unmount/remount after 503', async () => {
    const receivedKeys: string[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      }
      if (url.includes('/api/models/301/quote')) {
        return jsonResponse({ modelId: '301', pricingVersion: 1, costCredits: 10 })
      }
      if (url.includes('/api/models/302/quote')) {
        return jsonResponse({ code: 'MODEL_UNAVAILABLE' }, 404)
      }
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        const headers = init.headers as Record<string, string>
        receivedKeys.push(headers['Idempotency-Key'])
        if (receivedKeys.length === 1) {
          return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
        }
        return jsonResponse(
          { requestId: headers['Idempotency-Key'], taskId: '9001', status: 'QUEUED', costCredits: 10 },
          202
        )
      }
      if (url.endsWith('/api/tasks')) {
        return jsonResponse([])
      }
      return jsonResponse({})
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    // First mount -> submit gets 503
    const wrapper1 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()
    const creationStore = useCreationStore()
    creationStore.promptDraft = '白色陶瓷杯在胡桃木桌上'
    await flushPromises()

    await wrapper1.find('.submit-section .btn-primary').trigger('click')
    await flushPromises()
    expect(receivedKeys.length).toBe(1)
    expect(creationStore.pendingSubmission?.idempotencyKey).toBe(receivedKeys[0])

    // Simulate navigating away to /library and coming back to /create
    wrapper1.unmount()

    const wrapper2 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()

    // Recovery banner is shown and retrying sends the EXACT SAME Idempotency-Key
    expect(wrapper2.find('.pending-recovery-box').exists()).toBe(true)
    await wrapper2.find('.pending-recovery-actions .btn-secondary').trigger('click')
    await flushPromises()

    expect(receivedKeys.length).toBe(2)
    expect(receivedKeys[1]).toBe(receivedKeys[0])
    expect(creationStore.pendingSubmission).toBeNull()
    wrapper2.unmount()
  })

  // -------------------------------------------------------------------------
  // P1-3 (Purchase): Reopening modal or retrying after 503 reuses Idempotency-Key
  // -------------------------------------------------------------------------
  it('P1-3 (Purchase): preserves Idempotency-Key in Pinia after 503 when closing/reopening confirm modal', async () => {
    const purchaseKeys: string[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/packages')) {
        return jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }])
      }
      if (url.includes('/api/campaigns')) {
        return jsonResponse([])
      }
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
      }
      if (url.endsWith('/api/purchases') && init?.method === 'POST') {
        const headers = init.headers as Record<string, string>
        purchaseKeys.push(headers['Idempotency-Key'])
        if (purchaseKeys.length === 1) {
          return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
        }
        return jsonResponse({ requestId: headers['Idempotency-Key'], purchaseNo: 'P-1001' }, 202)
      }
      if (url.startsWith('/api/purchases/')) return jsonResponse({ code: 'PURCHASE_NOT_FOUND' }, 404)
      return jsonResponse({})
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/credits')
    await router.isReady()

    const wrapper = mount(CreditsView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await flushPromises()

    // Open confirm modal and submit -> 503
    await wrapper.find('.package-card button').trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()

    const creditsStore = useCreditsStore()
    expect(purchaseKeys.length).toBe(1)
    expect(creditsStore.pendingPurchaseList[0]?.idempotencyKey).toBe(purchaseKeys[0])

    // Close modal, reopen same package, confirm again -> must reuse EXACT same Idempotency-Key
    await wrapper.find('.confirm-foot .btn-secondary').trigger('click')
    await flushPromises()
    await wrapper.find('.package-card button').trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()

    expect(purchaseKeys.length).toBe(2)
    expect(purchaseKeys[1]).toBe(purchaseKeys[0])
    expect(creditsStore.pendingPurchaseList.length).toBe(0)
    wrapper.unmount()
  })

  // -------------------------------------------------------------------------
  // P2-1: Payment returning PAID immediately hides pay button even if order poll lags
  // -------------------------------------------------------------------------
  it('P2-1: hides payment button immediately after POST /payments returns PAID while order still reports PENDING_PAYMENT', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/purchases/REQ-1')) {
        return jsonResponse({
          requestId: 'REQ-1',
          purchaseNo: 'PUR-1',
          orderNo: 'ORD-1',
          orderStatus: 'PENDING_PAYMENT',
          fulfillmentStatus: 'NONE',
          expireAt: new Date(Date.now() + 10 * 60_000).toISOString(),
          amountFen: 990,
          credits: 100
        })
      }
      if (url.includes('/api/orders/ORD-1/payments') && init?.method === 'POST') {
        return jsonResponse({ orderNo: 'ORD-1', paymentNo: 'PAY-1', status: 'PAID' })
      }
      return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/purchases/REQ-1')
    await router.isReady()

    const wrapper = mount(PurchaseProgressView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await waitForPurchaseDetails(wrapper)

    const payBtn = wrapper.find('.action-bar .btn-primary')
    expect(payBtn.text()).toContain('模拟支付')
    await payBtn.trigger('click')
    await flushPromises()

    // Even though GET /api/purchases/REQ-1 still returned PENDING_PAYMENT, UI must be in PAID_PENDING without pay button
    expect(wrapper.find('.status-title').text()).toBe('支付成功，算力到账中')
    expect(wrapper.text()).not.toContain('模拟支付 ¥9.90')
    wrapper.unmount()
  })

  // -------------------------------------------------------------------------
  // P2-2: Stale GET /api/tasks must not overwrite newly accepted task
  // -------------------------------------------------------------------------
  it('P2-2: ignores stale GET /api/tasks response that started before task submission', async () => {
    const staleListHolder: { resolve: ((res: Response) => void) | null } = { resolve: null }
    let listCallCount = 0

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = String(input)
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        return Promise.resolve(
          jsonResponse({ requestId: 'REQ-NEW', taskId: 'TASK-NEW', status: 'QUEUED', costCredits: 10 }, 202)
        )
      }
      if (url.endsWith('/api/tasks')) {
        listCallCount += 1
        if (listCallCount === 1) {
          return new Promise<Response>((resolve) => {
            staleListHolder.resolve = resolve
          })
        }
        return Promise.resolve(
          jsonResponse([
            {
              taskId: 'TASK-NEW',
              status: 'QUEUED',
              costCredits: 10,
              createdAt: new Date().toISOString(),
              assets: []
            }
          ])
        )
      }
      return Promise.resolve(jsonResponse({ available: 90, frozen: 10, granted: 100, consumed: 0 }))
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const creationStore = useCreationStore()

    // Start slow older GET /api/tasks
    const stalePromise = creationStore.refreshTasks()

    // Submit a new task while the old list fetch is still in flight
    const submitRes = await creationStore.submitTask({
      prompt: '晨光小屋',
      quote: {
        modelId: '301',
        pricingVersion: 1,
        costCredits: 10,
        modelName: '本地插画模型 · 演示',
        badgeText: '演示模式',
        maxPromptLength: 2000,
        width: 768,
        height: 768
      },
      idempotencyKey: 'TASK-KEY-1'
    })
    expect(submitRes.ok).toBe(true)
    expect(creationStore.activeTaskId).toBe('TASK-NEW')

    // Now resolve the stale earlier GET /api/tasks with empty array []
    staleListHolder.resolve?.(jsonResponse([]))
    await stalePromise
    await flushPromises()

    // Newly accepted task must NOT be overwritten
    expect(creationStore.tasks.some((t) => t.taskId === 'TASK-NEW')).toBe(true)
    expect(creationStore.activeTaskId).toBe('TASK-NEW')
    creationStore.stopPolling()
  })

  // -------------------------------------------------------------------------
  // P2-3: PrivateImage bounds automatic retries on decode failure
  // -------------------------------------------------------------------------
  it('P2-3: stops automatic retries after bounded decode failure and shows manual retry button', async () => {
    let assetFetchCount = 0
    vi.spyOn(URL, 'createObjectURL').mockImplementation(() => `blob:test-${assetFetchCount}`)
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined)
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.includes('/api/assets/ASSET-CORRUPT')) {
        assetFetchCount += 1
        return new Response(new Blob(['corrupted-not-png'], { type: 'image/png' }), { status: 200 })
      }
      return jsonResponse([])
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)

    const wrapper = mount(PrivateImage, {
      props: { assetId: 'ASSET-CORRUPT' },
      global: { plugins: [pinia] }
    })
    await flushPromises()
    expect(assetFetchCount).toBe(1)

    // 1st img decode error -> triggers 1 automatic retry
    await wrapper.find('img').trigger('error')
    await flushPromises()
    expect(assetFetchCount).toBe(2)

    // 2nd img decode error -> must STOP auto-retrying and render error state with manual button
    await wrapper.find('img').trigger('error')
    await flushPromises()
    expect(assetFetchCount).toBe(2)

    const mediaStore = useMediaStore()
    expect(mediaStore.getEntry('ASSET-CORRUPT').status).toBe('error')
    expect(wrapper.find('.private-img-error button').text()).toContain('重新加载图片')
    wrapper.unmount()
  })

  // -------------------------------------------------------------------------
  // P2-4: PurchaseProgressView initial 503 renders explicit error + refresh CTA
  // -------------------------------------------------------------------------
  it('P2-4: displays explicit load error and refresh button when initial purchase lookup returns 503', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.includes('/api/purchases/REQ-503')) {
        return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
      }
      return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/purchases/REQ-503')
    await router.isReady()

    const wrapper = mount(PurchaseProgressView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await waitForPurchaseDetails(wrapper)

    expect(wrapper.find('.status-title').text()).toBe('暂时无法读取购买进度')
    expect(wrapper.find('.status-title').text()).not.toContain('正在创建订单')
    expect(wrapper.find('.notice-banner.danger').exists()).toBe(true)
    expect(wrapper.find('.action-bar .btn-primary').text()).toContain('刷新进度')
    wrapper.unmount()
  })

  it('backs off on Retry-After, pauses hidden polling and stops at a rejected queue result', async () => {
    vi.useFakeTimers()
    vi.spyOn(Math, 'random').mockReturnValue(0.5)
    let hidden = false
    vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
    let calls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      if (String(input) !== '/api/purchases/REQ-QUEUE') return jsonResponse([])
      calls++
      if (calls === 2) return jsonResponse({ code: 'GATEWAY_BUSY' }, 429, { 'Retry-After': '4' })
      return jsonResponse({
        requestId: 'REQ-QUEUE', purchaseNo: 'PUR-QUEUE', orderNo: null, expireAt: null, amountFen: 990, credits: 100,
        fulfillmentStatus: 'NONE', orderStatus: calls === 1 ? 'QUEUED' : 'REJECTED',
        rejectionCode: calls === 1 ? null : 'QUEUE_EXPIRED'
      })
    })
    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/purchases/REQ-QUEUE')
    await router.isReady()
    const wrapper = mount(PurchaseProgressView, { global: { plugins: [pinia, router] } })
    try {
      await vi.advanceTimersByTimeAsync(549)
      expect(calls).toBe(0)
      await vi.advanceTimersByTimeAsync(1)
      expect(calls).toBe(1)
      expect(wrapper.text()).toContain('正在排队，名额待确认')
      expect(wrapper.text()).not.toContain('模拟支付')
      await vi.advanceTimersByTimeAsync(750)
      expect(calls).toBe(2)
      await wrapper.get('.action-bar button').trigger('click')
      expect(calls).toBe(2)
      hidden = true
      document.dispatchEvent(new Event('visibilitychange'))
      await vi.advanceTimersByTimeAsync(3000)
      hidden = false
      document.dispatchEvent(new Event('visibilitychange'))
      await vi.advanceTimersByTimeAsync(999)
      expect(calls).toBe(2)
      await vi.advanceTimersByTimeAsync(501)
      expect(calls).toBe(3)
      expect(wrapper.text()).toContain('排队等待已超时')
      expect(wrapper.text()).toContain('查看活动与最新报价')
      await vi.advanceTimersByTimeAsync(30_000)
      expect(calls).toBe(3)
    } finally {
      wrapper.unmount()
    }
  })

  it('renders paused inventory without a purchase entry', async () => {
    const now = Date.now()
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      if (String(input).startsWith('/api/campaigns')) return jsonResponse([{
        campaignId: '901', packageId: '201', packageVersion: 1, priceFen: 500, credits: 100, available: 8,
        startAt: new Date(now - 1000).toISOString(), endAt: new Date(now + 60_000).toISOString(), admissionAvailable: false
      }])
      if (String(input) === '/api/packages') return jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }])
      return jsonResponse([])
    })
    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/credits?tab=campaigns')
    await router.isReady()
    const wrapper = mount(CreditsView, { global: { plugins: [pinia, router], stubs: { Teleport: true } } })
    await flushPromises()
    const card = wrapper.get('.campaign-card')
    expect(card.text()).toContain('暂停受理')
    expect(card.text()).toContain('8 份')
    expect(card.get('button').attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  // =========================================================================
  // Round-2 Review Regressions (2 P1 + 2 P2)
  // =========================================================================

  it('R2-P1-A (Creation): blocks duplicate key when leaving and returning while POST /api/tasks is still in flight', async () => {
    const taskPostKeys: string[] = []
    const inFlightHolder: { resolve: ((res: Response) => void) | null } = { resolve: null }

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = String(input)
      if (url.includes('/api/credits')) {
        return Promise.resolve(jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 }))
      }
      if (url.includes('/api/models/301/quote')) {
        return Promise.resolve(jsonResponse({ modelId: '301', pricingVersion: 1, costCredits: 10 }))
      }
      if (url.includes('/api/models/302/quote')) {
        return Promise.resolve(jsonResponse({ code: 'MODEL_UNAVAILABLE' }, 404))
      }
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        const headers = init.headers as Record<string, string>
        taskPostKeys.push(headers['Idempotency-Key'])
        return new Promise<Response>((resolve) => {
          inFlightHolder.resolve = resolve
        })
      }
      return Promise.resolve(jsonResponse([]))
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    const wrapper1 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()
    const creationStore = useCreationStore()
    creationStore.promptDraft = '湖边木屋与夕阳'
    await flushPromises()

    // Start POST /api/tasks (kept pending in flight)
    void wrapper1.find('.submit-section .btn-primary').trigger('click')
    await flushPromises()
    expect(taskPostKeys.length).toBe(1)
    expect(creationStore.pendingSubmission?.state).toBe('IN_FLIGHT')

    // Leave page and come back while request is STILL in flight
    wrapper1.unmount()
    const wrapper2 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()

    // In-flight banner must appear and primary button must be disabled, preventing a second Idempotency-Key
    expect(wrapper2.find('.pending-recovery-box').text()).toContain('创作请求正在提交中')
    const btn2 = wrapper2.find('.submit-section .btn-primary')
    expect((btn2.element as HTMLButtonElement).disabled).toBe(true)
    await btn2.trigger('click')
    await flushPromises()
    expect(taskPostKeys.length).toBe(1)

    // Settle in-flight request
    inFlightHolder.resolve?.(
      jsonResponse({ requestId: taskPostKeys[0], taskId: 'T-INFLIGHT', status: 'QUEUED', costCredits: 10 }, 202)
    )
    await flushPromises()
    expect(creationStore.pendingSubmission).toBeNull()
    creationStore.stopPolling()
    wrapper2.unmount()
  })

  it('retains the purchase key and honors Retry-After after a purchase is rate limited', async () => {
    const keys: string[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.endsWith('/api/packages')) return jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }])
      if (url.includes('/api/campaigns')) return jsonResponse([])
      if (url.includes('/api/credits')) return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
      if (url.endsWith('/api/purchases') && init?.method === 'POST') {
        const key = (init.headers as Record<string, string>)['Idempotency-Key']
        keys.push(key)
        return keys.length === 1
          ? jsonResponse({ code: 'CAMPAIGN_BUSY' }, 429, { 'Retry-After': '10' })
          : jsonResponse({ requestId: key, purchaseNo: '231' }, 202)
      }
      return jsonResponse({})
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/credits')
    await router.isReady()
    const wrapper = mount(CreditsView, { global: { plugins: [pinia, router], stubs: { Teleport: true } } })
    const time = vi.spyOn(Date, 'now').mockReturnValue(Date.now())
    try {
      await flushPromises()
      await wrapper.get('.package-card button').trigger('click')
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()
      const pending = useCreditsStore().pendingPurchaseList[0]
      expect(pending.idempotencyKey).toBe(keys[0])
      expect(pending.retryAt).toBe(Date.now() + 10_000)

      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()
      expect(keys).toHaveLength(1)
      time.mockReturnValue(pending.retryAt!)
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      await flushPromises()
      expect(keys).toEqual([pending.idempotencyKey, pending.idempotencyKey])
      expect(useCreditsStore().pendingPurchaseList).toHaveLength(0)
    } finally {
      time.mockRestore()
      wrapper.unmount()
    }
  })

  it('R2-P1-A (Purchase): blocks duplicate key when leaving and returning while POST /api/purchases is still in flight', async () => {
    const purchaseKeys: string[] = []
    const inFlightHolder: { resolve: ((res: Response) => void) | null } = { resolve: null }

    vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
      const url = String(input)
      if (url.includes('/api/packages')) {
        return Promise.resolve(jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }]))
      }
      if (url.includes('/api/campaigns')) {
        return Promise.resolve(jsonResponse([]))
      }
      if (url.includes('/api/credits')) {
        return Promise.resolve(jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 }))
      }
      if (url.endsWith('/api/purchases') && init?.method === 'POST') {
        const headers = init.headers as Record<string, string>
        purchaseKeys.push(headers['Idempotency-Key'])
        return new Promise<Response>((resolve) => {
          inFlightHolder.resolve = resolve
        })
      }
      return Promise.resolve(jsonResponse({}))
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/credits')
    await router.isReady()

    const wrapper1 = mount(CreditsView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await flushPromises()

    await wrapper1.find('.package-card button').trigger('click')
    await flushPromises()
    void wrapper1.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()

    const creditsStore = useCreditsStore()
    expect(purchaseKeys.length).toBe(1)
    expect(creditsStore.pendingPurchaseList[0]?.state).toBe('IN_FLIGHT')

    // Unmount and remount while purchase is still in flight
    wrapper1.unmount()
    const wrapper2 = mount(CreditsView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await flushPromises()

    expect(wrapper2.text()).toContain('购买请求正在处理中，请勿重复下单')

    // Attempting to buy the same package again while in flight must NOT send a 2nd request
    await wrapper2.find('.package-card button').trigger('click')
    await flushPromises()
    await wrapper2.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()
    expect(purchaseKeys.length).toBe(1)

    inFlightHolder.resolve?.(jsonResponse({ requestId: purchaseKeys[0], purchaseNo: 'P-INFLIGHT' }, 202))
    await flushPromises()
    expect(creditsStore.pendingPurchaseList.length).toBe(0)
    wrapper2.unmount()
  })

  it('R2-P1-B: preserves independent Idempotency-Keys when multiple packages fail with 503', async () => {
    const submitted: Array<{ packageId: string; key: string }> = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/packages')) {
        return jsonResponse([
          { packageId: '201', version: 1, priceFen: 990, credits: 100 },
          { packageId: '202', version: 1, priceFen: 2990, credits: 350 }
        ])
      }
      if (url.includes('/api/campaigns')) {
        return jsonResponse([])
      }
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
      }
      if (url.endsWith('/api/purchases') && init?.method === 'POST') {
        const body = JSON.parse(String(init.body)) as { packageId: string }
        const key = (init.headers as Record<string, string>)['Idempotency-Key']
        submitted.push({ packageId: body.packageId, key })
        if (submitted.length <= 2) {
          return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
        }
        return jsonResponse({ requestId: key, purchaseNo: 'P-A-REPLAY' }, 202)
      }
      if (url.startsWith('/api/purchases/')) return jsonResponse({ code: 'PURCHASE_NOT_FOUND' }, 404)
      return jsonResponse({})
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/credits')
    await router.isReady()

    const wrapper = mount(CreditsView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await flushPromises()

    const pkgButtons = wrapper.findAll('.package-card button')
    expect(pkgButtons.length).toBe(2)

    // Package A -> 503
    await pkgButtons[0].trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-secondary').trigger('click')
    await flushPromises()

    // Package B -> 503
    await pkgButtons[1].trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-secondary').trigger('click')
    await flushPromises()

    const creditsStore = useCreditsStore()
    expect(creditsStore.pendingPurchaseList.length).toBe(2)
    const keyA = submitted[0].key
    const keyB = submitted[1].key
    expect(keyA).not.toBe(keyB)

    // Reopen Package A and confirm -> must reuse keyA (not mint a 3rd key!)
    await pkgButtons[0].trigger('click')
    await flushPromises()
    await wrapper.find('.confirm-foot .btn-primary').trigger('click')
    await flushPromises()

    expect(submitted.length).toBe(3)
    expect(submitted[2].packageId).toBe('201')
    expect(submitted[2].key).toBe(keyA)
    // Package B must still remain tracked in pendingPurchaseList
    expect(creditsStore.pendingPurchaseList.length).toBe(1)
    expect(creditsStore.pendingPurchaseList[0].idempotencyKey).toBe(keyB)
    wrapper.unmount()
  })

  it('R2-P2-A: keeps payment button hidden across route leave/return after PAID receipt while server lags', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/purchases/REQ-PERSIST')) {
        return jsonResponse({
          requestId: 'REQ-PERSIST',
          purchaseNo: 'PUR-PERSIST',
          orderNo: 'ORD-PERSIST',
          orderStatus: 'PENDING_PAYMENT',
          fulfillmentStatus: 'NONE',
          expireAt: new Date(Date.now() + 10 * 60_000).toISOString(),
          amountFen: 990,
          credits: 100
        })
      }
      if (url.includes('/api/orders/ORD-PERSIST/payments') && init?.method === 'POST') {
        return jsonResponse({ orderNo: 'ORD-PERSIST', paymentNo: 'PAY-PERSIST', status: 'PAID' })
      }
      return jsonResponse({ available: 0, frozen: 0, granted: 0, consumed: 0 })
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/purchases/REQ-PERSIST')
    await router.isReady()

    // First visit: click pay -> receives PAID
    const wrapper1 = mount(PurchaseProgressView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await waitForPurchaseDetails(wrapper1)
    await wrapper1.find('.action-bar .btn-primary').trigger('click')
    await flushPromises()
    expect(wrapper1.find('.status-title').text()).toBe('支付成功，算力到账中')
    wrapper1.unmount()

    // Re-enter progress page while backend orderStatus is STILL PENDING_PAYMENT
    const wrapper2 = mount(PurchaseProgressView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await waitForPurchaseDetails(wrapper2)

    expect(wrapper2.find('.status-title').text()).toBe('支付成功，算力到账中')
    expect(wrapper2.text()).not.toContain('模拟支付')
    wrapper2.unmount()
  })

  it('R2-P2-B: invalidates cached quote and disables generate when re-entering workbench hits quote 503', async () => {
    let failQuote = false
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      }
      if (url.includes('/api/models/301/quote')) {
        if (failQuote) {
          return jsonResponse({ code: 'STATUS_UNAVAILABLE' }, 503)
        }
        return jsonResponse({ modelId: '301', pricingVersion: 1, costCredits: 10 })
      }
      if (url.includes('/api/models/302/quote')) {
        return jsonResponse({ code: 'MODEL_UNAVAILABLE' }, 404)
      }
      return jsonResponse([])
    })

    const pinia = createPinia()
    seedLoggedInSession(pinia)
    const router = createTestRouter('/create')
    await router.isReady()

    // First visit succeeds and caches 10-point quote in store
    const wrapper1 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()
    const creationStore = useCreationStore()
    creationStore.promptDraft = '秋日林间小径'
    await flushPromises()
    expect((wrapper1.find('.submit-section .btn-primary').element as HTMLButtonElement).disabled).toBe(false)
    wrapper1.unmount()

    // Re-enter workbench when quote API now returns 503 -> must disable generate immediately
    failQuote = true
    const wrapper2 = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()

    const submitBtn = wrapper2.find('.submit-section .btn-primary')
    expect((submitBtn.element as HTMLButtonElement).disabled).toBe(true)
    expect(submitBtn.text()).toContain('请先获取有效报价')

    // Quote recovers -> clicking "重查报价" restores generate button
    failQuote = false
    await wrapper2.find('.quote-error-banner button').trigger('click')
    await flushPromises()

    const restoredBtn = wrapper2.find('.submit-section .btn-primary')
    expect((restoredBtn.element as HTMLButtonElement).disabled).toBe(false)
    expect(restoredBtn.text()).toContain('生成图片 · 10 点')
    wrapper2.unmount()
  })

  it('registers using only phone and password, signs in and preserves the draft', async () => {
    const requests: [string, unknown][] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input).startsWith('/bff/')) requests.push([String(input), JSON.parse(String(init?.body))])
      if (String(input) === '/bff/auth/register') return jsonResponse({ registered: true })
      if (String(input) === '/bff/auth/login') {
        return jsonResponse({ userId: '991000000000000001', token: 'session-a', code: 'TEST_CHANNEL' })
      }
      return jsonResponse([])
    })
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.init()
    const creation = useCreationStore()
    creation.promptDraft = '星空下的木屋'
    const credentials = { mobile: '13800138000', password: 'test-password' }
    expect((await auth.registerWithPassword(credentials)).ok).toBe(true)
    expect(requests).toEqual([['/bff/auth/register', credentials], ['/bff/auth/login', credentials]])
    expect(auth.session?.userId).toBe('991000000000000001')
    expect(creation.promptDraft).toBe('星空下的木屋')
    expect(sessionStorage.getItem('lingcanvas.session.v1')).not.toContain(credentials.password)
    await flushPromises()
  })

  it('validates signup locally and never logs in on duplicate signup', async () => {
    const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      jsonResponse({ code: 'USER_EXIST', message: '该手机号已注册，请直接登录。' }, 409)
    )
    setActivePinia(createPinia())
    const auth = useAuthStore()
    const credentials = { mobile: '13800138000', password: 'test-password' }
    for (const invalid of [{ mobile: '123' }, { password: 'short' }, { password: ' '.repeat(8) }, { password: 'a'.repeat(129) }]) {
      expect((await auth.registerWithPassword({ ...credentials, ...invalid })).ok).toBe(false)
    }
    expect(fetch).not.toHaveBeenCalled()
    const duplicate = await auth.registerWithPassword(credentials)
    expect(duplicate.switchToLogin).toBe(true)
    expect(duplicate.error).toContain('已注册')
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(auth.session).toBeNull()
  })

  it('offers login after successful signup when auto login fails and identifies wrong passwords', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(jsonResponse({ registered: true }))
      .mockResolvedValueOnce(jsonResponse({ code: 'AUTH_UNAVAILABLE' }, 503))
      .mockResolvedValueOnce(jsonResponse({ code: 'INVALID_CREDENTIALS' }, 401))
    setActivePinia(createPinia())
    const auth = useAuthStore()
    const credentials = { mobile: '13800138000', password: 'test-password' }
    const result = await auth.registerWithPassword(credentials)
    expect(result.switchToLogin).toBe(true)
    expect(result.error).toContain('注册成功')
    expect((await auth.loginWithPassword(credentials)).error).toBe('手机号或密码不正确。')
    expect(auth.session).toBeNull()
  })

  it.each([202, 503, 401])('ignores a previous account’s late purchase response (HTTP %i)', async (status) => {
    const delayed = deferredResponse()
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/purchases' && init?.method === 'POST') return delayed.promise
      if (String(input) === '/api/packages') {
        return jsonResponse([{ packageId: '201', version: 1, priceFen: 990, credits: 100 }])
      }
      if (String(input) === '/bff/auth/login') {
        return jsonResponse({ userId: '99002', token: 'session-b', code: 'TEST_CHANNEL' })
      }
      return jsonResponse([])
    })
    const pinia = createPinia()
    const { authStore } = seedLoggedInSession(pinia)
    const credits = useCreditsStore()
    const router = createTestRouter('/credits')
    await router.isReady()
    const wrapper = mount(CreditsView, { global: { plugins: [pinia, router], stubs: { Teleport: true } } })
    try {
      await flushPromises()
      await wrapper.get('.package-card button').trigger('click')
      await wrapper.get('.confirm-foot .btn-primary').trigger('click')
      const requestId = credits.pendingPurchaseList[0].idempotencyKey
      authStore.logout()
      await authStore.loginWithPassword({ mobile: '10000000002', password: 'fixture' })
      delayed.resolve(jsonResponse({ requestId, purchaseNo: 'purchase-a' }, status))
      await flushPromises()
      expect(authStore.session?.userId).toBe('99002')
      expect(credits.localPurchases).toEqual([])
      expect(credits.pendingPurchaseList).toEqual([])
      expect(localStorage.getItem('lingcanvas.localPurchases.v1.99002')).toBeNull()
      expect(router.currentRoute.value.path).toBe('/credits')
      expect(wrapper.find('.confirm-foot').exists()).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['PAID', 'UNKNOWN', 'GRANTED', 'LOGOUT'])(
    'keeps an in-flight payment locked across remount and handles a late %s result',
    async (outcome) => {
      const delayed = deferredResponse()
      let payments = 0
      let granted = false
      vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
        if (String(input) === '/api/orders/ORD-A/payments' && init?.method === 'POST') {
          payments++
          return delayed.promise
        }
        if (String(input) === '/api/purchases/REQ-A') {
          return jsonResponse({
            requestId: 'REQ-A', purchaseNo: 'PUR-A', orderNo: 'ORD-A',
            orderStatus: granted ? 'PAID' : 'PENDING_PAYMENT',
            fulfillmentStatus: granted ? 'GRANTED' : 'NONE',
            expireAt: new Date(Date.now() + 600_000).toISOString(), amountFen: 990, credits: 100
          })
        }
        return jsonResponse([])
      })
      const pinia = createPinia()
      const { authStore } = seedLoggedInSession(pinia)
      const credits = useCreditsStore()
      const router = createTestRouter('/purchases/REQ-A')
      await router.isReady()
      const mountProgress = () => mount(PurchaseProgressView, {
        global: { plugins: [pinia, router], stubs: { Teleport: true } }
      })
      const first = mountProgress()
      await waitForPurchaseDetails(first)
      await first.get('.action-bar .btn-primary').trigger('click')
      first.unmount()

      const second = mountProgress()
      try {
        await waitForPurchaseDetails(second)
        expect(payments).toBe(1)
        expect(second.text()).not.toContain('模拟支付 ¥9.90')
        expect(second.text()).not.toContain('取消订单')
        if (outcome === 'GRANTED') {
          granted = true
          await second.get('.action-bar button').trigger('click')
          await flushPromises()
        }
        if (outcome === 'LOGOUT') authStore.logout()
        delayed.resolve(jsonResponse({ orderNo: 'ORD-A', paymentNo: 'PAY-A', status: outcome === 'UNKNOWN' ? 'UNKNOWN' : 'PAID' }))
        await flushPromises()
        expect(payments).toBe(1)
        if (outcome === 'GRANTED' || outcome === 'LOGOUT') {
          expect(credits.getOrderPaymentHint('ORD-A')).toBeNull()
        } else {
          expect(second.get('.status-title').text()).toBe(
            outcome === 'PAID' ? '支付成功，算力到账中' : '正在核对支付结果'
          )
        }
      } finally {
        second.unmount()
      }
    }
  )
})
