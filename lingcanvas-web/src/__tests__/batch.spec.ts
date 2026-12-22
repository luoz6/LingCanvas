import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
import { useAuthStore } from '@/stores/auth'
import { useBatchDraftStore } from '@/stores/batchDraft'
import { useCreditsStore } from '@/stores/credits'
import BatchDetailView from '@/views/BatchDetailView.vue'
import LibraryView from '@/views/LibraryView.vue'
import RecipeEditor from '@/components/RecipeEditor.vue'
import TemplateWorkbench from '@/views/TemplateWorkbench.vue'
import TemplateGallery from '@/components/TemplateGallery.vue'
import { centeredCrop } from '@/utils/crop'

const template = {
  templateId: '1001',
  appId: '102',
  version: 1,
  title: '商品场景',
  cover: '/samples/product-scene-sample.jpg',
  example: { description: '桌上的白瓷杯', fields: { subject: '白瓷杯' }, source: 'DEMO_SAMPLE' },
  fields: [{ key: 'subject', label: '主体', required: true, maxLength: 80 }],
  styles: [
    { key: 'daylight', label: '自然侧光', description: '柔和光线' },
    { key: 'warm', label: '暖调木桌', description: '暖色画面' }
  ],
  modelIds: ['301']
}

const demo = { modelId: '301', mode: 'DEMO', maxBatchSize: 6, maxPromptLength: 2000 }
const trial = { modelId: '302', mode: 'WAN_TRIAL', maxBatchSize: 2, maxPromptLength: 500 }
const quote = {
  templateVersion: 1, pricingVersion: 1, unitCredits: 10, totalCredits: 20, width: 768, height: 768,
  items: [{ index: 0, style: 'warm', prompt: '暖色画面' }, { index: 1, style: 'daylight', prompt: '柔和光线' }],
  previewHash: 'a'.repeat(64)
}

function response(value: unknown, status = 200): Response {
  return new Response(JSON.stringify(value), { status })
}

function session(id: string) {
  return { userId: id, token: id, code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
}

async function workbench(user?: string) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  if (user) auth.session = session(user)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/batches/:batchId', name: 'batch-detail', component: { template: '<div />' } },
      { path: '/:pathMatch(.*)*', component: { template: '<div />' } }
    ]
  })
  await router.push('/create?templateId=1001')
  const wrapper = mount(TemplateWorkbench, {
    props: { templateId: '1001' },
    global: { plugins: [pinia, router], stubs: { teleport: true } }
  })
  await flushPromises()
  return { wrapper, auth, router }
}

afterEach(() => {
  sessionStorage.clear()
  localStorage.clear()
  vi.restoreAllMocks()
})

it('finds an otherwise hidden style and shows its name first in the gallery', async () => {
  const extra = [{ key: 'one', label: '复古' }, { key: 'two', label: '青花瓷' }]
  vi.spyOn(globalThis, 'fetch').mockImplementation(async () => response({
    items: [template, { ...template, templateId: '1007', title: '国风艺术', styles: [...template.styles, ...extra] }]
  }))
  const wrapper = mount(TemplateGallery, { global: { stubs: { RouterLink: { template: '<div><slot /></div>' } } } })
  await flushPromises()
  expect(wrapper.get('.footnote').text()).toContain('2 个模板 · 6 种风格')
  await wrapper.get('input').setValue('青花瓷')
  expect(wrapper.findAll('.template-card')).toHaveLength(1)
  expect(wrapper.get('h3').text()).toContain('国风艺术')
  expect(wrapper.get('.template-copy p').text()).toMatch(/^青花瓷/)
  wrapper.unmount()
})

it('limits recommendations to the model, estimates credits and restores a local favorite', async () => {
  const styles = [...template.styles, { key: 'studio', label: '棚拍' }].map(s => ({ ...s, image: '/' + s.key }))
  vi.spyOn(globalThis, 'fetch').mockImplementation(async url => String(url).includes('/models?')
    ? response({ items: [{ ...demo, maxBatchSize: 2, unitCredits: 15 }] })
    : response({ items: [{ ...template, styles, recommended: ['warm', 'daylight', 'studio'] }], demoUnitCredits: 10 }))
  const { wrapper } = await workbench('demo')
  const click = (text: string) => wrapper.findAll('button').find(b => b.text() === text)!.trigger('click')
  await click('推荐组合')
  expect(wrapper.get('.estimate strong').text()).toBe('30 点')
  expect(wrapper.findAll('figcaption').map(c => c.text())).toEqual(['暖调木桌', '自然侧光'])
  expect(wrapper.get('[value="studio"]').attributes('disabled')).toBeDefined()
  await click('收藏风格组合到本机')
  await click('清空')
  expect(wrapper.find('.estimate').exists()).toBe(false)
  await click('暖调木桌 + 自然侧光')
  expect(wrapper.get('.selection-limit').text()).toContain('2 / 2')
  wrapper.unmount()
})

it('restores a named template after reload, confirms replacement and isolates accounts', async () => {
  vi.spyOn(globalThis, 'fetch').mockImplementation(async url => String(url).includes('/models?')
    ? response({ items: [demo] }) : response({ items: [template] }))
  const first = await workbench('owner')
  await first.wrapper.get('textarea').setValue('春日香水')
  await first.wrapper.get('[value="warm"]').setValue(true)
  await first.wrapper.get('.presets [aria-expanded]').trigger('click')
  await first.wrapper.get('.editor input').setValue('我的样片')
  await first.wrapper.get('.editor button').trigger('click')
  first.wrapper.unmount()
  const { wrapper, auth } = await workbench('owner')
  await wrapper.get('textarea').setValue('其他草稿')
  await wrapper.get('.preset button').trigger('click')
  expect(wrapper.get('textarea').element.value).toBe('其他草稿')
  await wrapper.get('.confirm-foot .btn-primary').trigger('click')
  expect(wrapper.get('textarea').element.value).toBe('春日香水')
  expect(wrapper.get<HTMLInputElement>('[value="warm"]').element.checked).toBe(true)
  auth.session = session('other')
  await flushPromises()
  expect(wrapper.find('.preset').exists()).toBe(false)
  expect(wrapper.get('textarea').element.value).toBe('')
  wrapper.unmount()
})

it('centers five export ratios without stretching the source', () => {
  expect(centeredCrop(768, 768, '16:9')).toEqual({ left: 0, top: 168, w: 768, h: 432 })
  expect(centeredCrop(768, 768, '9:16')).toEqual({ left: 168, top: 0, w: 432, h: 768 })
  expect(centeredCrop(768, 768, '4:3')).toEqual({ left: 0, top: 96, w: 768, h: 576 })
  expect(centeredCrop(768, 768, '3:4')).toEqual({ left: 96, top: 0, w: 576, h: 768 })
  expect(centeredCrop(900, 768, '1:1')).toEqual({ left: 66, top: 0, w: 768, h: 768 })
})

async function deliveryPage(path: string) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  auth.session = session('owner')
  const stub = { template: '<div />' }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/batches/:batchId', name: 'batch-detail', component: stub },
      { path: '/works/:assetId', name: 'work-detail', component: stub },
      { path: '/:pathMatch(.*)*', component: stub }
    ]
  })
  await router.push(path)
  return { auth, router, global: { plugins: [pinia, router], stubs: { teleport: true, PrivateImage: true } } }
}

it('allows two selected images and abandons an authenticated ZIP when the owner changes', async () => {
  const items = ['901', '902', '903'].map((assetId, index) => ({
    index, assetId, taskId: `81${index}`, status: 'SUCCEEDED', style: 'warm', costCredits: 10
  }))
  const detail = {
    items, batchId: '6801', status: 'SUCCEEDED', total: 3, pending: 0, succeeded: 3,
    failed: 0, cancelled: 0, totalCredits: 30, frozenCredits: 0, consumedCredits: 30, releasedCredits: 0
  }
  let downloadSignal: AbortSignal | undefined
  let finishDownload!: (value: Response) => void
  const download = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const headers = new Headers(init?.headers)
    if (String(url).endsWith('/archive')) {
      expect(headers.get('token')).toBe('owner')
      expect(headers.get('code')).toBe('test')
      downloadSignal = init?.signal ?? undefined
      return new Promise(resolve => { finishDownload = resolve })
    }
    return headers.get('token') === 'owner' ? response(detail) : response({ code: 'NOT_FOUND' }, 404)
  })
  const page = await deliveryPage('/batches/6801')
  const wrapper = mount(BatchDetailView, { global: page.global })
  await flushPromises()
  const compare = wrapper.findAll('.batch-items button[aria-pressed]')
  await compare[0].trigger('click')
  await compare[1].trigger('click')
  expect(compare[2].attributes('disabled')).toBeDefined()
  expect(wrapper.get('[aria-label="作品对比"]').findAll('figure')).toHaveLength(2)
  await compare[0].trigger('click')
  expect(compare[2].attributes('disabled')).toBeUndefined()
  await wrapper.findAll('button').find(button => button.text() === '下载 ZIP')!.trigger('click')
  await flushPromises()
  page.auth.session = session('other')
  expect(downloadSignal?.aborted).toBe(true)
  const zip = new Uint8Array(22)
  zip.set([0x50, 0x4b, 0x05, 0x06])
  finishDownload(new Response(zip))
  await flushPromises()
  expect(download).not.toHaveBeenCalled()
  expect(wrapper.find('[aria-label="作品对比"]').exists()).toBe(false)
  wrapper.unmount()
})

it('loads asset pages independently and drops an old account response arriving after a switch', async () => {
  let finishOldPage!: (value: Response) => void
  const asset = (assetId: string) => ({
    assetId, taskId: '700', createdAt: '2026-01-01T00:00:00Z', mediaType: 'image/png'
  })
  const network = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    if (path === '/api/assets?cursor=old-page') {
      return new Promise(resolve => { finishOldPage = resolve })
    }
    if (path === '/api/assets') {
      return new Headers(init?.headers).get('token') === 'owner'
        ? response({ items: [asset('901')], nextCursor: 'old-page' })
        : response({ items: [asset('999')], nextCursor: null })
    }
    return response([])
  })
  const page = await deliveryPage('/library?tab=works')
  const wrapper = mount(LibraryView, { global: page.global })
  await flushPromises()
  expect(wrapper.find('a[href^="/works/901"]').exists()).toBe(true)
  await wrapper.get('.page-more').trigger('click')
  const pageFetch = network.mock.calls.find(([url]) => url === '/api/assets?cursor=old-page')
  page.auth.session = session('other')
  expect(pageFetch?.[1]?.signal?.aborted).toBe(true)
  finishOldPage(response({ items: [asset('902')], nextCursor: null }))
  await flushPromises()
  expect(wrapper.find('a[href^="/works/901"]').exists()).toBe(false)
  expect(wrapper.find('a[href^="/works/902"]').exists()).toBe(false)
  expect(wrapper.find('a[href^="/works/999"]').exists()).toBe(true)
  wrapper.unmount()
})

it('confirms the current single quote and keeps the original request when reuse is uncertain', async () => {
  const requests: RequestInit[] = []
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    if (path.endsWith('/recipe')) return response({ modelId: '301', prompt: '旧作品', width: 768, height: 768 })
    if (path.includes('/models/301/')) return response({ modelId: '301', pricingVersion: 3, costCredits: 17 })
    if (path.includes('/models/302/')) return response({ code: 'MODEL_UNAVAILABLE' }, 404)
    if (path === '/api/tasks' && init?.method === 'POST') {
      requests.push(init)
      return response({ code: 'SERVICE_UNAVAILABLE' }, 503)
    }
    return response([])
  })
  const page = await deliveryPage('/create?sourceTaskId=700')
  const wrapper = mount(RecipeEditor, { props: { taskId: '700' }, global: page.global })
  await flushPromises()
  expect(wrapper.text()).toContain('最新报价 17 点')
  expect(requests).toHaveLength(0)
  const submit = wrapper.get('button.btn-primary')
  await submit.trigger('click')
  expect(requests).toHaveLength(0)
  await wrapper.findAll('button').find(button => button.text() === '确认生成')!.trigger('click')
  await flushPromises()
  expect(requests).toHaveLength(1)
  expect(JSON.parse(String(requests[0].body))).toMatchObject({
    sourceTaskId: '700', modelId: '301', pricingVersion: 3, prompt: '旧作品'
  })
  expect(submit.attributes('disabled')).toBeDefined()
  expect(wrapper.text()).toContain('按原请求号重试')
  wrapper.unmount()
})

it('preserves a visitor draft on login and previews styles in selection order', async () => {
  let previewPayload: { styles?: string[]; fields?: Record<string, string> } = {}
  const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    if (String(url).includes('/models?')) return response({ items: [demo] })
    if (String(url) === '/api/batches/preview') {
      previewPayload = JSON.parse(String(init?.body))
      return response(quote)
    }
    return response({ items: [template] })
  })
  const { wrapper, auth } = await workbench()
  expect(fetch).toHaveBeenCalledTimes(1)
  await wrapper.get('textarea').setValue('访客草稿')
  await wrapper.findAll('input[type=checkbox]')[1].setValue(true)
  await wrapper.findAll('input[type=checkbox]')[0].setValue(true)
  expect(wrapper.text()).toContain('登录后预览')
  auth.session = session('A')
  await flushPromises()
  expect((wrapper.get('textarea').element as HTMLTextAreaElement).value).toBe('访客草稿')
  await wrapper.get('select').setValue('301')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(previewPayload).toMatchObject({ styles: ['warm', 'daylight'], fields: { subject: '访客草稿' } })
  expect(wrapper.text()).toContain('20 点')
  expect(wrapper.text()).toContain('10 点/张')
  wrapper.unmount()
})

it('requires a fresh preview after a strategy change and after a stale capability rejection', async () => {
  const previews: Record<string, unknown>[] = []
  const submissions: Record<string, unknown>[] = []
  let version = 'b'.repeat(64)
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    if (path.includes('/models?')) return response({ items: [
      { ...demo, capabilityVersion: version, strategies: ['FIXED', 'AUTO', 'FAST', 'ECONOMY'] }
    ] })
    if (path === '/api/batches/preview') {
      previews.push(JSON.parse(String(init?.body)))
      return response(quote)
    }
    if (path === '/api/batches') {
      submissions.push(JSON.parse(String(init?.body)))
      version = 'c'.repeat(64)
      return response({ code: 'CAPABILITY_CHANGED' }, 409)
    }
    return response({ items: [template] })
  })
  const { wrapper } = await workbench('owner')
  await wrapper.get('textarea').setValue('白瓷杯')
  for (const style of wrapper.findAll('input[type=checkbox]')) await style.setValue(true)
  await wrapper.get('#template-model').setValue('301')
  await wrapper.get('#batch-routing-policy').setValue('FAST')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(previews[0]).toMatchObject({ routingPolicy: 'FAST', capabilityVersion: version })
  const generate = () => wrapper.findAll('button').find(button => button.text() === '确认生成 2 张')
  expect(generate()).toBeDefined()
  await wrapper.get('#batch-routing-policy').setValue('ECONOMY')
  expect(generate()).toBeUndefined()
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  await generate()!.trigger('click')
  await wrapper.findAll('button').find(button => button.text() === '确认冻结并生成')!.trigger('click')
  await flushPromises()
  expect(submissions).toEqual([{ ...previews[1], pricingVersion: 1, previewHash: quote.previewHash }])
  expect(submissions[0].routingPolicy).toBe('ECONOMY')
  expect(wrapper.text()).toContain('模型能力已更新')
  expect(generate()).toBeUndefined()
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(previews[2]).toMatchObject({ routingPolicy: 'ECONOMY', capabilityVersion: version })
  expect(submissions).toHaveLength(1)
  wrapper.unmount()
})

it('aborts previous account requests and ignores a preview returned after switching accounts', async () => {
  let deliver: ((value: Response) => void) | undefined
  let previousSignal: AbortSignal | null | undefined
  vi.spyOn(globalThis, 'fetch').mockImplementation((url, init) => {
    if (String(url).includes('/models?')) {
      const token = new Headers(init?.headers).get('token')
      return Promise.resolve(response({ items: token === 'A' ? [demo, trial] : [demo] }))
    }
    if (String(url) === '/api/batches/preview') {
      previousSignal = init?.signal
      return new Promise(resolve => { deliver = resolve })
    }
    return Promise.resolve(response({ items: [template] }))
  })
  const { wrapper, auth } = await workbench('A')
  await wrapper.get('textarea').setValue('旧账号草稿')
  await wrapper.get('input[type=checkbox]').setValue(true)
  await wrapper.get('select').setValue('302')
  await wrapper.get('form').trigger('submit')
  expect(previousSignal?.aborted).toBe(false)
  auth.session = session('B')
  expect(previousSignal?.aborted).toBe(true)
  deliver?.(response(quote))
  await flushPromises()
  expect(wrapper.text()).not.toContain('20 点')
  expect(wrapper.text()).not.toContain('万相试用')
  expect((wrapper.get('textarea').element as HTMLTextAreaElement).value).toBe('')
  expect((wrapper.get('select').element as HTMLSelectElement).value).toBe('')
  wrapper.unmount()
})

it('keeps the original batch key through a delayed success and a rate-limited resend', async () => {
  const attempts: { key: string | null; body: BodyInit | null | undefined }[] = []
  const accepted = new Map<string, { batchId: string; requestId: string; totalCredits: number; items: never[] }>()
  let queries = 0
  const now = vi.spyOn(Date, 'now').mockReturnValue(10_000)
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    if (path.includes('/models?')) return response({ items: [demo] })
    if (path === '/api/batches/preview') return response(quote)
    if (path === '/api/batches') {
      const key = new Headers(init?.headers).get('Idempotency-Key')
      expect(sessionStorage.getItem('lingcanvas.batch.pending.v1')).toContain(key)
      attempts.push({ key, body: init?.body })
      if (attempts.length === 1) throw new Error('connection interrupted')
      return new Response(JSON.stringify({ code: 'GATEWAY_BUSY' }), { status: 429, headers: { 'Retry-After': '3' } })
    }
    if (path.includes('/by-request/')) {
      queries++
      const found = accepted.get(path.substring(path.lastIndexOf('/') + 1))
      return found ? response(found) : response({ code: 'BATCH_NOT_FOUND' }, 404)
    }
    return response({ items: [template] })
  })
  const { wrapper, router } = await workbench('A')
  const refresh = vi.spyOn(useCreditsStore(), 'refreshBalance')
  await wrapper.get('textarea').setValue('白瓷杯')
  for (const style of wrapper.findAll('input[type=checkbox]')) await style.setValue(true)
  await wrapper.get('select').setValue('301')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  await wrapper.get('.batch-confirm').trigger('click')
  expect(wrapper.get('[role=dialog]').text()).toContain('最多冻结 20 点，按成功张数结算')
  await wrapper.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(queries).toBe(1)
  const retry = wrapper.findAll('button').find(button => button.text() === '按原请求重发')
  expect(retry).toBeDefined()
  await retry!.trigger('click')
  await flushPromises()
  expect(attempts).toEqual([attempts[0], attempts[0]])
  expect(useBatchDraftStore().pending?.requestId).toBe(attempts[0].key)
  expect(wrapper.find('.batch-confirm').exists()).toBe(false)
  const check = wrapper.findAll('button').find(button => button.text() === '核对提交')!
  await check.trigger('click')
  expect(queries).toBe(1)
  const key = attempts[0].key!
  accepted.set(key, { batchId: '6801', requestId: key, totalCredits: 20, items: [] })
  now.mockReturnValue(13_001)
  await check.trigger('click')
  await flushPromises()
  expect(attempts).toHaveLength(2)
  expect(accepted.size).toBe(1)
  expect(refresh).toHaveBeenCalledTimes(1)
  expect(router.currentRoute.value.path).toBe('/batches/6801')
  expect(sessionStorage.getItem('lingcanvas.batch.pending.v1')).toBeNull()
  wrapper.unmount()
})

it('refreshes the shared balance only when batch settlement changes and after cancellation', async () => {
  const queuedItem = { index: 0, taskId: '811', style: 'warm', status: 'QUEUED', costCredits: 10 }
  const initial = {
    batchId: '6801', status: 'QUEUED', total: 1, pending: 1, succeeded: 0, failed: 0, cancelled: 0,
    totalCredits: 10, frozenCredits: 10, consumedCredits: 0, releasedCredits: 0, items: [queuedItem]
  }
  const cancelled = {
    ...initial, status: 'CANCELLED', pending: 0, cancelled: 1, frozenCredits: 0, releasedCredits: 10,
    items: [{ ...queuedItem, status: 'CANCELLED' }]
  }
  let balance = 90
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
    if (String(url).endsWith('/cancel')) { balance = 100; return response(cancelled) }
    if (String(url) === '/api/credits') return response({ available: balance, frozen: 100 - balance })
    return response(initial)
  })
  const page = await deliveryPage('/batches/6801')
  const credits = useCreditsStore()
  const refresh = vi.spyOn(credits, 'refreshBalance')
  const wrapper = mount(BatchDetailView, { global: page.global })
  await flushPromises()
  expect(credits.balance?.available).toBe(90)
  document.dispatchEvent(new Event('visibilitychange'))
  await flushPromises()
  expect(refresh).toHaveBeenCalledTimes(1)
  await wrapper.findAll('button').find(button => button.text() === '取消排队项')!.trigger('click')
  await wrapper.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(refresh).toHaveBeenCalledTimes(2)
  expect(credits.balance?.available).toBe(100)
  expect(wrapper.text()).toContain('已取消')
  wrapper.unmount()
})
