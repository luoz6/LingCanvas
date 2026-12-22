import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import CommunityConsent from '@/components/CommunityConsent.vue'
import { useAuthStore } from '@/stores/auth'
import ExploreView from '@/views/ExploreView.vue'
import WorkDetailView from '@/views/WorkDetailView.vue'
import ExplorePostView from '@/views/ExplorePostView.vue'
import RecipeEditor from '@/components/RecipeEditor.vue'
import { useCreationStore } from '@/stores/creation'
import { useUiStore } from '@/stores/ui'

const initial = {
  shareVersion: 3, revision: 0, listed: false, allowRemix: false, title: '', category: 'PRODUCT',
  tags: [], status: 'NONE', enabled: true, alias: '创作者 0123456789'
}
const recipe = { prompt: '窗边的白瓷杯', modelId: '301', width: 768, height: 768 }
function response(value: unknown) { return new Response(JSON.stringify(value),{status:200}) }
function setup() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  auth.session = { userId: 'owner', token: 'owner', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  const wrapper = mount(CommunityConsent,{
    props: { assetId: '901', shareVersion: 3, recipe },
    global: { plugins: [pinia], stubs: { Teleport: true, PrivateImage: true, RouterLink: true } }
  })
  return {wrapper,auth}
}
afterEach(() => { sessionStorage.clear(); vi.restoreAllMocks() })

it('requires a public-content preview and separate remix consent before applying', async () => {
  let body: Record<string,unknown> | undefined
  vi.spyOn(globalThis,'fetch').mockImplementation(async (_url,init) => {
    if (init?.method === 'PUT') {
      body = JSON.parse(String(init.body))
      return response({...initial,...body,postId:'700',status:'PENDING'})
    }
    return response(initial)
  })
  const {wrapper} = setup()
  await flushPromises()
  expect(wrapper.text()).not.toContain('撤回投稿')
  expect(wrapper.find('form').exists()).toBe(false)
  await wrapper.get('.community-consent .btn-primary').trigger('click')
  await wrapper.get('input[type=text]').setValue('白瓷杯')
  expect((wrapper.get('.remix input').element as HTMLInputElement).checked).toBe(false)
  await wrapper.get('.remix input').setValue(true)
  await wrapper.get('form').trigger('submit')
  expect(body).toBeUndefined()
  expect(wrapper.get('[role=dialog]').text()).toContain('窗边的白瓷杯')
  expect(wrapper.get('[role=dialog]').text()).toContain('本地插画模型')
  expect(wrapper.get('[role=dialog]').text()).toContain(initial.alias)
  await wrapper.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(body).toMatchObject({listed:true,allowRemix:true,title:'白瓷杯',revision:0,shareVersion:3})
  expect(body).not.toHaveProperty('prompt')
  expect(wrapper.text()).toContain('等待文案审核')
  wrapper.unmount()
})

it('permits withdrawal while the community flag is disabled', async () => {
  const live={...initial,postId:'700',revision:1,listed:true,allowRemix:true,title:'白瓷杯',status:'LIVE',enabled:false}
  let saved: unknown
  vi.spyOn(globalThis,'fetch').mockImplementation(async (_url,init) => {
    if (init?.method === 'PUT') {
      saved=JSON.parse(String(init.body))
      return response({...live,revision:2,listed:false,allowRemix:false,status:'HIDDEN'})
    }
    return response(live)
  })
  const {wrapper}=setup()
  await flushPromises()
  expect(wrapper.text()).not.toContain('编辑投稿')
  await wrapper.findAll('button').find(button => button.text() === '从社区撤下')!.trigger('click')
  await wrapper.get('[role=dialog] .btn-danger').trigger('click')
  await flushPromises()
  expect(saved).toEqual({shareVersion:3,revision:1,listed:false})
  expect(wrapper.text()).toContain('已撤回，原分享链接仍可使用')
  wrapper.unmount()
})

it.each([false, true])('publishes only after explicit confirmation and respects directPublish=%s', async (directPublish) => {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  auth.session = { userId: 'owner', token: 'owner', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/works/:assetId', name: 'work-detail', component: WorkDetailView },
    { path: '/s/:token', component: { template: '<div />' } },
    { path: '/explore/:postId', component: { template: '<div />' } },
    { path: '/create', component: { template: '<div />' } }
  ] })
  await router.push(directPublish ? '/works/901' : '/works/901?publish=1')
  const base = '/api/assets/901'
  const asset = { assetId: '901', visibility: 'PRIVATE', directPublish }
  const shareVersion = directPublish ? 0 : 3
  const post = { ...initial, listed: true, revision: 1, postId: '700', title: '窗边', status: 'PENDING' }
  let approved = false
  let submitted = false
  let withdrawn = false
  const calls: string[] = []
  const writes: unknown[] = []
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    calls.push(path)
    if (init?.body) writes.push(JSON.parse(String(init.body)))
    if (path === base + '/recipe') return response({ taskId: '11', recipe })
    if (path === base + '/sharing/withdraw') {
      withdrawn = true
      return response({ ...asset, auditStatus: 'APPROVED', version: 4 })
    }
    if (directPublish && submitted && path === base + '/sharing') return response({ ...asset, auditStatus: 'APPROVED',
      visibility: 'PUBLIC', version: 1, sharePath: '/api/shared-assets/abc' })
    if (path === base + '/sharing') return response(approved
      ? { ...asset, auditStatus: 'APPROVED', version: 2 } : { ...asset, auditStatus: directPublish ? 'PENDING' : 'UNREVIEWED', version: 0 })
    if (path === base + '/sharing/submit') return response({ ...asset, auditStatus: 'PENDING', version: 1 })
    if (path === base + '/sharing/publish') return response({ ...asset, auditStatus: 'APPROVED',
      visibility: 'PUBLIC', version: 3, sharePath: '/api/shared-assets/abc' })
    if (path === base + '/post') {
      if (withdrawn) return response({ ...initial, status: 'HIDDEN', shareVersion: 4 })
      if (init?.method === 'PUT') {
        submitted = true
        return response(directPublish ? { ...post, shareVersion: 1, status: 'LIVE', thumbnailStatus: 'PENDING' } : post)
      }
      return response(submitted ? { ...post, shareVersion: directPublish ? 1 : 3, status: 'LIVE', thumbnailStatus: 'READY' }
        : { ...initial, shareVersion })
    }
    return response([])
  })
  const wrapper = mount(WorkDetailView, { global: { plugins: [pinia, router], stubs: { Teleport: true, PrivateImage: true } } })
  const click = async (label: string) => {
    await wrapper.findAll('button').find(b => b.text() === label)!.trigger('click')
    await flushPromises()
  }
  await flushPromises()
  if (directPublish) {
    expect(wrapper.text()).not.toContain('审核')
    expect(wrapper.text()).toContain('仅自己可见')
    expect(wrapper.text()).not.toContain('目前仅通过链接分享')
    expect(wrapper.text()).toContain('生成链接')
    await click('发布作品')
    expect(wrapper.text()).not.toContain('生成链接')
  } else {
    expect(wrapper.find('.community-consent').exists()).toBe(false)
    await click('提交图片审核')
    expect(wrapper.text()).toContain('图片审核中')
    approved = true
    await click('刷新审核进度')
    expect(calls).not.toContain(base + '/post')
    await click('开启链接分享')
    expect(writes).toEqual([{ version: 0 }, { version: 2 }])
  }
  await wrapper.get('input[type=text]').setValue('窗边')
  await wrapper.get('form').trigger('submit')
  expect(wrapper.get('[role=dialog]').text()).not.toContain(recipe.prompt)
  expect(writes).toHaveLength(directPublish ? 0 : 2)
  await click(directPublish ? '确认发布' : '确认提交')
  expect(writes.at(-1)).toEqual({ title: '窗边', listed: true, allowRemix: false, category: 'PRODUCT', tags: [],
    shareVersion, revision: 0, publishNow: directPublish || undefined })
  if (directPublish) {
    expect(writes).toHaveLength(1)
    expect(wrapper.text()).toContain('复制链接')
    expect(wrapper.text()).not.toContain('审核')
  } else {
    expect(wrapper.text()).toContain('等待文案审核')
    await click('刷新状态')
  }
  expect(wrapper.get('.community-consent a').attributes('href')).toBe('/explore/700')
  if (directPublish) {
    await router.replace('/works/901?publish=1')
    await click('撤回全部分享')
    await click('保持公开')
    expect(withdrawn).toBe(false)
    await click('撤回全部分享')
    await click('确认撤回')
    expect(wrapper.text()).toContain('仅自己可见')
    expect(wrapper.text()).toContain('生成链接')
    expect(wrapper.find('form').exists()).toBe(false)
    expect(wrapper.find('.community-consent a').exists()).toBe(false)
  }
  wrapper.unmount()
})

it('allows a rejected post to be edited and keeps the draft private when preview is cancelled', async () => {
  const fetcher = vi.spyOn(globalThis, 'fetch').mockImplementation(async () => response({
    ...initial, status: 'REJECTED', listed: true, revision: 2, title: '原题', publicReason: '请修改标题'
  }))
  const { wrapper } = setup()
  await flushPromises()
  expect(wrapper.text()).toContain('请修改标题')
  await wrapper.findAll('button').find(button => button.text() === '修改并重提')!.trigger('click')
  expect((wrapper.get('input[type=text]').element as HTMLInputElement).value).toBe('原题')
  await wrapper.get('input[type=text]').setValue('新题')
  const tags = wrapper.findAll('.tags input')
  for (const tag of tags.slice(0, 3)) await tag.setValue(true)
  expect(tags[3].attributes('disabled')).toBeDefined()
  await wrapper.get('form').trigger('submit')
  expect(wrapper.get('[role=dialog]').text()).toContain('新题')
  await wrapper.get('[role=dialog] .btn-secondary').trigger('click')
  expect(wrapper.find('form').exists()).toBe(true)
  expect(fetcher.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  wrapper.unmount()
})

it('aborts a previous account configuration and never displays its delayed title', async () => {
  let deliver!: (response: Response) => void
  let signal: AbortSignal | undefined
  vi.spyOn(globalThis,'fetch').mockImplementation(async (_url,init) => {
    if (new Headers(init?.headers).get('token')==='owner') {
      signal=init?.signal ?? undefined
      return new Promise(resolve => {deliver=resolve})
    }
    return new Response(JSON.stringify({code:'POST_NOT_FOUND'}),{status:404})
  })
  const {wrapper,auth}=setup()
  await flushPromises()
  auth.session={...auth.session!,userId:'other',token:'other'}
  expect(signal?.aborted).toBe(true)
  deliver(response({...initial,title:'旧账号私有标题'}))
  await flushPromises()
  expect(wrapper.text()).not.toContain('旧账号私有标题')
  wrapper.unmount()
})

it('renders a page of twenty thumbnails, lazily loads later cards, and restores listing filters through the URL', async () => {
  const cards = Array.from({ length: 20 }, (_, index) => ({
    postId: String(index + 1), title: '公开作品 ' + (index + 1), alias: '创作者', category: 'PRODUCT',
    tags: ['warm'], thumbUrl: '/api/community/posts/' + (index + 1) + '/thumb?revision=1',
    width: 768, height: 768, revision: 1, likeCount: 2
  }))
  const pinia = createPinia()
  const auth = useAuthStore(pinia)
  auth.init()
  auth.session = { userId: 'owner', token: 'owner', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  const fetchListing = vi.spyOn(globalThis,'fetch').mockImplementation(async (url,init) => {
    if (String(url).includes('liked-ids')) return response(['1'])
    if (String(url).endsWith('/1/like') && init?.method === 'DELETE') return response({ liked: false, likeCount: 1 })
    return response({ items: String(url).includes('tag=warm') ? cards.slice(0,1) : cards, nextCursor: null })
  })
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/space', component: { template: '<div />' } },
    { path: '/create', component: { template: '<div />' } },
    { path: '/explore', name: 'explore', component: ExploreView },
    { path: '/explore/:postId', name: 'explore-post', component: { template: '<div />' } }
  ] })
  await router.push('/explore')
  const wrapper = mount(ExploreView,{ global: { plugins: [router,pinia] } })
  await flushPromises()
  const images = wrapper.findAll('img')
  expect(images).toHaveLength(20)
  expect(images.every(img => /\/thumb\?revision=1$/.test(img.attributes('src') ?? ''))).toBe(true)
  expect(images.filter(img => img.attributes('loading') === 'lazy')).toHaveLength(16)
  expect(fetchListing.mock.calls.filter(([url]) => String(url).includes('liked-ids'))).toHaveLength(1)
  expect(wrapper.get('.like').attributes('aria-pressed')).toBe('true')
  await wrapper.get('.like').trigger('click')
  await flushPromises()
  expect(wrapper.get('.like').attributes('aria-pressed')).toBe('false')
  expect(wrapper.get('.like').text()).toBe('1')
  await images[0].trigger('error')
  await wrapper.get('.thumbnail-error button').trigger('click')
  expect(wrapper.findAll('img')).toHaveLength(20)
  await wrapper.findAll('select')[1].setValue('warm')
  await flushPromises()
  expect(router.currentRoute.value.query.tag).toBe('warm')
  expect(fetchListing.mock.calls.map(([url]) => url)).toContain('/api/community/posts?tag=warm')
  expect(fetchListing.mock.calls.at(-1)?.[0]).toBe('/api/community/liked-ids?ids=1')
  expect(wrapper.findAll('img')).toHaveLength(1)
  wrapper.unmount()
})

it('requires sign-in for a remix and opens only an account-owned draft', async () => {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  const draft = { ...recipe, postId: '700', revision: 4 }
  const fetcher = vi.spyOn(globalThis,'fetch').mockImplementation(async (url) => {
    if (String(url).endsWith('/me')) return response({ liked: false, favorited: false })
    if (String(url).includes('/recipe?')) return response(draft)
    return response({ ...draft, width: 768, height: 768, title: '白瓷杯', tags: [],
      likeCount: 0, canRemix: true, thumbUrl: '/thumb', sharePath: '/api/shared-assets/token' })
  })
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/explore', name: 'explore', component: { template: '<div />' } },
    { path: '/explore/:postId', name: 'explore-post', component: ExplorePostView },
    { path: '/create', name: 'create', component: { template: '<div />' } },
    { path: '/s/:token', name: 'public-share', component: { template: '<div />' } }
  ] })
  await router.push('/explore/700')
  const wrapper = mount(ExplorePostView,{ global: { plugins: [pinia,router] } })
  await flushPromises()
  await wrapper.get('.post-actions .btn-primary').trigger('click')
  expect(useUiStore().loginModal.open).toBe(true)
  expect(fetcher.mock.calls.some(([url]) => String(url).includes('/recipe?'))).toBe(false)
  auth.session = { userId: 'reader', token: 'reader', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  await flushPromises()
  await wrapper.get('.post-actions .btn-primary').trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.fullPath).toBe('/create?remix=1')
  expect(useCreationStore().communityDraft).toEqual({ userId: 'reader', recipe: draft })
  expect(fetcher.mock.calls.some(([url,init]) => url === '/api/tasks' && init?.method === 'POST')).toBe(false)
  wrapper.unmount()
})

it('keeps the draft after a withdrawn source and submits independently only after another confirmation', async () => {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.init()
  auth.session = { userId: 'reader', token: 'reader', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  const bodies: Record<string, unknown>[] = []
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url,init) => {
    if (url === '/api/tasks' && init?.method === 'POST') {
      bodies.push(JSON.parse(String(init.body)))
      return bodies.length === 1
        ? new Response(JSON.stringify({code:'SOURCE_UNAVAILABLE'}),{status:409})
        : response({ taskId: '807', status: 'QUEUED', costCredits: 10 })
    }
    if (url === '/api/models/301/quote') return response({ modelId: '301', pricingVersion: 1, costCredits: 10 })
    if (url === '/api/models/302/quote') return new Response('{}',{status:404})
    return response([])
  })
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/create', component: { template: '<div />' } },
    { path: '/explore', component: { template: '<div />' } }
  ] })
  await router.push('/create?remix=1')
  const wrapper = mount(RecipeEditor,{ props: { communityRecipe: { ...recipe, postId: '700', revision: 4 } },
    global: { plugins: [pinia,router], stubs: { Teleport: true } } })
  await flushPromises()
  await wrapper.get('textarea').setValue('改为午后光线')
  await wrapper.get('.recipe-panel .btn-primary').trigger('click')
  await wrapper.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(bodies[0]).toMatchObject({ sourcePostId: '700', sourceRevision: 4, prompt: '改为午后光线' })
  expect(wrapper.text()).toContain('同款来源已更新或撤回')
  await wrapper.findAll('button').find(button => button.text() === '移除来源关联')!.trigger('click')
  await flushPromises()
  expect(bodies).toHaveLength(1)
  await wrapper.get('.recipe-panel .btn-primary').trigger('click')
  await wrapper.get('[role=dialog] .btn-primary').trigger('click')
  await flushPromises()
  expect(bodies[1]).not.toHaveProperty('sourcePostId')
  expect(bodies[1]).not.toHaveProperty('sourceRevision')
  expect(bodies[1]).toMatchObject({ prompt: '改为午后光线' })
  expect(router.currentRoute.value.fullPath).toBe('/create?task=807')
  wrapper.unmount()
})
