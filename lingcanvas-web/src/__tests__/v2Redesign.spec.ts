import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useUiStore } from '@/stores/ui'
import { formatBatchDisplayTitle, formatTaskDisplayTitle } from '@/utils/format'
import BatchDetailView from '@/views/BatchDetailView.vue'
import BusinessShell from '@/components/BusinessShell.vue'
import CreditsView from '@/views/CreditsView.vue'
import LibraryView from '@/views/LibraryView.vue'
import LoginModal from '@/components/LoginModal.vue'
import PlazaView from '@/views/PlazaView.vue'
import TemplateWorkbench from '@/views/TemplateWorkbench.vue'
import WelcomeView from '@/views/WelcomeView.vue'
import { useBatchDraftStore } from '@/stores/batchDraft'

const session = { userId: '42', code: 'test', token: 'tok', mobile: '13800000042', maskedLabel: '138****0042' }
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status })

afterEach(() => {
  vi.restoreAllMocks()
  sessionStorage.clear()
})

describe('V2 Redesign Constraints & Acceptance Tests', () => {
  it('Constraint 1: formats readable batch and task titles with safe fallback when history fields are absent', () => {
    expect(
      formatBatchDisplayTitle({
        subjectSummary: '星海孤帆',
        templateTitle: '风景壁纸',
        createdAt: '2026-12-23T08:00:00Z'
      })
    ).toBe('星海孤帆')

    expect(
      formatBatchDisplayTitle({
        templateTitle: '风景壁纸',
        createdAt: '2026-12-23T08:00:00Z'
      })
    ).toContain('风景壁纸')

    expect(
      formatTaskDisplayTitle({
        subjectSummary: '星海孤帆',
        styleLabel: '青山晨雾',
        createdAt: '2026-12-23T08:00:00Z'
      })
    ).toBe('星海孤帆 · 青山晨雾')

    expect(
      formatTaskDisplayTitle({
        createdAt: '2026-12-23T08:00:00Z'
      })
    ).toContain('单图创作')
  })

  it('Constraint 2: coalesces concurrent refreshTasks calls and deduplicates tasks by taskId', async () => {
    setActivePinia(createPinia())
    const auth = useAuthStore()
    auth.init()
    auth.session = session
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      json([
        { taskId: '501', status: 'SUCCEEDED', costCredits: 10, createdAt: '2026-12-23T08:00:00Z', assets: [] },
        { taskId: '501', status: 'SUCCEEDED', costCredits: 10, createdAt: '2026-12-23T08:00:00Z', assets: [] },
        { taskId: '502', status: 'FAILED', costCredits: 10, createdAt: '2026-12-23T08:01:00Z', assets: [], reason: 'PROVIDER_FAILED' }
      ])
    )

    const creation = useCreationStore()
    await Promise.all([creation.refreshTasks(), creation.refreshTasks()])
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(creation.tasks.map((t) => t.taskId)).toEqual(['501', '502'])
  })

  it('Constraint 3: filters multi-session campaigns independently of API order and requires explicit choice when >1 active match', async () => {
    const start = Date.parse('2026-12-23T08:00:00Z')
    vi.spyOn(Date, 'now').mockReturnValue(start + 1000)

    const pkg = { packageId: '201', version: 2, priceFen: 990, credits: 100 }
    const upcoming = {
      campaignId: '900',
      packageId: '201',
      packageVersion: 2,
      credits: 100,
      priceFen: 590,
      available: 50,
      startAt: new Date(start + 60_000).toISOString(),
      endAt: new Date(start + 120_000).toISOString()
    }
    const oldVersion = {
      campaignId: '901',
      packageId: '201',
      packageVersion: 1,
      credits: 100,
      priceFen: 490,
      available: 50,
      startAt: new Date(start).toISOString(),
      endAt: new Date(start + 120_000).toISOString()
    }
    const activeA = {
      campaignId: '902',
      packageId: '201',
      packageVersion: 2,
      credits: 100,
      priceFen: 590,
      available: 12,
      startAt: new Date(start).toISOString(),
      endAt: new Date(start + 120_000).toISOString()
    }
    const activeB = {
      campaignId: '903',
      packageId: '201',
      packageVersion: 2,
      credits: 100,
      priceFen: 690,
      available: 20,
      startAt: new Date(start).toISOString(),
      endAt: new Date(start + 180_000).toISOString()
    }

    // Check order-independence across permutations
    const piniaA = createPinia()
    const catA = useCatalogStore(piniaA)
    catA.packages = [{ ...pkg, title: '轻享体验包', subtitle: '测试' }]
    catA.rawCampaigns = [upcoming, oldVersion, activeB, activeA]
    catA.refreshClock()

    const piniaB = createPinia()
    const catB = useCatalogStore(piniaB)
    catB.packages = [{ ...pkg, title: '轻享体验包', subtitle: '测试' }]
    catB.rawCampaigns = [activeA, activeB, oldVersion, upcoming]
    catB.refreshClock()

    expect(catA.eligibleCampaignsFor('201').map((c) => c.campaignId)).toEqual(['902', '903'])
    expect(catB.eligibleCampaignsFor('201').map((c) => c.campaignId)).toEqual(['902', '903'])

    // Verify CreditsView lists multiple matching campaigns explicitly instead of silently auto-selecting
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url).startsWith('/api/campaigns')) return json([upcoming, oldVersion, activeB, activeA])
      if (url === '/api/packages') return json([pkg])
      return json({ available: 350, frozen: 20, consumed: 30, granted: 400 })
    })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/credits', name: 'credits', component: CreditsView },
        { path: '/credits/orders', name: 'purchase-history', component: { template: '<div />' } },
        { path: '/purchases/:id', component: { template: '<div />' } }
      ]
    })
    await router.push('/credits')
    useAuthStore(piniaA).init()
    const wrapper = mount(CreditsView, {
      global: { plugins: [piniaA, router], stubs: { Teleport: true } }
    })
    await flushPromises()
    expect(wrapper.find('.multi-campaign-picker').exists()).toBe(true)
    expect(wrapper.get('.receipt-body .btn-primary').text()).toContain('请先选择活动场次')
    expect(wrapper.get('.receipt-body .btn-primary').attributes('disabled')).toBeDefined()
    await wrapper.findAll('.campaign-choice-btn')[0].trigger('click')
    expect(wrapper.get('.receipt-body .btn-primary').text()).toContain('确认抢购')
    expect(wrapper.get('.receipt-body .btn-primary').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('Constraint 4 & Acceptance Data: shows slider only for >=2 delivered works and handles all-failed with refund + requote', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.init()
    auth.session = session
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/batches/:batchId', name: 'batch-detail', component: BatchDetailView },
        { path: '/works/:assetId', name: 'work-detail', component: { template: '<div />' } },
        { path: '/:pathMatch(.*)*', component: { template: '<div />' } }
      ]
    })

    // All-failed batch
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url) === '/api/credits') return json({ available: 400, frozen: 0, consumed: 0, granted: 400 })
      return json({
        batchId: '9001',
        createdAt: '2026-12-23T08:00:00Z',
        status: 'FAILED',
        total: 1,
        succeeded: 0,
        failed: 1,
        cancelled: 0,
        pending: 0,
        totalCredits: 10,
        frozenCredits: 0,
        consumedCredits: 0,
        releasedCredits: 10,
        subjectSummary: '星海孤帆',
        templateTitle: '风景壁纸',
        items: [{ index: 0, taskId: '701', style: 'mist', styleLabel: '青山晨雾', status: 'FAILED', costCredits: 10, reason: 'PROVIDER_FAILED' }]
      })
    })
    await router.push('/batches/9001')
    const failedWrapper = mount(BatchDetailView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true, PrivateImage: true } }
    })
    await flushPromises()
    expect(failedWrapper.text()).toContain('本批次暂未交付作品')
    expect(failedWrapper.text()).toContain('已返还 10 点')
    expect(failedWrapper.text()).toContain('重新报价 · 青山晨雾')
    expect(failedWrapper.find('.mode-tabs').exists()).toBe(false)
    failedWrapper.unmount()

    // Partial-success 6-image batch (3 delivered, 1 failed, 2 pending -> frozen 20, consumed 30, released 10)
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url) === '/api/credits') return json({ available: 350, frozen: 20, consumed: 30, granted: 400 })
      return json({
        batchId: '9002',
        createdAt: '2026-12-23T08:00:00Z',
        status: 'RUNNING',
        total: 6,
        succeeded: 3,
        failed: 1,
        cancelled: 0,
        pending: 2,
        totalCredits: 60,
        frozenCredits: 20,
        consumedCredits: 30,
        releasedCredits: 10,
        subjectSummary: '星海孤帆',
        templateTitle: '风景壁纸',
        items: [
          { index: 0, taskId: '801', style: 'galaxy', styleLabel: '梦幻星河', status: 'SUCCEEDED', costCredits: 10, assetId: 'a1' },
          { index: 1, taskId: '802', style: 'aurora', styleLabel: '极光之境', status: 'SUCCEEDED', costCredits: 10, assetId: 'a2' },
          { index: 2, taskId: '803', style: 'sunny', styleLabel: '晴空治愈', status: 'SUCCEEDED', costCredits: 10, assetId: 'a3' },
          { index: 3, taskId: '804', style: 'cyber', styleLabel: '赛博都市', status: 'RUNNING', costCredits: 10 },
          { index: 4, taskId: '805', style: 'snow', styleLabel: '雪山晴光', status: 'QUEUED', costCredits: 10 },
          { index: 5, taskId: '806', style: 'mist', styleLabel: '青山晨雾', status: 'FAILED', costCredits: 10, reason: 'PROVIDER_FAILED' }
        ]
      })
    })
    await router.push('/batches/9002')
    const partialWrapper = mount(BatchDetailView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true, PrivateImage: true } }
    })
    await flushPromises()
    expect(partialWrapper.text()).toContain('4 / 6 已结束')
    expect(partialWrapper.text()).toContain('3 张已交付')
    expect(partialWrapper.find('.mode-tabs').exists()).toBe(true)
    await partialWrapper.findAll('.mode-tabs button')[1].trigger('click')
    expect(partialWrapper.find('input.split-range[type="range"]').exists()).toBe(true)
    partialWrapper.unmount()
  })

  it('Task Center separates CANCELLED from attention, sorts failed first, and toggles Kanban', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.init()
    auth.session = session
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url).startsWith('/api/batches')) return json({ items: [], nextCursor: null })
      return json([
        { taskId: '1', status: 'RUNNING', costCredits: 10, createdAt: '2026-12-23T08:00:00Z', assets: [], subjectSummary: '星海孤帆', styleLabel: '赛博都市' },
        { taskId: '2', status: 'FAILED', costCredits: 10, createdAt: '2026-12-23T08:01:00Z', assets: [], subjectSummary: '星海孤帆', styleLabel: '青山晨雾', reason: 'PROVIDER_FAILED' },
        { taskId: '3', status: 'SUCCEEDED', costCredits: 10, createdAt: '2026-12-23T08:02:00Z', assets: [{ assetId: '91', imageIndex: 0, mediaType: 'image/png' }], subjectSummary: '星海孤帆', styleLabel: '梦幻星河' },
        { taskId: '4', status: 'CANCELLED', costCredits: 10, createdAt: '2026-12-23T08:03:00Z', assets: [], subjectSummary: '星海孤帆', styleLabel: '雪山晴光' }
      ])
    })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/library', name: 'library', component: LibraryView },
        { path: '/create', name: 'create', component: { template: '<div />' } },
        { path: '/:pathMatch(.*)*', component: { template: '<div />' } }
      ]
    })
    await router.push('/library')
    const wrapper = mount(LibraryView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true, PrivateImage: true } }
    })
    await flushPromises()

    // Default V2 list view: failed sorted first, CANCELLED separated into its own filter pill
    const rows = wrapper.findAll('.taskline')
    expect(rows).toHaveLength(4)
    expect(rows[0].text()).toContain('星海孤帆 · 青山晨雾')
    expect(wrapper.findAll('.filter-pills button')).toHaveLength(5)
    expect(wrapper.findAll('.filter-pills button')[2].text()).toContain('需关注 1')
    expect(wrapper.findAll('.filter-pills button')[4].text()).toContain('已取消 1')

    // Filter to 需关注 -> only FAILED task (never CANCELLED)
    await wrapper.findAll('.filter-pills button')[2].trigger('click')
    expect(wrapper.findAll('.taskline')).toHaveLength(1)
    expect(wrapper.text()).toContain('星海孤帆 · 青山晨雾')
    expect(wrapper.text()).toContain('重新报价')
    expect(wrapper.text()).not.toContain('雪山晴光')

    // Switch to Kanban board view -> shows 3 lanes on "全部" and 1 lane when filtered
    await wrapper.findAll('.filter-pills button')[0].trigger('click')
    await wrapper.findAll('.view-switcher button')[2].trigger('click')
    expect(wrapper.findAll('.kanban-lane')).toHaveLength(3)
    await wrapper.findAll('.filter-pills button')[2].trigger('click')
    expect(wrapper.findAll('.kanban-lane')).toHaveLength(1)
    wrapper.unmount()
  })

  it('Welcome page isolates product showcase from app rail/balance chrome and switches magnolia styles', async () => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', name: 'welcome', component: WelcomeView },
        { path: '/plaza', name: 'plaza', component: { template: '<div />' } }
      ]
    })
    await router.push('/')
    const wrapper = mount(WelcomeView, { global: { plugins: [router], stubs: { Teleport: true } } })
    expect(wrapper.find('.studio-rail').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('可用算力')
    expect(wrapper.find('a[href="/plaza"]').exists()).toBe(true)
    await wrapper.findAll('.flips button')[1].trigger('click')
    expect(wrapper.get('.sign').text()).toContain('02')
    await wrapper.get('.inklink').trigger('click')
    expect(wrapper.find('input.bloom-range[type="range"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('Plaza V2 preserves user prompt on topic switch, maps live template IDs, supports undo, and never truncates over-80 drafts', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url).includes('/api/templates')) {
        return json({
          items: [
            {
              templateId: '1001',
              appId: '102',
              version: 2,
              title: '商品场景',
              cover: '/samples/styles/daylight.webp',
              fields: [{ key: 'subject', label: '主体', required: true, maxLength: 80 }],
              styles: [{ key: 'daylight', label: '自然侧光', description: '柔光', image: '/samples/styles/daylight.webp' }],
              recommended: ['daylight'],
              example: { description: '白瓷杯', fields: { subject: '白瓷杯' }, source: 'STYLE_REFERENCE' },
              modelIds: ['301']
            },
            {
              templateId: '1004',
              appId: '101',
              version: 1,
              title: '风景壁纸',
              cover: '/samples/styles/galaxy.webp',
              fields: [{ key: 'subject', label: '主体', required: true, maxLength: 80 }],
              styles: [{ key: 'sunny', label: '晴空治愈', description: '晴空', image: '/samples/styles/sunny.webp' }],
              recommended: ['sunny'],
              example: { description: '孤帆', fields: { subject: '孤帆' }, source: 'STYLE_REFERENCE' },
              modelIds: ['301']
            }
          ]
        })
      }
      return json({ items: [] })
    })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/plaza', name: 'plaza', component: PlazaView },
        { path: '/create', name: 'create', component: { template: '<div />' } },
        { path: '/:pathMatch(.*)*', component: { template: '<div />' } }
      ]
    })
    await router.push('/plaza')
    const wrapper = mount(PlazaView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true, InspirationGallery: true, TemplateGallery: true } }
    })
    await flushPromises()

    // User types custom text -> switching topic to 风景壁纸 must NOT overwrite draft
    const input = wrapper.get('#plaza-prompt')
    await input.setValue('我自己的原创构图')
    const landscapeBtn = wrapper.findAll('.topic-pill').find((b) => b.text().trim() === '风景壁纸')!
    await landscapeBtn.trigger('click')
    expect((input.element as HTMLTextAreaElement).value).toBe('我自己的原创构图')

    // Fill example + undo restores original user text
    await wrapper.get('.idea-btn').trigger('click')
    expect((input.element as HTMLTextAreaElement).value).toContain('湖面')
    await wrapper.get('.hint-link').trigger('click')
    expect((input.element as HTMLTextAreaElement).value).toBe('我自己的原创构图')

    // Submit -> routes to exact live templateId 1004 WITHOUT putting draft text in URL query!
    await wrapper.get('form.composer-entry').trigger('submit')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/create')
    expect(router.currentRoute.value.query.templateId).toBe('1004')
    expect(router.currentRoute.value.query.draft).toBeUndefined()
    expect(useBatchDraftStore().composerHandoff?.text).toBe('我自己的原创构图')
    wrapper.unmount()

    // TemplateWorkbench receives >80 char handoff and NEVER silently truncates it
    const longText = '一'.repeat(95)
    useBatchDraftStore().setComposerHandoff({ templateId: '1004', text: longText }, '')
    const wb = mount(TemplateWorkbench, {
      props: { templateId: '1004' },
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    await flushPromises()
    expect((wb.get('textarea').element as HTMLTextAreaElement).value).toBe(longText)
    expect(wb.text()).toContain('原文已保留')
    wb.unmount()
  })

  it('CreditsView unifies package price with live campaign and blocks silent fallback when campaign expires', async () => {
    const start = Date.parse('2026-12-23T08:00:00Z')
    const nowSpy = vi.spyOn(Date, 'now').mockReturnValue(start + 1000)
    const pkg = { packageId: '201', version: 1, priceFen: 990, credits: 100 }
    const sale = {
      campaignId: '905',
      packageId: '201',
      packageVersion: 1,
      credits: 100,
      priceFen: 590,
      available: 10,
      startAt: new Date(start).toISOString(),
      endAt: new Date(start + 60_000).toISOString()
    }
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (url) => {
      if (String(url).startsWith('/api/campaigns')) return json([sale])
      if (url === '/api/packages') return json([pkg])
      return json({ available: 350, frozen: 20, consumed: 30, granted: 400 })
    })
    const pinia = createPinia()
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/credits', name: 'credits', component: CreditsView },
        { path: '/credits/orders', name: 'purchase-history', component: { template: '<div />' } },
        { path: '/purchases/:id', component: { template: '<div />' } }
      ]
    })
    await router.push('/credits')
    useAuthStore(pinia).init()
    const wrapper = mount(CreditsView, {
      global: { plugins: [pinia, router], stubs: { Teleport: true } }
    })
    try {
      await flushPromises()
      const card = wrapper.get('.package-card')
      expect(card.text()).toContain('¥5.90')
      expect(card.text()).toContain('¥9.90')
      expect(card.text()).not.toContain('原价买')
      expect(wrapper.get('.receipt-body .btn-primary').text()).toContain('确认抢购')

      // Campaign expires while user is viewing -> MUST NOT silently fall back to regular ¥9.90!
      nowSpy.mockReturnValue(start + 65_000)
      useCatalogStore(pinia).refreshClock()
      await flushPromises()
      expect(wrapper.find('.offer-lock-notice').exists()).toBe(true)
      expect(wrapper.get('.receipt-body .btn-primary').attributes('disabled')).toBeDefined()
      expect(wrapper.get('.receipt-body .btn-primary').text()).toContain('请先确认价格方式')

      // Explicit user click switches cleanly to regular price
      await wrapper.get('.offer-lock-notice button').trigger('click')
      await flushPromises()
      expect(wrapper.get('.receipt-body .btn-primary').attributes('disabled')).toBeUndefined()
      expect(wrapper.get('.receipt-body .btn-primary').text()).toContain('确认购买')
    } finally {
      wrapper.unmount()
    }
  })

  it('uiStore.pushToast deduplicates identical messages and refreshes their dismiss timer', () => {
    vi.useFakeTimers()
    try {
      const pinia = createPinia()
      setActivePinia(pinia)
      const ui = useUiStore()

      ui.pushToast('只读预览不支持登录，请在完整服务中体验。', 'neutral')
      expect(ui.toasts).toHaveLength(1)
      const firstId = ui.toasts[0].id

      vi.advanceTimersByTime(2500)
      ui.pushToast('只读预览不支持登录，请在完整服务中体验。', 'warning')
      expect(ui.toasts).toHaveLength(1)
      expect(ui.toasts[0].id).toBe(firstId)
      expect(ui.toasts[0].tone).toBe('warning')

      // Original 3200ms deadline passed (2500 + 1000 = 3500ms), but refreshed timer keeps toast alive
      vi.advanceTimersByTime(1000)
      expect(ui.toasts).toHaveLength(1)

      // Different message still stacks independently
      ui.pushToast('另一条提示', 'success')
      expect(ui.toasts).toHaveLength(2)

      // Refreshed timer expires at 2500 + 3200 = 5700ms (2200ms after the 3500ms mark)
      vi.advanceTimersByTime(2200)
      expect(ui.toasts).toHaveLength(1)
      expect(ui.toasts[0].message).toBe('另一条提示')

      vi.advanceTimersByTime(1000)
      expect(ui.toasts).toHaveLength(0)
    } finally {
      vi.useRealTimers()
    }
  })

  it('LoginModal only accepts email login with no mobile phone prompts', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const ui = useUiStore()
    const auth = useAuthStore()
    ui.openLoginModal()

    const wrapper = mount(LoginModal, { global: { plugins: [pinia], stubs: { Teleport: true } } })
    try {
      expect(wrapper.text()).toContain('邮箱登录')
      expect(wrapper.text()).toContain('电子邮箱')
      expect(wrapper.text()).not.toContain('手机号')
      expect(wrapper.get('#login-account').attributes('type')).toBe('email')

      const reject = await auth.loginWithAccount({ account: '13800138000', password: 'password123' })
      expect(reject.ok).toBe(false)
      expect(reject.error).toContain('电子邮箱')
    } finally {
      wrapper.unmount()
    }
  })

  it('BusinessShell opens login modal in-place without hijacking the route, and routes to /plaza when signing in from WelcomeView', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async () => json([]))
    const pinia = createPinia()
    setActivePinia(pinia)
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', name: 'welcome', component: WelcomeView, meta: { hideShell: true } },
        { path: '/plaza', name: 'plaza', component: { template: '<main>plaza</main>' } },
        { path: '/create', name: 'create', component: { template: '<div />' } },
        { path: '/templates', name: 'templates', component: { template: '<div />' } },
        { path: '/explore', name: 'explore', component: { template: '<div />' } },
        { path: '/library', name: 'library', component: { template: '<div />' } },
        { path: '/credits', name: 'credits', component: { template: '<div />' } },
        { path: '/space', name: 'space', component: { template: '<div />' } },
        { path: '/messages', name: 'inbox', component: { template: '<div />' } }
      ]
    })
    await router.push('/plaza')
    await router.isReady()

    const wrapper = mount(BusinessShell, { global: { plugins: [pinia, router], stubs: { Teleport: true } } })
    try {
      const ui = useUiStore()
      const auth = useAuthStore()
      ui.openLoginModal()
      await flushPromises()

      // Stays on /plaza in-place; closing does not strand the user on /
      expect(router.currentRoute.value.path).toBe('/plaza')
      expect(ui.loginModal.open).toBe(true)
      expect(wrapper.find('[role="dialog"]').exists()).toBe(true)
      ui.closeLoginModal()
      await flushPromises()
      expect(router.currentRoute.value.path).toBe('/plaza')

      // Opening login from WelcomeView (/) redirects to /plaza after sign-in
      await router.push('/')
      await flushPromises()
      ui.openLoginModal('登录', undefined, { keepRoute: true, returnTo: '/plaza' })
      await flushPromises()
      auth.session = session
      ui.completeLoginModal()
      await flushPromises()

      expect(router.currentRoute.value.path).toBe('/plaza')
      expect(ui.loginModal.open).toBe(false)
    } finally {
      wrapper.unmount()
    }
  })
})
