import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, expect, it, vi } from 'vitest'
import { router as appRouter } from '@/router'
import { useCreationStore } from '@/stores/creation'
import { references } from '@/inspiration'
import ExploreView from '@/views/ExploreView.vue'

afterEach(() => vi.restoreAllMocks())

async function openGallery() {
  const request = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
    new Response(JSON.stringify({ items: [], nextCursor: null })))
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/explore', name: 'explore', component: ExploreView },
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
