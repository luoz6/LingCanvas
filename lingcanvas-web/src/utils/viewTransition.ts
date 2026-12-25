import { nextTick, reactive } from 'vue'
import type { Router } from 'vue-router'

export type ShellTransitionDirection = 'enter-app' | 'to-welcome'
export type ShellTransitionPhase = 'idle' | 'covering' | 'holding' | 'revealing'

export interface TransitionOrigin {
  x: number
  y: number
}

export interface TransitionIntent {
  origin?: TransitionOrigin
}

export interface ShellTransitionState {
  phase: ShellTransitionPhase
  direction: ShellTransitionDirection | null
  originX: number
  originY: number
  studioEntering: boolean
  welcomeEntering: boolean
  /** Route key that arrived via shell transition so BusinessShell won't replay route-enter when studioEntering resets */
  settledRouteKey: string | null
}

// Fast, native-app Spatial Zoom-Through timings (~500ms total, zero white flash)
const COVER_MS = 210
const HOLD_MIN_MS = 45
const REVEAL_MS = 320
const ENTER_STAGE_MS = 480

export const shellTransition = reactive<ShellTransitionState>({
  phase: 'idle',
  direction: null,
  originX: 50,
  originY: 46,
  studioEntering: false,
  welcomeEntering: false,
  settledRouteKey: null
})

let pendingIntent: (TransitionIntent & { timestamp: number }) | null = null
let activeTimers: number[] = []
let transitionToken = 0

function schedule(fn: () => void, ms: number): void {
  if (typeof window === 'undefined') {
    fn()
    return
  }
  const id = window.setTimeout(() => {
    activeTimers = activeTimers.filter((t) => t !== id)
    fn()
  }, ms)
  activeTimers.push(id)
}

function clearTimers(): void {
  if (typeof window !== 'undefined') {
    for (const id of activeTimers) {
      window.clearTimeout(id)
    }
  }
  activeTimers = []
}

function waitMs(ms: number): Promise<void> {
  return new Promise((resolve) => {
    schedule(resolve, ms)
  })
}

function waitFrame(): Promise<void> {
  if (typeof window === 'undefined' || typeof window.requestAnimationFrame !== 'function') {
    return Promise.resolve()
  }
  return new Promise((resolve) => {
    window.requestAnimationFrame(() => {
      window.requestAnimationFrame(() => resolve())
    })
  })
}

export function prefersReducedMotion(): boolean {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return false
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

export function capturePointerOrigin(event?: MouseEvent | PointerEvent | null): TransitionOrigin | undefined {
  if (!event || typeof window === 'undefined') return undefined
  const vw = window.innerWidth || 1
  const vh = window.innerHeight || 1
  if (event.clientX === 0 && event.clientY === 0) return undefined
  return {
    x: Math.max(6, Math.min(94, (event.clientX / vw) * 100)),
    y: Math.max(6, Math.min(94, (event.clientY / vh) * 100))
  }
}

export function setShellTransitionIntent(intent: TransitionIntent): void {
  pendingIntent = { ...intent, timestamp: Date.now() }
}

export function clearShellTransition(): void {
  transitionToken += 1
  clearTimers()
  pendingIntent = null
  shellTransition.phase = 'idle'
  shellTransition.direction = null
  shellTransition.studioEntering = false
  shellTransition.welcomeEntering = false
  shellTransition.settledRouteKey = null
}

function consumeFreshIntent(): TransitionIntent | null {
  if (!pendingIntent) return null
  const age = Date.now() - pendingIntent.timestamp
  const current = pendingIntent
  pendingIntent = null
  return age <= 2000 ? current : null
}

function snapScrollTopSilently(): void {
  if (typeof window === 'undefined' || typeof document === 'undefined') return
  const html = document.documentElement
  const prevBehavior = html.style.scrollBehavior
  html.style.scrollBehavior = 'auto'
  window.scrollTo(0, 0)
  html.style.scrollBehavior = prevBehavior
}

export function installShellViewTransitions(router: Router): () => void {
  let pendingRevealToken: number | null = null
  let pendingRevealDirection: ShellTransitionDirection | null = null

  const removeBeforeResolve = router.beforeResolve(async (to, from) => {
    if (!from.matched.length) return

    const fromWelcome = Boolean(from.meta.hideShell)
    const toWelcome = Boolean(to.meta.hideShell)
    if (fromWelcome === toWelcome) {
      pendingIntent = null
      // Internal route change inside the workspace: restore normal subtle route-stage enter
      shellTransition.settledRouteKey = null
      return
    }

    const direction: ShellTransitionDirection = fromWelcome ? 'enter-app' : 'to-welcome'
    const intent = consumeFreshIntent()

    if (prefersReducedMotion()) {
      clearShellTransition()
      return
    }

    clearTimers()
    const token = ++transitionToken

    shellTransition.direction = direction
    shellTransition.originX = intent?.origin?.x ?? (direction === 'enter-app' ? 50 : 12)
    shellTransition.originY = intent?.origin?.y ?? (direction === 'enter-app' ? 46 : 86)
    shellTransition.studioEntering = false
    shellTransition.welcomeEntering = false
    shellTransition.settledRouteKey =
      direction === 'enter-app' ? String(to.name ?? to.path) : null
    shellTransition.phase = 'covering'

    pendingRevealToken = token
    pendingRevealDirection = direction

    // Step forward into warm-alabaster optical veil; commit route only at 100% coverage (zero flash)
    await waitMs(COVER_MS)
    if (token !== transitionToken) return
    shellTransition.phase = 'holding'
    if (!to.hash) {
      snapScrollTopSilently()
    }
  })

  const removeAfterEach = router.afterEach(async (to) => {
    if (pendingRevealToken === null || pendingRevealToken !== transitionToken) return
    const token = pendingRevealToken
    const direction = pendingRevealDirection
    pendingRevealToken = null
    pendingRevealDirection = null

    await nextTick()
    await nextTick()

    if (!to.hash) {
      snapScrollTopSilently()
    }

    await waitMs(HOLD_MIN_MS)
    await waitFrame()
    if (token !== transitionToken) return

    // Dissolve veil while the complete destination workspace smoothly settles into 1:1 focus
    shellTransition.phase = 'revealing'
    if (direction === 'enter-app') {
      shellTransition.studioEntering = true
    } else if (direction === 'to-welcome') {
      shellTransition.welcomeEntering = true
    }

    schedule(() => {
      if (token !== transitionToken) return
      shellTransition.phase = 'idle'
      shellTransition.direction = null
    }, REVEAL_MS)

    schedule(() => {
      if (token !== transitionToken) return
      shellTransition.studioEntering = false
      shellTransition.welcomeEntering = false
    }, ENTER_STAGE_MS)
  })

  const removeOnError = router.onError(() => {
    pendingRevealToken = null
    pendingRevealDirection = null
    clearShellTransition()
  })

  return () => {
    removeBeforeResolve()
    removeAfterEach()
    removeOnError()
    clearShellTransition()
  }
}
