<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowLeft,
  PhBell,
  PhCaretDown,
  PhClockCounterClockwise,
  PhCompass,
  PhHouseSimple,
  PhKanban,
  PhLightning,
  PhList,
  PhPaintBrushBroad,
  PhPlus,
  PhSignOut,
  PhSparkle,
  PhSquaresFour,
  PhStack,
  PhUserCircle,
  PhWallet,
  PhX
} from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { isTerminalTaskStatus, useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useInboxStore } from '@/stores/inbox'
import { useUiStore } from '@/stores/ui'
import { fetchOpsIdentity } from '@/api/ops'
import { capturePointerOrigin, setShellTransitionIntent } from '@/utils/viewTransition'

const emit = defineEmits<{ openTasks: [] }>()

const authStore = useAuthStore()
const catalog = useCatalogStore()
const creationStore = useCreationStore()
const creditsStore = useCreditsStore()
const uiStore = useUiStore()
const inbox = useInboxStore()
const route = useRoute()
const router = useRouter()

const simplified = computed(() => Boolean(route.meta.simplifiedHeader))
const isStudioRail = computed(() => Boolean(route.meta.studioRail))
const isCreditsRoute = computed(() => route.name === 'credits')
const isCreateRoute = computed(() => route.name === 'create')
const isBatchRoute = computed(() => route.name === 'batch-detail')
const accountMenuOpen = ref(false)
const mobileNavOpen = ref(false)
const canViewOps = ref(false)
const canReviewOps = ref(false)
const canAuditOps = ref(false)
const canReconcileOps = ref(false)
const menuRef = ref<HTMLElement | null>(null)

const currentCrumb = computed(() => {
  if (route.name === 'create' && typeof route.query.templateId === 'string') return '创作画布'
  return (route.meta?.title as string) || '发现广场'
})

const activeTaskCount = computed(() =>
  authStore.isLoggedIn
    ? creationStore.tasks.filter((task) => !isTerminalTaskStatus(task.status)).length
    : 0
)

const newCreationOpen = computed(() => uiStore.studioModal === 'new-creation')

watch(newCreationOpen, (open) => {
  if (open && !catalog.templates.length && !catalog.templatesLoading) {
    void catalog.loadTemplates()
  }
})

watch(
  [() => authStore.session, accountMenuOpen, simplified],
  ([session, open, simple], _, onCleanup) => {
    canViewOps.value = false
    canReviewOps.value = false
    canAuditOps.value = false
    canReconcileOps.value = false
    if (!session || !open || simple) return
    const request = new AbortController()
    onCleanup(() => request.abort())
    void fetchOpsIdentity(request.signal)
      .then((identity) => {
        if (!request.signal.aborted && authStore.session === session) {
          canViewOps.value = identity.roles.some((grant) => grant.role === 'VIEWER')
          canReviewOps.value = identity.roles.some((grant) => grant.role === 'REVIEWER')
          canAuditOps.value = identity.roles.some((grant) => grant.role === 'AUDITOR')
          canReconcileOps.value = identity.roles.some((grant) => grant.role === 'FINANCE')
        }
      })
      .catch(() => {
        // Forbidden or unavailable profile keeps ops entries hidden.
      })
  },
  { flush: 'sync' }
)

const navItems = [
  { name: 'plaza', to: '/plaza', label: '发现广场', railLabel: '发现广场', icon: PhSquaresFour },
  { name: 'create', to: '/create', label: '创作画布', railLabel: '创作画布', icon: PhPaintBrushBroad },
  { name: 'templates', to: '/templates', label: '多风格模板', railLabel: '风格模板', icon: PhStack },
  { name: 'explore', to: '/explore', label: '灵感社区', railLabel: '灵感社区', icon: PhCompass },
  { name: 'library', to: '/library', label: '任务中心', railLabel: '任务中心', icon: PhKanban },
  { name: 'credits', to: '/credits', label: '算力中心', railLabel: '算力中心', icon: PhWallet },
  { name: 'space', to: '/space', label: '个人空间', railLabel: '个人空间', icon: PhUserCircle }
]

const fallbackThemes = [
  { templateId: '1001', title: '商品场景', cover: '/samples/styles/daylight.webp' },
  { templateId: '1002', title: '灵感插画', cover: '/samples/styles/watercolor.webp' },
  { templateId: '1003', title: '人像写真', cover: '/samples/styles/breeze.webp' },
  { templateId: '1004', title: '风景壁纸', cover: '/samples/styles/galaxy.webp' },
  { templateId: '1005', title: '室内设计', cover: '/samples/styles/wabi.webp' },
  { templateId: '1006', title: '萌宠创作', cover: '/samples/styles/clay.webp' },
  { templateId: '1007', title: '国风艺术', cover: '/samples/styles/mineral.webp' },
  { templateId: '1008', title: '创意海报', cover: '/samples/styles/gloss.webp' }
]

const themeChoices = computed(() =>
  catalog.templates.length
    ? catalog.templates.map((t) => ({ templateId: t.templateId, title: t.title, cover: t.cover }))
    : fallbackThemes
)

const showBalanceSkeleton = computed(
  () => creditsStore.balanceLoading || creditsStore.balance === null
)

const userInitial = computed(() => {
  const label = authStore.session?.maskedLabel || ''
  return label ? label.slice(0, 1).toUpperCase() : '灵'
})

function isNavActive(name: string): boolean {
  if (name === 'explore' && route.name === 'explore-post') return true
  if (name === 'library' && ['work-detail', 'batch-detail'].includes(String(route.name))) return true
  if (name === 'credits' && ['purchase-history', 'purchase-progress'].includes(String(route.name))) return true
  if (name === 'create' && route.name === 'create') return true
  return route.name === name
}

let prefetchedStudio = false
function prefetchStudio(): void {
  if (prefetchedStudio) return
  prefetchedStudio = true
  void import('@/views/CreationEntry.vue')
}

function openNewCreation(): void {
  prefetchStudio()
  uiStore.openStudioModal('new-creation')
}

function pickThemeForCreation(templateId: string): void {
  uiStore.closeStudioModal()
  void router.push({ path: '/create', query: { templateId } })
}

function openSingleCanvas(): void {
  uiStore.closeStudioModal()
  void router.push('/create')
}

function handleLoginClick(): void {
  uiStore.openLoginModal('登录后可查看模型报价、保存作品与收藏喜欢的画作。')
}

function handleReturnWelcome(event: MouseEvent): void {
  setShellTransitionIntent({
    origin: capturePointerOrigin(event)
  })
}

function handleLogout(): void {
  authStore.logout()
  accountMenuOpen.value = false
}

function onClickOutside(event: MouseEvent): void {
  if (menuRef.value && !menuRef.value.contains(event.target as Node)) {
    accountMenuOpen.value = false
  }
}

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key !== 'Escape') return
  if (newCreationOpen.value) {
    uiStore.closeStudioModal()
  } else if (mobileNavOpen.value) {
    mobileNavOpen.value = false
  } else if (accountMenuOpen.value) {
    accountMenuOpen.value = false
  }
}

watch(
  () => route.fullPath,
  () => {
    mobileNavOpen.value = false
    accountMenuOpen.value = false
  }
)

onMounted(() => {
  document.addEventListener('click', onClickOutside)
  window.addEventListener('keydown', onWindowKeydown)
})
onBeforeUnmount(() => {
  document.removeEventListener('click', onClickOutside)
  window.removeEventListener('keydown', onWindowKeydown)
})
</script>

<template>
  <!-- Unified Persistent Desktop Sidebar (smoothly morphs 216px Browse <-> 78px Studio Rail) -->
  <aside
    v-if="!simplified"
    class="light-sidebar"
    :class="{ 'is-rail': isStudioRail }"
    :aria-label="isStudioRail ? '工作台快捷导航' : '主导航'"
    data-vt-sidebar="app"
  >
    <RouterLink
      to="/plaza"
      class="sidebar-brand"
      :title="isStudioRail ? '返回发现广场' : undefined"
      aria-label="灵绘发现广场"
    >
      <span class="brand-badge" data-vt-brand="app" aria-hidden="true">
        <img :src="'/mark.svg'" alt="" width="18" height="18" />
      </span>
      <span class="brand-wordmark">
        <span class="brand-title">灵绘</span>
        <span class="brand-en">LingCanvas</span>
      </span>
    </RouterLink>

    <button
      type="button"
      class="sidebar-new-btn"
      title="新建创作"
      aria-label="新建创作"
      @mouseenter="prefetchStudio"
      @focus="prefetchStudio"
      @click="openNewCreation"
    >
      <PhPlus :size="isStudioRail ? 16 : 15" weight="bold" aria-hidden="true" />
      <span class="new-btn-label">新建创作</span>
    </button>

    <nav class="sidebar-nav">
      <RouterLink
        v-for="item in navItems"
        :key="item.name"
        :to="item.to"
        class="sidebar-link"
        :class="{ active: isNavActive(item.name) }"
        :title="isStudioRail ? item.label : undefined"
        :aria-label="isStudioRail ? item.label : undefined"
        :aria-current="isNavActive(item.name) ? 'page' : undefined"
        @mouseenter="item.name === 'create' && prefetchStudio()"
        @focus="item.name === 'create' && prefetchStudio()"
      >
        <component :is="item.icon" :size="18" :weight="isNavActive(item.name) ? 'fill' : 'regular'" />
        <span class="nav-text">{{ isStudioRail ? item.railLabel : item.label }}</span>
        <span
          v-if="!isStudioRail && item.name === 'library' && activeTaskCount > 0"
          class="sidebar-badge tabular-nums"
        >
          {{ activeTaskCount }}
        </span>
      </RouterLink>
    </nav>

    <div class="sidebar-bottom">
      <RouterLink
        to="/"
        class="sidebar-link subtle"
        title="查看欢迎介绍页"
        aria-label="产品介绍"
        @click="handleReturnWelcome"
      >
        <PhHouseSimple :size="17" />
        <span class="nav-text">产品介绍</span>
      </RouterLink>

      <div class="sidebar-account" :aria-hidden="isStudioRail || undefined">
        <template v-if="authStore.isLoggedIn">
          <RouterLink to="/space" class="sidebar-user" :tabindex="isStudioRail ? -1 : undefined">
            <span class="user-avatar">{{ userInitial }}</span>
            <span class="user-label tabular-nums">{{ authStore.session?.maskedLabel }}</span>
          </RouterLink>
          <RouterLink to="/credits" class="sidebar-credits tabular-nums" :tabindex="isStudioRail ? -1 : undefined">
            <span v-if="showBalanceSkeleton" class="skeleton mini-sk" />
            <template v-else>{{ creditsStore.balance!.available }} 点</template>
          </RouterLink>
        </template>
        <div v-else class="sidebar-guest-note">
          <span class="guest-perk">新账号注册赠 30 点算力</span>
          <button
            type="button"
            class="guest-link-btn"
            :tabindex="isStudioRail ? -1 : undefined"
            @click="handleLoginClick"
          >
            登录同步作品 →
          </button>
        </div>
      </div>
    </div>
  </aside>

  <!-- V2 Clean Context-Aware Top Utility Bar -->
  <header class="topbar" :class="{ simplified, 'studio-top': isStudioRail }" data-vt-topbar="app">
    <div class="topbar-inner">
      <div class="topbar-left">
        <button
          v-if="!simplified"
          type="button"
          class="nav-drawer-trigger"
          aria-label="打开导航菜单"
          :aria-expanded="mobileNavOpen"
          @click="mobileNavOpen = true"
        >
          <PhList :size="20" aria-hidden="true" />
        </button>

        <RouterLink
          to="/plaza"
          class="brand-link"
          :class="{ 'mobile-brand-only': !simplified }"
          aria-label="灵绘发现广场"
        >
          <span class="brand-badge" data-vt-brand="app" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="18" height="18" />
          </span>
          <span class="brand-name">灵绘</span>
          <span v-if="simplified" class="brand-sub">LingCanvas</span>
        </RouterLink>

        <template v-if="!simplified">
          <RouterLink v-if="isStudioRail" to="/plaza" class="go-home-link">
            <PhArrowLeft :size="15" aria-hidden="true" />
            <span>回广场</span>
          </RouterLink>

          <strong class="topbar-crumb">{{ currentCrumb }}</strong>

          <!-- Studio contextual quick tools (V2 continuity without losing drafts) -->
          <template v-if="isCreateRoute">
            <button type="button" class="top-act-btn" @click="uiStore.openStudioModal('ideas')">
              <PhSparkle :size="15" aria-hidden="true" />
              <span>找灵感</span>
            </button>
            <button type="button" class="top-act-btn" @click="uiStore.openStudioModal('recent')">
              <PhClockCounterClockwise :size="15" aria-hidden="true" />
              <span>最近创作</span>
            </button>
          </template>

          <template v-else-if="isBatchRoute">
            <RouterLink to="/create" class="top-act-btn">
              <PhPaintBrushBroad :size="15" aria-hidden="true" />
              <span>回画布</span>
            </RouterLink>
            <button type="button" class="top-act-btn" @click="uiStore.openStudioModal('batches')">
              <PhClockCounterClockwise :size="15" aria-hidden="true" />
              <span>切换作品</span>
            </button>
          </template>
        </template>
      </div>

      <div class="topbar-right">
        <template v-if="simplified">
          <RouterLink to="/create" class="btn btn-secondary btn-sm">
            <PhSparkle :size="15" weight="bold" />
            <span>进入灵绘创作</span>
          </RouterLink>
          <button
            v-if="!authStore.isLoggedIn"
            type="button"
            class="btn btn-primary btn-sm"
            @click="handleLoginClick"
          >
            登录
          </button>
          <RouterLink v-else to="/space" class="btn btn-ghost btn-sm tabular-nums">
            {{ authStore.session?.maskedLabel }}
          </RouterLink>
        </template>

        <template v-else>
          <button
            type="button"
            class="header-action task-trigger"
            :aria-label="activeTaskCount > 0 ? `任务动态，最近 50 条中有 ${activeTaskCount} 项进行中` : '任务动态'"
            @click="emit('openTasks')"
          >
            <PhStack :size="17" aria-hidden="true" />
            <span class="action-label">任务动态</span>
            <span v-if="activeTaskCount > 0" class="activity-badge tabular-nums">{{ activeTaskCount }}</span>
          </button>

          <template v-if="!authStore.isLoggedIn">
            <RouterLink
              v-if="!isCreditsRoute"
              to="/credits"
              class="wallet-link"
              :class="{ sale: catalog.featuredCampaign }"
            >
              <PhLightning :size="15" weight="fill" aria-hidden="true" />
              <span>购买算力</span>
              <span v-if="catalog.featuredCampaign" class="deal-tag">特惠</span>
            </RouterLink>
            <button type="button" class="btn btn-primary btn-sm" @click="handleLoginClick">
              登录
            </button>
          </template>

          <template v-else>
            <RouterLink
              to="/credits"
              class="wallet-link"
              :class="{ sale: catalog.featuredCampaign }"
              aria-label="算力中心与余额"
            >
              <PhLightning :size="15" weight="fill" aria-hidden="true" />
              <span v-if="showBalanceSkeleton" class="skeleton balance-skeleton" />
              <template v-else>
                <strong class="tabular-nums">{{ creditsStore.balance!.available }} 点</strong>
                <span v-if="creditsStore.balance!.frozen > 0" class="frozen-chip tabular-nums">
                  冻结 {{ creditsStore.balance!.frozen }}
                </span>
              </template>
            </RouterLink>

            <RouterLink
              to="/messages"
              class="header-action inbox-link"
              :aria-label="inbox.unreadCount ? `消息，${inbox.unreadCount} 条未读` : '消息'"
            >
              <PhBell :size="17" aria-hidden="true" />
              <span v-if="inbox.unreadCount" class="inbox-count tabular-nums" aria-hidden="true">
                {{ inbox.unreadCount > 99 ? '99+' : inbox.unreadCount }}
              </span>
            </RouterLink>

            <div ref="menuRef" class="account-wrap">
              <button
                type="button"
                class="account-trigger"
                aria-label="账户菜单"
                :aria-expanded="accountMenuOpen"
                @click="accountMenuOpen = !accountMenuOpen"
              >
                <span class="user-avatar small">{{ userInitial }}</span>
                <span class="account-phone desktop-only tabular-nums">
                  {{ authStore.session?.maskedLabel }}
                </span>
                <PhCaretDown :size="12" class="desktop-only account-caret" :class="{ rotated: accountMenuOpen }" aria-hidden="true" />
              </button>

              <Transition name="studio-pop-down">
                <div v-if="accountMenuOpen" class="account-dropdown" role="menu">
                <div class="dropdown-header">
                  <div class="dropdown-phone tabular-nums">{{ authStore.session?.maskedLabel }}</div>
                </div>
                <div class="dropdown-divider" />
                <button
                  type="button"
                  class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/credits') }"
                >
                  <span>算力中心与流水</span>
                </button>
                <button
                  type="button"
                  class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/credits/orders') }"
                >
                  <span>购买记录</span>
                </button>
                <button
                  type="button"
                  class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/library') }"
                >
                  <span>任务中心</span>
                </button>
                <button
                  type="button"
                  class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/space') }"
                >
                  <span>个人空间</span>
                </button>
                <template v-if="canViewOps || canAuditOps || canReconcileOps || canReviewOps">
                  <div class="dropdown-divider" />
                  <button
                    v-if="canViewOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops') }"
                  >
                    <span>运营看板</span>
                  </button>
                  <button
                    v-if="canViewOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops/tasks') }"
                  >
                    <span>任务排查</span>
                  </button>
                  <button
                    v-if="canViewOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops/channels') }"
                  >
                    <span>渠道管理</span>
                  </button>
                  <button
                    v-if="canAuditOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops/audit') }"
                  >
                    <span>操作审计</span>
                  </button>
                  <button
                    v-if="canReconcileOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops/reconciliation') }"
                  >
                    <span>运营对账</span>
                  </button>
                  <button
                    v-if="canReviewOps"
                    type="button"
                    class="dropdown-item"
                    @click="() => { accountMenuOpen = false; router.push('/ops/reviews') }"
                  >
                    <span>内容审核</span>
                  </button>
                </template>
                <div class="dropdown-divider" />
                <button type="button" class="dropdown-item danger" @click="handleLogout">
                  <PhSignOut :size="15" />
                  <span>退出登录</span>
                </button>
              </div>
              </Transition>
            </div>
          </template>
        </template>
      </div>
    </div>
  </header>

  <!-- Responsive Navigation Drawer (<=960px prevents tablet/half-screen nav dead-end) -->
  <Teleport to="body">
    <div
      v-if="mobileNavOpen && !simplified"
      class="nav-drawer-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="主导航菜单"
      @click.self="mobileNavOpen = false"
    >
      <aside class="nav-drawer-sheet">
        <div class="nav-drawer-head">
          <RouterLink to="/plaza" class="sidebar-brand drawer-brand" @click="mobileNavOpen = false">
            <span class="brand-badge" aria-hidden="true">
              <img :src="'/mark.svg'" alt="" width="18" height="18" />
            </span>
            <span class="brand-title">灵绘</span>
            <span class="brand-en">LingCanvas</span>
          </RouterLink>
          <button type="button" class="picker-close" aria-label="关闭导航菜单" @click="mobileNavOpen = false">
            <PhX :size="18" />
          </button>
        </div>

        <button
          type="button"
          class="sidebar-new-btn"
          @click="mobileNavOpen = false; openNewCreation()"
        >
          <PhPlus :size="15" weight="bold" aria-hidden="true" />
          <span>新建创作</span>
        </button>

        <nav class="sidebar-nav" aria-label="移动端完整导航">
          <RouterLink
            v-for="item in navItems"
            :key="item.name"
            :to="item.to"
            class="sidebar-link"
            :class="{ active: isNavActive(item.name) }"
            :aria-current="isNavActive(item.name) ? 'page' : undefined"
            @click="mobileNavOpen = false"
          >
            <component :is="item.icon" :size="18" :weight="isNavActive(item.name) ? 'fill' : 'regular'" />
            <span>{{ item.label }}</span>
            <span
              v-if="item.name === 'library' && activeTaskCount > 0"
              class="sidebar-badge tabular-nums"
            >
              {{ activeTaskCount }}
            </span>
          </RouterLink>
        </nav>

        <div class="sidebar-bottom">
          <RouterLink to="/" class="sidebar-link subtle" @click="mobileNavOpen = false">
            <PhHouseSimple :size="17" />
            <span>产品介绍</span>
          </RouterLink>
        </div>
      </aside>
    </div>

    <!-- V2 Global Theme Chooser Modal (+ 新建创作) -->
    <div
      v-if="newCreationOpen"
      class="modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="选择创作主题"
      @click.self="uiStore.closeStudioModal()"
      @keydown.esc="uiStore.closeStudioModal()"
    >
      <div class="modal-card theme-picker-modal">
        <div class="picker-head">
          <h2>选择创作主题</h2>
          <button type="button" class="picker-close" aria-label="关闭" @click="uiStore.closeStudioModal()">
            <PhX :size="18" />
          </button>
        </div>
        <p class="picker-sub">选择一个多风格主题进入画布，或直接进入单图自由创作。</p>
        <div class="picker-grid">
          <button
            v-for="item in themeChoices"
            :key="item.templateId"
            type="button"
            class="picker-tile"
            @click="pickThemeForCreation(item.templateId)"
          >
            <img :src="item.cover" :alt="item.title" loading="lazy" />
            <span>{{ item.title }}</span>
          </button>
        </div>
        <div class="picker-foot">
          <button type="button" class="btn btn-secondary btn-block" @click="openSingleCanvas">
            进入自由单图画布
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.brand-badge {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: #18181b;
  display: inline-grid;
  place-items: center;
  padding: 4px;
  flex-shrink: 0;
}

/* Unified Persistent Desktop Sidebar (216px Browse <-> 78px Studio Rail) */
.light-sidebar {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--sidebar-width);
  z-index: var(--z-rail);
  background: var(--bg-sidebar);
  border-right: 1px solid #eeeef0;
  display: flex;
  flex-direction: column;
  padding: 16px 14px 14px;
  overflow-y: auto;
  overflow-x: hidden;
  transition: width 260ms var(--ease-out), padding 260ms var(--ease-out);
}

.light-sidebar.is-rail {
  width: var(--rail-width);
  padding: 14px 6px 12px;
}

.sidebar-brand {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 2px 6px 18px;
  color: var(--text-primary);
  transition: padding 260ms var(--ease-out), justify-content 260ms var(--ease-out);
}

.light-sidebar.is-rail .sidebar-brand {
  justify-content: center;
  padding: 2px 0 12px;
  gap: 0;
}

.brand-wordmark {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
  white-space: nowrap;
  overflow: hidden;
  max-width: 150px;
  opacity: 1;
  transition: max-width 220ms var(--ease-out), opacity 160ms var(--ease-out);
}

.light-sidebar.is-rail .brand-wordmark {
  max-width: 0;
  opacity: 0;
}

.brand-title {
  font-size: 17px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.brand-en {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-muted);
}

.sidebar-new-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  min-height: 41px;
  padding: 8px 10px;
  margin-bottom: 14px;
  border-radius: 11px;
  border: 1px solid #161619;
  background: var(--btn-primary-bg);
  color: #ffffff;
  font-size: 13.5px;
  font-weight: 580;
  letter-spacing: 0.01em;
  white-space: nowrap;
  box-shadow: var(--btn-primary-shadow);
  transition:
    background 160ms var(--ease-out),
    box-shadow 160ms var(--ease-out),
    transform 140ms var(--ease-out),
    padding 220ms var(--ease-out),
    margin 220ms var(--ease-out);
}

.light-sidebar.is-rail .sidebar-new-btn {
  flex-direction: column;
  min-height: 48px;
  padding: 8px 2px;
  margin-bottom: 6px;
  gap: 3px;
  font-size: 10.5px;
}

.sidebar-new-btn:hover {
  background: var(--btn-primary-bg-hover);
  box-shadow: var(--btn-primary-shadow-hover);
  transform: translateY(-0.5px);
}

.sidebar-new-btn:active {
  background: var(--btn-primary-bg-active);
  box-shadow: inset 0 2px 4px rgba(0, 0, 0, 0.35);
  transform: translateY(0.5px) scale(0.985);
}

.sidebar-nav {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.light-sidebar.is-rail .sidebar-nav {
  gap: 3px;
}

.sidebar-link {
  display: flex;
  align-items: center;
  gap: 11px;
  min-height: 40px;
  padding: 0 12px;
  border-radius: 11px;
  color: #50515a;
  font-size: 13.5px;
  font-weight: 500;
  white-space: nowrap;
  transition: background-color var(--transition-fast), color var(--transition-fast), box-shadow var(--transition-fast), padding 220ms var(--ease-out), gap 220ms var(--ease-out);
}

.light-sidebar.is-rail .sidebar-link {
  flex-direction: column;
  justify-content: center;
  min-height: 48px;
  padding: 7px 2px;
  gap: 4px;
}

.nav-text {
  line-height: 1.2;
  transition: font-size 180ms var(--ease-out);
}

.light-sidebar.is-rail .nav-text {
  font-size: 10.5px;
}

.sidebar-link:hover {
  background: #eeefef;
  color: var(--text-primary);
}

.sidebar-link.active {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 2px 9px rgba(32, 34, 42, 0.05), 0 0 0 1px rgba(23, 27, 36, 0.05);
}

.sidebar-link.subtle {
  color: var(--text-muted);
  font-size: 13px;
}

.sidebar-badge {
  margin-left: auto;
  min-width: 20px;
  padding: 1px 6px;
  border-radius: 7px;
  background: #e4efe9;
  color: var(--tone-good);
  font-size: 11.5px;
  font-weight: 700;
  text-align: center;
}

.sidebar-bottom {
  margin-top: auto;
  padding-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.light-sidebar.is-rail .sidebar-bottom {
  gap: 0;
  padding-top: 8px;
}

.sidebar-account {
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  max-height: 110px;
  opacity: 1;
  overflow: hidden;
  transition: max-height 220ms var(--ease-out), opacity 160ms var(--ease-out), padding-top 220ms var(--ease-out), border-color 160ms var(--ease-out);
}

.light-sidebar.is-rail .sidebar-account {
  max-height: 0;
  opacity: 0;
  padding-top: 0;
  border-top-color: transparent;
  pointer-events: none;
}

.sidebar-user {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 600;
}

.user-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.user-avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: #18181b;
  color: #ffffff;
  font-size: 11.5px;
  font-weight: 650;
  display: inline-grid;
  place-items: center;
  flex-shrink: 0;
}

.user-avatar.small {
  width: 24px;
  height: 24px;
  font-size: 11px;
}

.sidebar-credits {
  padding: 3px 9px;
  border-radius: var(--radius-pill);
  background: #ffffff;
  border: 1px solid var(--border-default);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 650;
  white-space: nowrap;
  flex-shrink: 0;
}

.sidebar-credits:hover {
  border-color: var(--border-strong);
}

.sidebar-guest-note {
  width: 100%;
  padding: 10px 11px;
  border-radius: 11px;
  background: #ffffff;
  border: 1px solid var(--border-subtle);
  display: grid;
  gap: 5px;
}

.guest-perk {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.4;
}

.guest-link-btn {
  justify-self: start;
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 650;
}

.guest-link-btn:hover {
  text-decoration: underline;
  text-underline-offset: 3px;
}

.nav-drawer-trigger {
  display: none;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-primary);
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  transition: background-color var(--transition-fast);
}

.nav-drawer-trigger:hover {
  background: var(--bg-subtle);
}

.nav-drawer-backdrop {
  position: fixed;
  inset: 0;
  z-index: var(--z-drawer);
  background: rgba(24, 24, 27, 0.36);
  backdrop-filter: blur(4px);
  -webkit-backdrop-filter: blur(4px);
  display: flex;
  animation: fade-in 150ms var(--ease-out);
}

.nav-drawer-sheet {
  width: min(272px, 84vw);
  height: 100%;
  background: var(--bg-sidebar);
  border-right: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
  padding: 16px 14px 18px;
  display: flex;
  flex-direction: column;
  overflow-y: auto;
}

.nav-drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 14px;
}

.drawer-brand {
  padding: 2px 4px;
}

.mini-sk {
  width: 34px;
  height: 12px;
}

@media (max-height: 700px) and (min-width: 961px) {
  .light-sidebar.is-rail .sidebar-link,
  .light-sidebar.is-rail .sidebar-new-btn {
    min-height: 40px;
    padding: 5px 2px;
    gap: 2px;
  }
}

/* Clean Top Utility Bar */
.topbar {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  height: var(--nav-height);
  background: rgba(255, 255, 255, 0.95);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--border-subtle);
}

@media (prefers-reduced-transparency: reduce) {
  .topbar {
    background: #ffffff;
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}

.topbar-inner {
  height: 100%;
  padding: 0 clamp(16px, 2.4vw, 32px);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.brand-link {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 16px;
  font-weight: 700;
  letter-spacing: -0.02em;
  white-space: nowrap;
}

.brand-link.mobile-brand-only {
  display: none;
}

.brand-sub {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-muted);
}

.go-home-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 12px 6px 0;
  border-right: 1px solid var(--border-default);
  color: #3b4046;
  font-size: 13px;
  font-weight: 550;
  white-space: nowrap;
  transition: color var(--transition-fast);
}

.go-home-link:hover {
  color: var(--tone-good);
}

.topbar-crumb {
  font-size: 14px;
  font-weight: 650;
  color: var(--text-primary);
  white-space: nowrap;
}

.top-act-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 33px;
  padding: 0 11px;
  border-radius: 9px;
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 560;
  white-space: nowrap;
  box-shadow: var(--btn-surface-shadow);
  transition:
    background 150ms var(--ease-out),
    border-color 150ms var(--ease-out),
    color 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

@media (prefers-reduced-motion: no-preference) {
  .go-home-link,
  .top-act-btn {
    animation: top-tool-in 200ms var(--ease-out) both;
  }
}

@keyframes top-tool-in {
  from {
    opacity: 0;
    transform: translateX(-6px);
  }
  to {
    opacity: 1;
    transform: translateX(0);
  }
}

.top-act-btn:hover {
  background: linear-gradient(180deg, #ffffff 0%, #f1f7f5 100%);
  border-color: rgba(22, 115, 93, 0.28);
  color: #146450;
  box-shadow: var(--btn-surface-shadow-hover);
  transform: translateY(-0.5px);
}

.top-act-btn:active {
  transform: translateY(0.5px) scale(0.985);
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.header-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 36px;
  padding: 0 10px;
  border-radius: 10px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.header-action:hover {
  background: var(--bg-subtle);
  color: var(--text-primary);
}

.activity-badge {
  min-width: 19px;
  padding: 1px 6px;
  border-radius: 7px;
  background: #e4efe9;
  color: var(--tone-good);
  font-size: 11.5px;
  font-weight: 700;
  text-align: center;
}

.wallet-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 35px;
  padding: 0 12px;
  border-radius: var(--radius-pill);
  background: var(--btn-surface-bg);
  border: 1px solid var(--btn-surface-border);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 580;
  white-space: nowrap;
  box-shadow: var(--btn-surface-shadow);
  transition:
    background 150ms var(--ease-out),
    border-color 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

.wallet-link:hover {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  box-shadow: var(--btn-surface-shadow-hover);
  transform: translateY(-0.5px);
}

.wallet-link:active {
  transform: translateY(0.5px) scale(0.985);
}

.deal-tag {
  padding: 2px 6px;
  border-radius: 999px;
  background: var(--tone-success-bg);
  border: 1px solid rgba(22, 115, 93, 0.16);
  color: var(--tone-success-text);
  font-size: 10.5px;
  font-weight: 650;
  line-height: 1.2;
}

.frozen-chip {
  font-size: 11.5px;
  font-weight: 550;
  color: var(--text-muted);
}

.balance-skeleton {
  width: 44px;
  height: 14px;
}

.inbox-link {
  position: relative;
  width: 36px;
  padding: 0;
}

.inbox-count {
  position: absolute;
  top: 2px;
  right: 2px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: var(--radius-pill);
  background: #dc2626;
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
  display: grid;
  place-items: center;
}

.account-wrap {
  position: relative;
}

.account-trigger {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 35px;
  padding: 0 10px 0 6px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 580;
  box-shadow: var(--btn-surface-shadow);
  transition: background 150ms var(--ease-out), border-color 150ms var(--ease-out), box-shadow 150ms var(--ease-out);
}

.account-trigger:hover {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  box-shadow: var(--btn-surface-shadow-hover);
}

.account-caret {
  color: var(--text-muted);
  transition: transform 200ms cubic-bezier(0.22, 1, 0.36, 1), color 150ms ease;
}

.account-trigger[aria-expanded='true'] .account-caret,
.account-caret.rotated {
  transform: rotate(180deg);
  color: var(--text-primary);
}

.account-dropdown {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  width: 216px;
  padding: 6px;
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.98);
  backdrop-filter: blur(16px);
  -webkit-backdrop-filter: blur(16px);
  border: 1px solid rgba(24, 24, 27, 0.09);
  box-shadow:
    0 14px 34px -8px rgba(15, 23, 42, 0.16),
    0 4px 12px -2px rgba(15, 23, 42, 0.06);
  z-index: var(--z-modal);
}

.dropdown-header {
  padding: 8px 10px;
}

.dropdown-phone {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-secondary);
}

.dropdown-divider {
  height: 1px;
  margin: 4px 0;
  background: var(--border-subtle);
}

.dropdown-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: var(--text-primary);
  font-size: 13px;
  text-align: left;
}

.dropdown-item:hover {
  background: var(--bg-subtle);
}

.dropdown-item.danger {
  color: var(--tone-danger-text);
}

/* Global Theme Picker Modal */
.theme-picker-modal {
  max-width: 520px;
  padding: 22px;
}

.picker-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.picker-head h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
}

.picker-close {
  width: 34px;
  height: 34px;
  border: 0;
  border-radius: 10px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
}

.picker-close:hover {
  background: var(--bg-muted);
  color: var(--text-primary);
}

.picker-sub {
  margin: 8px 0 16px;
  font-size: 13px;
  color: var(--text-muted);
}

.picker-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px 10px;
}

.picker-tile {
  border: 0;
  background: transparent;
  padding: 0;
  display: grid;
  gap: 6px;
  text-align: center;
  font-size: 13px;
  font-weight: 550;
  color: var(--text-primary);
  transition: transform var(--transition-fast);
}

.picker-tile:hover {
  transform: translateY(-2px);
}

.picker-tile img {
  width: 100%;
  aspect-ratio: 1;
  border-radius: 11px;
  object-fit: cover;
  background: var(--bg-subtle);
}

.picker-foot {
  margin-top: 16px;
}

@media (max-width: 960px) {
  .light-sidebar {
    display: none;
  }

  .nav-drawer-trigger {
    display: inline-flex;
  }

  .brand-link.mobile-brand-only {
    display: inline-flex;
  }

  .desktop-only-act,
  .go-home-link {
    display: none;
  }
}

@media (max-width: 720px) {
  .desktop-only,
  .action-label,
  .frozen-chip {
    display: none;
  }

  .topbar-crumb {
    display: none;
  }

  .top-act-btn {
    padding: 6px 8px;
    font-size: 12px;
  }

  .picker-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
