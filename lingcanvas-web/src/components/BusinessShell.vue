<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppTopBar from '@/components/AppTopBar.vue'
import LoginModal from '@/components/LoginModal.vue'
import MobileBottomNav from '@/components/MobileBottomNav.vue'
import ShellTransitionStage from '@/components/ShellTransitionStage.vue'
import TaskActivityDrawer from '@/components/TaskActivityDrawer.vue'
import ToastStack from '@/components/ToastStack.vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useInboxStore } from '@/stores/inbox'
import { useUiStore } from '@/stores/ui'
import { setShellTransitionIntent, shellTransition } from '@/utils/viewTransition'

const route = useRoute()
const router = useRouter()
const ui = useUiStore()
const showcase = import.meta.env.DEV && import.meta.env.MODE === 'showcase'
const authStore = useAuthStore()
const catalogStore = useCatalogStore()
const creationStore = useCreationStore()
const creditsStore = useCreditsStore()
const inboxStore = useInboxStore()

const taskDrawerOpen = ref(false)
const hideShell = computed(() => Boolean(route.meta.hideShell))
const simplified = computed(() => Boolean(route.meta.simplifiedHeader))
const isStudioRail = computed(() => Boolean(route.meta.studioRail))
const isCoveringOut = computed(
  () => shellTransition.phase === 'covering' || shellTransition.phase === 'holding'
)
const welcomeDeparting = computed(
  () => isCoveringOut.value && shellTransition.direction === 'enter-app'
)
const appDeparting = computed(
  () => isCoveringOut.value && shellTransition.direction === 'to-welcome'
)
const studioEntering = computed(() => shellTransition.studioEntering)
const welcomeEntering = computed(() => shellTransition.welcomeEntering)
const suppressStageAnim = computed(() => {
  const currentKey = String(route.name ?? route.path)
  return (
    isCoveringOut.value ||
    shellTransition.phase === 'revealing' ||
    studioEntering.value ||
    shellTransition.settledRouteKey === currentKey
  )
})

// Route components may request private artwork during setup or mount.
authStore.init()

watch(
  () => authStore.session,
  (session) => {
    inboxStore.bind(!!session)
    if (!session) taskDrawerOpen.value = false
  },
  { flush: 'sync' }
)

// Constraint #2: Coalesce inbox TASK_RESULT / BATCH_RESULT messages into shared creation/balance refresh.
let lastSeenMessageId = ''
watch(
  () => inboxStore.items[0]?.messageId,
  (latestId) => {
    if (!latestId || latestId === lastSeenMessageId || !authStore.isLoggedIn) return
    const first = inboxStore.items[0]
    const hadPrevious = Boolean(lastSeenMessageId)
    lastSeenMessageId = latestId
    if (!hadPrevious || !first) return
    const kind = String(first.kind || '')
    if (kind === 'TASK_RESULT' || kind === 'BATCH_RESULT') {
      void creationStore.refreshTasks()
      void creditsStore.refreshBalance()
    }
  }
)

let pendingReturnPath: string | null = null

if (showcase) {
  watch(
    () => ui.loginModal.open,
    (open) => {
      if (!open) return
      ui.closeLoginModal()
      ui.pushToast('只读预览不支持登录，请在完整服务中体验。', 'neutral')
    }
  )
} else {
  watch(
    () => ui.loginModal.open,
    (open) => {
      if (open) {
        taskDrawerOpen.value = false
        if (route.path === '/' && !pendingReturnPath) {
          pendingReturnPath = ui.loginModal.returnTo || '/plaza'
        } else if (ui.loginModal.returnTo) {
          pendingReturnPath = ui.loginModal.returnTo
        }
      } else if (!authStore.isLoggedIn) {
        pendingReturnPath = null
      }
    }
  )

  watch(
    () => authStore.isLoggedIn,
    (loggedIn) => {
      if (loggedIn && pendingReturnPath) {
        const target = pendingReturnPath
        pendingReturnPath = null
        if (target !== route.fullPath) {
          if (route.path === '/') {
            setShellTransitionIntent({})
          }
          void router.push(target)
        }
      }
    }
  )
}

onScopeDispose(() => {
  inboxStore.bind(false)
})

let timer: number
onScopeDispose(() => window.clearInterval(timer))
onMounted(() => {
  inboxStore.bind(authStore.isLoggedIn)
  catalogStore.refreshClock()
  timer = window.setInterval(() => catalogStore.refreshClock(), 1000)
  void catalogStore.loadAllPublicCatalog()
})
</script>

<template>
  <a href="#main-content" class="skip-link">跳到正文</a>

  <div
    v-if="hideShell"
    id="main-content"
    class="welcome-shell"
    :class="{
      'has-preview': showcase,
      'shell-departing': welcomeDeparting,
      'welcome-entering': welcomeEntering
    }"
  >
    <div v-if="showcase" class="preview-note">只读预览 · 示例数据，登录、支付和生成已停用</div>
    <RouterView />
  </div>

  <div
    v-else
    class="app-shell"
    :class="{
      'has-sidebar': !simplified && !isStudioRail,
      'has-studio-rail': !simplified && isStudioRail,
      'has-preview': showcase,
      'shell-departing': appDeparting,
      'studio-entering': studioEntering
    }"
  >
    <div v-if="showcase" class="preview-note">只读预览 · 示例数据，登录、支付和生成已停用</div>
    <AppTopBar @open-tasks="taskDrawerOpen = true" />

    <div id="main-content" class="app-main">
      <RouterView v-slot="{ Component, route: currentRoute }">
        <div
          :key="String(currentRoute.name ?? currentRoute.path)"
          class="route-stage"
          :class="{ 'vt-suppress-stage': suppressStageAnim }"
        >
          <component :is="Component" />
        </div>
      </RouterView>
    </div>

    <MobileBottomNav />
    <TaskActivityDrawer :open="taskDrawerOpen" @close="taskDrawerOpen = false" />
  </div>

  <ShellTransitionStage />
  <LoginModal v-if="!showcase" />
  <ToastStack />
</template>

<style scoped>
.has-preview {
  --preview-banner-h: 34px;
}

.preview-note {
  min-height: 34px;
  padding: 6px 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
  background: #f4f4f5;
  color: #52525b;
  border-bottom: 1px solid var(--border-default);
  font-size: 12px;
  font-weight: 500;
  position: relative;
  z-index: calc(var(--z-header) + 5);
}

.welcome-shell {
  min-height: 100dvh;
  background: var(--bg-canvas);
  color: var(--text-primary);
}

.app-shell {
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
  background: var(--bg-canvas);
  color: var(--text-primary);
  position: relative;
  transition: margin-left 260ms var(--ease-out);
}

.app-shell.has-sidebar {
  margin-left: var(--sidebar-width);
}

.app-shell.has-studio-rail {
  margin-left: var(--rail-width);
}

.app-main {
  flex: 1;
  min-width: 0;
}

.route-stage {
  min-width: 0;
}

@media (prefers-reduced-motion: no-preference) {
  .route-stage {
    animation: route-enter 220ms var(--ease-out) both;
  }

  .route-stage.vt-suppress-stage {
    animation: none;
  }

  /* Spatial Zoom-Through: Welcome steps gently forward into the lens */
  .welcome-shell {
    transform-origin: center 44%;
    transition:
      transform 220ms cubic-bezier(0.32, 0, 0.2, 1),
      filter 220ms cubic-bezier(0.32, 0, 0.2, 1);
  }

  .welcome-shell.shell-departing {
    transform: scale(1.036);
    filter: blur(2.5px);
  }

  /* Return to Welcome: whole gallery gently settles back from slight foreground */
  .welcome-shell.welcome-entering {
    animation: spatial-welcome-return 380ms var(--ease-out) backwards;
  }

  /* Leaving Workspace -> Welcome: main canvas gently steps back */
  .app-shell.shell-departing .app-main {
    transform-origin: center 35%;
    transform: scale(0.978);
    filter: blur(2px);
    transition:
      transform 210ms cubic-bezier(0.32, 0, 0.2, 1),
      filter 210ms cubic-bezier(0.32, 0, 0.2, 1);
  }

  /* Unified Studio Camera Settle: whole workspace arrives intact (opacity 1, zero popcorn wave) */
  .app-shell.studio-entering .app-main {
    transform-origin: center 24%;
    animation: spatial-studio-settle 390ms var(--ease-out) backwards;
  }

  .app-shell.studio-entering :deep(.light-sidebar) {
    animation: spatial-sidebar-anchor 340ms var(--ease-out) backwards;
  }

  .app-shell.studio-entering :deep([data-vt-plaza-art] img) {
    animation: spatial-art-focus 440ms var(--ease-out) backwards;
  }
}

@keyframes route-enter {
  from {
    opacity: 0;
    transform: translateY(4px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes spatial-studio-settle {
  from {
    transform: scale(0.976);
  }
  to {
    transform: scale(1);
  }
}

@keyframes spatial-sidebar-anchor {
  from {
    transform: translate3d(-10px, 0, 0);
  }
  to {
    transform: translate3d(0, 0, 0);
  }
}

@keyframes spatial-art-focus {
  from {
    transform: scale(1.045);
  }
  to {
    transform: scale(1);
  }
}

@keyframes spatial-welcome-return {
  from {
    transform: scale(1.028);
  }
  to {
    transform: scale(1);
  }
}

@media (max-width: 960px) {
  .app-shell.has-sidebar,
  .app-shell.has-studio-rail {
    margin-left: 0;
  }
}

@media (max-width: 768px) {
  .app-main {
    padding-bottom: calc(var(--mobile-tab-height) + 16px + env(safe-area-inset-bottom));
  }
}
</style>
