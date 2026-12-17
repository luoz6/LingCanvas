import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
import { router as appRouter } from '@/router'
import { useCreationStore } from '@/stores/creation'
import { references } from '@/inspiration'
import { useReferenceFavorites } from '@/stores/referenceFavorites'
import FavoritesView from '@/views/FavoritesView.vue'
import SpaceView from '@/views/SpaceView.vue'
import { useAuthStore } from '@/stores/auth'
import { useReferenceLikes } from '@/stores/referenceLikes'
import ExploreView from '@/views/ExploreView.vue'

afterEach(() => { vi.unstubAllGlobals(); localStorage.clear(); vi.restoreAllMocks() })

async function openGallery() {
  const request = vi.spyOn(globalThis, 'fetch').mockImplementation(async url =>
    new Response(JSON.stringify(url === '/api/community/references' ? [] : { items: [], nextCursor: null })))
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/explore', name: 'explore', component: ExploreView },
      { path: '/space', component: SpaceView },
      { path: '/favorites', component: FavoritesView },
      { path: '/create', component: { template: '<main />' } }
    ]
  })
  await router.push('/explore?tab=inspiration')
  const pinia = createPinia()
  const wrapper = mount(ExploreView, { global: { plugins: [pinia, router] } })
  await flushPromises()
  return { wrapper, router, request, pinia, creation: useCreationStore(pinia) }
}

it('keeps reference images independent of community results and requests', async () => {
  const { wrapper, request, router } = await openGallery()
  expect(new Set(references.map(item => item.id)).size).toBe(48)
  expect(wrapper.findAll('.work')).toHaveLength(48)
  expect(request.mock.calls.every(([url]) => url === '/api/community/references')).toBe(true)
  await router.push('/explore')
  await flushPromises()
  expect(request.mock.calls.filter(([url]) => String(url).includes('/posts'))).toHaveLength(1)
  expect(wrapper.text()).toContain('还没有公开作品')
  expect(wrapper.findAll('.gallery-card')).toHaveLength(0)
  expect(wrapper.findAll('.work')).toHaveLength(48)
  wrapper.unmount()
})

it('filters products and opens a matching editable draft without submitting a task', async () => {
  const { wrapper, creation, router, request } = await openGallery()
  const product = references.find(item => item.category === '商品')!
  await wrapper.findAll('.categories button').find(btn => btn.text() === '商品')!.trigger('click')
  expect(wrapper.findAll('.work')).toHaveLength(references.filter(item => item.category === '商品').length)
  await wrapper.get('.work').trigger('click')
  await wrapper.get('dialog .btn-primary').trigger('click')
  await flushPromises()
  expect(creation.promptDraft).toBe(product.prompt)
  expect(creation.referenceId).toBe(product.id)
  expect(creation.selectedAppId).toBe('102')
  expect(router.currentRoute.value.fullPath).toBe('/create')
  expect(request.mock.calls.every(([url]) => url === '/api/community/references')).toBe(true)
  wrapper.unmount()
})

it('requires confirmation before replacing a draft and lets the user keep it', async () => {
  const { wrapper, creation, router } = await openGallery()
  creation.promptDraft = '留住我写的这句话'
  await wrapper.get('.work').trigger('click')
  await wrapper.get('dialog .btn-primary').trigger('click')
  expect(wrapper.get('[role="alert"]').text()).toContain('已有草稿')
  await wrapper.get('dialog .btn-secondary').trigger('click')
  expect(creation.promptDraft).toBe('留住我写的这句话')
  expect(router.currentRoute.value.path).toBe('/explore')
  await wrapper.get('.work').trigger('click')
  await wrapper.get('dialog .btn-primary').trigger('click')
  await wrapper.get('dialog .btn-primary').trigger('click')
  await flushPromises()
  expect(creation.promptDraft).toBe(references[0].prompt)
  expect(creation.selectedAppId).toBe('101')
  wrapper.unmount()
})

it('retires all demo routes while retaining the creative workspace and community', () => {
  expect(appRouter.getRoutes().some(route => route.path.startsWith('/demo'))).toBe(false)
  expect(appRouter.resolve('/create').name).toBe('create')
  expect(appRouter.resolve('/explore').name).toBe('explore')
})

it('shows saved references on a fresh visit without login and synchronizes card and detail controls', async () => {
  const { wrapper, request, router } = await openGallery()
  await wrapper.get('.bookmark').trigger('click')
  expect(wrapper.get('.bookmark').attributes('aria-pressed')).toBe('true')
  expect(wrapper.find('dialog[open]').exists()).toBe(false)
  await wrapper.get('.work').trigger('click')
  expect(wrapper.get('.save-detail').text()).toContain('取消收藏')
  await wrapper.get('.save-detail').trigger('click')
  expect(wrapper.get('.bookmark').attributes('aria-pressed')).toBe('false')
  await wrapper.get('.save-detail').trigger('click')
  wrapper.unmount()
  await router.push('/favorites')
  const page = mount(FavoritesView, { global: { plugins: [createPinia(), router] } })
  expect(page.findAll('.work')).toHaveLength(1)
  expect(page.text()).toContain(references[0].title)
  await page.get('.bookmark').trigger('click')
  expect(page.findAll('.work')).toHaveLength(0)
  expect(useReferenceFavorites(createPinia()).items).toHaveLength(0)
  expect(request.mock.calls.every(([url]) => url === '/api/community/references')).toBe(true)
  page.unmount()
})

it('keeps the last saved state if local storage rejects changes', () => {
  const saved = useReferenceFavorites(createPinia())
  saved.toggle(references[0].id)
  vi.stubGlobal('localStorage', {
    getItem: localStorage.getItem.bind(localStorage),
    setItem() { throw new Error('storage blocked') }
  })
  saved.toggle(references[0].id)
  expect(saved.items).toHaveLength(1)
  expect(saved.error).toContain('无法更新')
})

it('keeps hot selected when ranking falls back and retries the hot endpoint', async () => {
  const { wrapper, request, router } = await openGallery()
  request.mockResolvedValueOnce(new Response(JSON.stringify({ items: [], sort: 'new', fallback: 'RANK_UNAVAILABLE' })))
  await wrapper.findAll('.tabs button')[1].trigger('click')
  await flushPromises()
  expect(router.currentRoute.value.query.sort).toBe('hot')
  expect(wrapper.findAll('.tabs button')[1].attributes('aria-pressed')).toBe('true')
  expect(wrapper.text()).toContain('热门榜暂时不可用')
  request.mockResolvedValueOnce(new Response(JSON.stringify({ items: [], sort: 'hot' })))
  await wrapper.get('.notice-banner button').trigger('click')
  await flushPromises()
  expect(request.mock.calls.map(args => args[0]).filter(url => String(url).includes('/posts'))).toEqual(Array(2).fill('/api/community/posts?sort=hot'))
  expect(wrapper.text()).toContain('图库人气榜')
  expect(wrapper.text()).not.toContain('热门榜暂时不可用')
  expect(wrapper.findAll('.gallery-card')).toHaveLength(0)
  expect(wrapper.findAll('.work')).toHaveLength(48)
  wrapper.unmount()
})

it('keeps likes separate from bookmarks and ranks by count within a category', async () => {
  const { wrapper, router, request } = await openGallery()
  const chosen = references.find(item => item.id === 'aurora')!
  await wrapper.get('[aria-label="点赞，极光森林，0 赞"]').trigger('click')
  expect(wrapper.find('dialog[open]').exists()).toBe(false)
  expect(wrapper.get('[aria-label="收藏，极光森林"]').attributes('aria-pressed')).toBe('false')
  request.mockResolvedValueOnce(new Response(JSON.stringify({ items: [], sort: 'hot' })))
  request.mockResolvedValueOnce(new Response(JSON.stringify([{ id: 'audio', likeCount: 3, liked: false }])))
  await router.push('/explore?sort=hot')
  await flushPromises()
  expect(wrapper.get('.work').text()).toBe('柠檬节拍')
  await wrapper.findAll('.categories button').find(btn => btn.text() === chosen.category)!.trigger('click')
  expect(wrapper.get('.work').text()).toBe(chosen.title)
  wrapper.unmount()
  await router.push('/space?tab=likes')
  const space = mount(SpaceView, { global: { plugins: [createPinia(),router] } })
  await flushPromises()
  expect(space.findAll('.work')).toHaveLength(1)
  expect(space.get('.like').attributes('aria-pressed')).toBe('true')
  await space.get('.like').trigger('click')
  expect(space.findAll('.work')).toHaveLength(0)
  space.unmount()
})

it('isolates account reactions from guest likes and retains counts after failed updates', async () => {
  const { wrapper, request, pinia } = await openGallery()
  const auth = useAuthStore(pinia)
  auth.init()
  const store = useReferenceLikes(pinia)
  await store.toggle('boat')
  request.mockResolvedValueOnce(new Response(JSON.stringify([{ id: 'audio', likeCount: 7, liked: true }])))
  auth.session = { userId: 'owner', token: 'owner', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  await flushPromises()
  expect(store.has('boat')).toBe(false)
  expect(store.has('audio')).toBe(true)
  request.mockResolvedValueOnce(new Response('{}',{ status: 503 }))
  await store.toggle('audio')
  expect(store.count('audio')).toBe(7)
  expect(store.has('audio')).toBe(true)
  request.mockResolvedValueOnce(new Response(JSON.stringify({ likeCount: 6, liked: false })))
  await store.toggle('audio')
  expect(request.mock.calls.at(-1)?.[1]?.method).toBe('DELETE')
  expect(store.count('audio')).toBe(6)
  auth.session = null
  await flushPromises()
  expect(store.has('boat')).toBe(true)
  expect(store.count('audio')).toBe(0)
  wrapper.unmount()
})

it('loads only the signed-in user’s liked community cards and removes an unliked post', async () => {
  const pinia = createPinia()
  const auth = useAuthStore(pinia)
  auth.init()
  auth.session = { userId: 'owner', token: 'owner', code: 'test', mobile: '13800138000', maskedLabel: '138****8000' }
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/space', component: SpaceView },
    { path: '/explore', component: ExploreView },
    { path: '/explore/:postId', name: 'explore-post', component: { template: '<div />' } }
  ] })
  const fetcher = vi.spyOn(globalThis,'fetch').mockImplementation(async url => {
    if (url === '/api/community/likes') return new Response(JSON.stringify({
      items: [{ postId: '999', alias: '作者', title: '云端花园', width: 768, height: 768, thumbUrl: '/thumb', likeCount: 1 }]
    }))
    if (url === '/api/community/posts/999/like') return new Response(JSON.stringify({ liked: false, likeCount: 0 }))
    return new Response('[]')
  })
  await router.push('/space?tab=likes')
  const space = mount(SpaceView, { global: { plugins: [pinia, router] } })
  await flushPromises()
  expect(space.get('.gallery-card').text()).toContain('云端花园')
  await space.get('.gallery-card .like').trigger('click')
  await flushPromises()
  expect(fetcher.mock.calls.at(-1)?.[1]?.method).toBe('DELETE')
  expect(space.find('.gallery-card').exists()).toBe(false)
  auth.session = null
  await flushPromises()
  expect(space.text()).not.toContain('喜欢的社区作品')
  space.unmount()
})
