import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import ShellTransitionStage from '@/components/ShellTransitionStage.vue'
import {
  clearShellTransition,
  installShellViewTransitions,
  setShellTransitionIntent,
  shellTransition
} from '@/utils/viewTransition'

const WelcomeStub = { template: '<div class="welcome-stub">Welcome</div>' }
const PlazaStub = { template: '<div class="plaza-stub">Plaza</div>' }
const CreateStub = { template: '<div class="create-stub">Create</div>' }

function createTestRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', name: 'welcome', component: WelcomeStub, meta: { hideShell: true } },
      { path: '/plaza', name: 'plaza', component: PlazaStub },
      { path: '/create', name: 'create', component: CreateStub }
    ]
  })
}

afterEach(() => {
  clearShellTransition()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('Welcome <-> Workspace Spatial Zoom-Through Transitions', () => {
  it('bridges welcome -> plaza through a zero-text optical veil, locks settledRouteKey to prevent post-entry replay, and skips internal routes', async () => {
    vi.useFakeTimers()
    vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
      cb(0)
      return 1
    })

    const router = createTestRouter()
    const uninstall = installShellViewTransitions(router)
    await router.push('/')
    await router.isReady()

    const stage = mount(ShellTransitionStage, { global: { stubs: { Teleport: true } } })
    try {
      setShellTransitionIntent({ origin: { x: 28, y: 74 } })

      const navPromise = router.push({ path: '/plaza', query: { topic: '1004' } })
      await flushPromises()

      // Phase 1: Pure optical veil blooms while route has NOT swapped yet -> zero white flash
      expect(shellTransition.phase).toBe('covering')
      expect(shellTransition.direction).toBe('enter-app')
      expect(shellTransition.originX).toBe(28)
      expect(shellTransition.originY).toBe(74)
      expect(router.currentRoute.value.path).toBe('/')
      expect(stage.find('.spatial-veil').exists()).toBe(true)
      expect(stage.text().trim()).toBe('')

      // Advance past cover duration -> route commits behind 100% opaque veil
      await vi.advanceTimersByTimeAsync(210)
      await navPromise
      await flushPromises()
      expect(router.currentRoute.value.path).toBe('/plaza')
      expect(shellTransition.phase).toBe('holding')
      expect(shellTransition.settledRouteKey).toBe('plaza')

      // Advance past hold settle -> veil dissolves while unified studio settles into 1:1 focus
      await vi.advanceTimersByTimeAsync(50)
      await flushPromises()
      expect(shellTransition.phase).toBe('revealing')
      expect(shellTransition.studioEntering).toBe(true)

      // Finish reveal & settle -> settledRouteKey stays locked so route-stage NEVER replays route-enter
      await vi.advanceTimersByTimeAsync(500)
      expect(shellTransition.phase).toBe('idle')
      expect(shellTransition.studioEntering).toBe(false)
      expect(shellTransition.settledRouteKey).toBe('plaza')

      // Internal route switch (plaza -> create) clears settledRouteKey and skips spatial veil
      await router.push('/create')
      await flushPromises()
      expect(shellTransition.phase).toBe('idle')
      expect(shellTransition.settledRouteKey).toBeNull()
      expect(router.currentRoute.value.path).toBe('/create')
    } finally {
      stage.unmount()
      uninstall()
    }
  })

  it('skips spatial transition cleanly when prefers-reduced-motion is enabled', async () => {
    vi.spyOn(window, 'matchMedia').mockReturnValue({
      matches: true,
      media: '(prefers-reduced-motion: reduce)',
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn()
    })

    const router = createTestRouter()
    const uninstall = installShellViewTransitions(router)
    await router.push('/')
    await router.isReady()

    await router.push('/plaza')
    await flushPromises()

    expect(router.currentRoute.value.path).toBe('/plaza')
    expect(shellTransition.phase).toBe('idle')
    expect(shellTransition.studioEntering).toBe(false)
    uninstall()
  })
})
