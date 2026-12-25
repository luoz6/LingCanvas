import { describe, expect, it, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import GenerationStageLoader from '@/components/GenerationStageLoader.vue'
import CreateView from '@/views/CreateView.vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import type { ApiTaskView } from '@/types/api'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' }
  })
}

const sampleTask = (status: ApiTaskView['status']): ApiTaskView => ({
  taskId: 'T9001',
  status,
  costCredits: 10,
  createdAt: new Date(Date.now() - 3500).toISOString(),
  assets: status === 'SUCCEEDED' ? [{ assetId: 'A9001', imageIndex: 0, mediaType: 'image/png' }] : [],
  subjectSummary: '红顶山间小屋'
})

describe('Canvas generation dynamics and post-generation edit studio', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.restoreAllMocks()
  })

  it('renders live stage progress ring, elapsed timer, and actions in GenerationStageLoader', async () => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', component: { template: '<div />' } },
        { path: '/library', component: { template: '<div />' } }
      ]
    })
    await router.push('/')
    await router.isReady()

    const queued = mount(GenerationStageLoader, {
      props: { task: sampleTask('QUEUED'), promptPreview: '一只白瓷杯放在暖调木桌上' },
      global: { plugins: [router] }
    })
    expect(queued.text()).toContain('排队中，已冻结 10 点算力')
    expect(queued.text()).toContain('取消排队')
    expect(queued.text()).toContain('已用时')
    await queued.get('button').trigger('click')
    expect(queued.emitted('cancel')).toHaveLength(1)
    queued.unmount()

    const running = mount(GenerationStageLoader, {
      props: { task: sampleTask('RUNNING'), promptPreview: '晨雾中的红顶山间小屋' },
      global: { plugins: [router] }
    })
    expect(running.text()).toContain('正在生成作品')
    expect(running.find('.scan-beam').exists()).toBe(true)
    expect(running.find('.ring-pct').text()).toMatch(/%$/)
    running.unmount()
  })

  it('shows post-generation dock on SUCCEEDED task, toggles brush mask & color grade, and submits derived variation with sourceTaskId', async () => {
    const submittedBodies: Array<Record<string, unknown>> = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url.includes('/api/models/301/quote')) {
        return jsonResponse({
          modelId: '301',
          modelName: '本地演示',
          costCredits: 10,
          pricingVersion: 7,
          width: 768,
          height: 768,
          maxPromptLength: 2000,
          mode: 'DEMO'
        })
      }
      if (url.includes('/api/models/301/capabilities')) {
        return jsonResponse({ modelId: '301', strategies: ['FIXED'], capabilityVersion: 'v1' })
      }
      if (url.includes('/api/tasks/T9001/recipe')) {
        return jsonResponse({ prompt: '晨雾中的红顶山间小屋', modelId: '301', width: 768, height: 768 })
      }
      if (url.endsWith('/api/tasks') && init?.method === 'POST') {
        submittedBodies.push(JSON.parse(String(init.body)))
        return jsonResponse({ requestId: 'REQ-1', taskId: 'T9002', status: 'QUEUED', costCredits: 10 }, 202)
      }
      if (url.endsWith('/api/tasks')) {
        return jsonResponse([sampleTask('SUCCEEDED')])
      }
      if (url.includes('/api/credits')) {
        return jsonResponse({ available: 100, frozen: 0, granted: 100, consumed: 0 })
      }
      if (url.includes('/api/assets/A9001')) {
        return new Response(new Uint8Array([137, 80, 78, 71]), {
          status: 200,
          headers: { 'Content-Type': 'image/png' }
        })
      }
      return jsonResponse({})
    })

    const pinia = createPinia()
    setActivePinia(pinia)
    const auth = useAuthStore()
    auth.session = {
      userId: 'U1',
      code: 'TEST_CHANNEL',
      token: 'test-jwt-token',
      mobile: '13800138000',
      maskedLabel: '138****8000'
    }
    auth.init()
    const catalog = useCatalogStore()
    catalog.applications = [
      {
        appId: '101',
        title: '灵感插画',
        description: '',
        cover: '/samples/styles/watercolor.webp',
        coverUrl: '/samples/styles/watercolor.webp',
        examplePrompt: '晨雾中的红顶山间小屋',
        placeholderPrompt: '描述画面主体与光影',
        guidanceHint: '',
        modelIds: ['301']
      }
    ]
    const credits = useCreditsStore()
    credits.balance = { available: 100, frozen: 0, granted: 100, consumed: 0 }

    const creation = useCreationStore()
    creation.selectedAppId = '101'
    creation.selectedModelId = '301'
    creation.tasks = [sampleTask('SUCCEEDED')]
    creation.activeTaskId = 'T9001'

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/create', component: CreateView },
        { path: '/works/:assetId', component: { template: '<div />' } },
        { path: '/library', component: { template: '<div />' } },
        { path: '/credits', component: { template: '<div />' } },
        { path: '/explore', component: { template: '<div />' } }
      ]
    })
    await router.push('/create?mode=single')
    await router.isReady()

    const wrapper = mount(CreateView, { global: { plugins: [pinia, router] } })
    await flushPromises()

    // Floating post-generation dock is visible
    expect(wrapper.find('.post-edit-dock').exists()).toBe(true)
    expect(wrapper.find('.post-edit-dock').text()).toContain('局部重绘')
    expect(wrapper.find('.post-edit-dock').text()).toContain('变体微调')
    expect(wrapper.find('.post-edit-dock').text()).toContain('调色精修')

    // Toggle brush mask overlay
    const dockButtons = wrapper.findAll('.dock-btn')
    await dockButtons[0].trigger('click')
    expect(wrapper.find('.mask-editor-layer').exists()).toBe(true)
    expect(wrapper.find('.mask-canvas').exists()).toBe(true)

    // Toggle color grading tray and apply a preset -> enables 前后对比 & 导出精修 PNG
    await dockButtons[2].trigger('click')
    expect(wrapper.find('.grade-sliders').exists()).toBe(true)
    const warmBtn = wrapper.findAll('.vary-chip').find((b) => b.text().includes('胶片暖调'))
    expect(warmBtn).toBeDefined()
    await warmBtn!.trigger('click')
    expect(wrapper.find('.post-edit-dock').text()).toContain('前后对比')
    expect(wrapper.find('.preview-footer').text()).toContain('导出精修 PNG')

    // Toggle variation tray and submit a derived variation -> sends sourceTaskId = 'T9001'
    await dockButtons[1].trigger('click')
    const varyBtn = wrapper.findAll('.vary-chip').find((b) => b.text().includes('电影级光影'))
    expect(varyBtn).toBeDefined()
    await varyBtn!.trigger('click')
    await flushPromises()

    expect(submittedBodies.length).toBe(1)
    expect(submittedBodies[0].sourceTaskId).toBe('T9001')
    expect(String(submittedBodies[0].prompt)).toContain('电影级体积光')

    wrapper.unmount()
  })
})
