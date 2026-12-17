import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
import { router as appRouter } from '@/router'
import { useCreationStore } from '@/stores/creation'
import { references } from '@/inspiration'
import { useReferenceFavorites } from '@/stores/referenceFavorites'
import FavoritesView from '@/views/FavoritesView.vue'
import ExploreView from '@/views/ExploreView.vue'

afterEach(() => { localStorage.clear(); vi.restoreAllMocks() })

async function openGallery() {
  const request = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
    new Response(JSON.stringify({ items: [], nextCursor: null })))
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/explore', name: 'explore', component: ExploreView },
      { path: '/favorites', component: FavoritesView },
      { path: '/create', component: { template: '<main />' } }
    ]
  })
  await router.push('/explore?tab=inspiration')
  const pinia = createPinia()
  const wrapper = mount(ExploreView, { global: { plugins: [pinia, router] } })
  await flushPromises()
  return { wrapper, router, request, creation: useCreationStore(pinia) }
}

it('keeps reference images independent of community results and requests', async () => {
  const { wrapper, request, router } = await openGallery()
  expect(new Set(references.map(item => item.id)).size).toBe(24)
  expect(wrapper.findAll('.work')).toHaveLength(24)
  expect(request).not.toHaveBeenCalled()
  await router.push('/explore')
  await flushPromises()
  expect(request).toHaveBeenCalledTimes(1)
  expect(wrapper.text()).toContain('还没有公开作品')
  expect(wrapper.findAll('.gallery-card')).toHaveLength(0)
  expect(wrapper.findAll('.work')).toHaveLength(24)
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
  expect(request).not.toHaveBeenCalled()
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
  expect(request).not.toHaveBeenCalled()
  page.unmount()
})

it('keeps the last saved state if local storage rejects changes', () => {
  const saved = useReferenceFavorites(createPinia())
  saved.toggle(references[0].id)
  vi.spyOn(localStorage, 'setItem').mockImplementation(() => { throw new Error('storage blocked') })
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
  expect(request.mock.calls.map(args => args[0])).toEqual(Array(2).fill('/api/community/posts?sort=hot'))
  expect(wrapper.text()).toContain('暂无上榜作品')
  expect(wrapper.text()).not.toContain('热门榜暂时不可用')
  expect(wrapper.findAll('.gallery-card')).toHaveLength(0)
  expect(wrapper.findAll('.work')).toHaveLength(4)
  wrapper.unmount()
})
