<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhBell,
  PhCaretDown,
  PhCompass,
  PhHouseSimple,
  PhKanban,
  PhLightning,
  PhPaintBrushBroad,
  PhPlus,
  PhSignOut,
  PhSparkle,
  PhSquaresFour,
  PhStack,
  PhUserCircle,
  PhWallet
} from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useCatalogStore } from '@/stores/catalog'
import { isTerminalTaskStatus, useCreationStore } from '@/stores/creation'
import { useCreditsStore } from '@/stores/credits'
import { useInboxStore } from '@/stores/inbox'
import { useUiStore } from '@/stores/ui'
import { fetchOpsIdentity } from '@/api/ops'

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
const accountMenuOpen = ref(false)
const canViewOps = ref(false)
const canReviewOps = ref(false)
const canAuditOps = ref(false)
const canReconcileOps = ref(false)
const menuRef = ref<HTMLElement | null>(null)

const currentCrumb = computed(() => {
  if (route.name === 'create' && typeof route.query.templateId === 'string') return '多风格工作台'
  return (route.meta?.title as string) || '发现广场'
})
const activeTaskCount = computed(() =>
  authStore.isLoggedIn
    ? creationStore.tasks.filter((task) => !isTerminalTaskStatus(task.status)).length
    : 0
)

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
  { name: 'plaza', to: '/plaza', label: '发现广场', shortLabel: '发现', icon: PhSquaresFour },
  { name: 'create', to: '/create', label: '创作画布', shortLabel: '创作', icon: PhPaintBrushBroad },
  { name: 'templates', to: '/templates', label: '多风格模板', shortLabel: '模板', icon: PhStack },
  { name: 'explore', to: '/explore', label: '灵感社区', shortLabel: '社区', icon: PhCompass },
  { name: 'library', to: '/library', label: '任务中心', shortLabel: '任务', icon: PhKanban },
  { name: 'credits', to: '/credits', label: '算力中心', shortLabel: '算力', icon: PhWallet },
  { name: 'space', to: '/space', label: '个人空间', shortLabel: '空间', icon: PhUserCircle }
]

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
  if (name === 'templates' && route.name === 'create' && typeof route.query.templateId === 'string') return true
  if (name === 'create' && route.name === 'create' && typeof route.query.templateId === 'string') return false
  return route.name === name
}

function handleLoginClick(): void {
  uiStore.openLoginModal('登录后可查看模型报价、保存作品与收藏喜欢的画作。')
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

onMounted(() => document.addEventListener('click', onClickOutside))
onBeforeUnmount(() => document.removeEventListener('click', onClickOutside))
</script>

<template>
  <!-- Desktop Browse Sidebar (216px Lovart-style light sidebar) -->
  <aside v-if="!simplified && !isStudioRail" class="light-sidebar" aria-label="主导航">
    <RouterLink to="/plaza" class="sidebar-brand" aria-label="灵绘发现广场">
      <span class="brand-badge" aria-hidden="true">
        <img :src="'/mark.svg'" alt="" width="18" height="18" />
      </span>
      <span class="brand-title">灵绘</span>
      <span class="brand-en">LingCanvas</span>
    </RouterLink>

    <RouterLink to="/create" class="sidebar-new-btn">
      <PhPlus :size="15" weight="bold" aria-hidden="true" />
      <span>新建创作</span>
    </RouterLink>

    <nav class="sidebar-nav">
      <RouterLink
        v-for="item in navItems"
        :key="item.name"
        :to="item.to"
        class="sidebar-link"
        :class="{ active: isNavActive(item.name) }"
        :aria-current="isNavActive(item.name) ? 'page' : undefined"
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
      <RouterLink to="/" class="sidebar-link subtle" title="查看欢迎介绍页">
        <PhHouseSimple :size="17" />
        <span>产品介绍</span>
      </RouterLink>

      <div class="sidebar-account">
        <template v-if="authStore.isLoggedIn">
          <RouterLink to="/space" class="sidebar-user">
            <span class="user-avatar">{{ userInitial }}</span>
            <span class="user-label tabular-nums">{{ authStore.session?.maskedLabel }}</span>
          </RouterLink>
          <RouterLink to="/credits" class="sidebar-credits tabular-nums">
            <span v-if="showBalanceSkeleton" class="skeleton mini-sk" />
            <template v-else>{{ creditsStore.balance!.available }} 点</template>
          </RouterLink>
        </template>
        <button v-else type="button" class="btn btn-primary btn-sm btn-block" @click="handleLoginClick">
          登录灵绘
        </button>
      </div>
    </div>
  </aside>

  <!-- Desktop Slim Studio Icon Rail (58px Recraft-style rail on canvas/proofing routes) -->
  <nav v-else-if="!simplified && isStudioRail" class="slim-rail" aria-label="工作台快捷导航">
    <RouterLink to="/plaza" class="slim-brand" title="返回发现广场" aria-label="灵绘发现广场">
      <span class="brand-badge" aria-hidden="true">
        <img :src="'/mark.svg'" alt="" width="18" height="18" />
      </span>
      <span class="slim-word">灵绘</span>
    </RouterLink>

    <div class="slim-links">
      <RouterLink
        v-for="item in navItems"
        :key="item.name"
        :to="item.to"
        class="slim-item"
        :class="{ active: isNavActive(item.name) }"
        :title="item.label"
        :aria-label="item.label"
        :aria-current="isNavActive(item.name) ? 'page' : undefined"
      >
        <component :is="item.icon" :size="19" :weight="isNavActive(item.name) ? 'fill' : 'regular'" />
      </RouterLink>
    </div>

    <RouterLink to="/" class="slim-item slim-home" title="产品介绍" aria-label="产品介绍">
      <PhHouseSimple :size="18" />
    </RouterLink>
  </nav>

  <!-- Clean Minimal Top Utility Header -->
  <header class="topbar" :class="{ simplified, 'studio-top': isStudioRail }">
    <div class="topbar-inner">
      <div class="topbar-left">
        <RouterLink
          to="/plaza"
          class="brand-link"
          :class="{ 'mobile-brand-only': !simplified }"
          aria-label="灵绘发现广场"
        >
          <span class="brand-badge" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="18" height="18" />
          </span>
          <span class="brand-name">灵绘</span>
          <span v-if="simplified" class="brand-sub">LingCanvas</span>
        </RouterLink>
        <span v-if="!simplified && isStudioRail" class="topbar-crumb">{{ currentCrumb }}</span>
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
            <RouterLink to="/credits" class="wallet-link" :class="{ sale: catalog.featuredCampaign }">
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
                <PhCaretDown :size="12" class="desktop-only" aria-hidden="true" />
              </button>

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
            </div>
          </template>
        </template>
      </div>
    </div>
  </header>
</template>

<style scoped>
.brand-badge {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: #18181b;
  display: inline-grid;
  place-items: center;
  padding: 3px;
  flex-shrink: 0;
}

/* 216px Lovart-style Light Sidebar */
.light-sidebar {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--sidebar-width);
  z-index: var(--z-rail);
  background: var(--bg-sidebar);
  border-right: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  padding: 16px 12px 14px;
  overflow-y: auto;
}

.sidebar-brand {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 8px 16px;
  color: var(--text-primary);
}

.brand-title {
  font-size: 16px;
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
  height: 38px;
  margin-bottom: 14px;
  border-radius: 10px;
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-primary);
  font-size: 13.5px;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(24, 24, 27, 0.04);
  transition: background-color var(--transition-fast), border-color var(--transition-fast);
}

.sidebar-new-btn:hover {
  background: var(--bg-subtle);
  border-color: var(--border-strong);
}

.sidebar-nav {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.sidebar-link {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 38px;
  padding: 0 10px;
  border-radius: 9px;
  color: var(--text-secondary);
  font-size: 13.5px;
  font-weight: 500;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.sidebar-link:hover {
  background: #eceef1;
  color: var(--text-primary);
}

.sidebar-link.active {
  background: #e6e8ec;
  color: var(--text-primary);
  font-weight: 650;
}

.sidebar-link.subtle {
  color: var(--text-muted);
  font-size: 13px;
}

.sidebar-badge {
  margin-left: auto;
  min-width: 20px;
  padding: 1px 6px;
  border-radius: var(--radius-pill);
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  font-size: 11px;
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

.sidebar-account {
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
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
  width: 22px;
  height: 22px;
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

.mini-sk {
  width: 34px;
  height: 12px;
}

/* 58px Recraft-style Slim Studio Icon Rail */
.slim-rail {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--rail-width);
  z-index: var(--z-rail);
  background: var(--bg-rail);
  border-right: 1px solid var(--border-default);
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 12px 0;
  gap: 6px;
  overflow-y: auto;
}

.slim-brand {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  margin-bottom: 10px;
}

.slim-word {
  font-size: 11px;
  font-weight: 650;
  color: var(--text-primary);
}

.slim-links {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 5px;
}

.slim-item {
  width: 38px;
  height: 38px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  color: var(--text-secondary);
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.slim-item:hover {
  background: var(--bg-subtle);
  color: var(--text-primary);
}

.slim-item.active {
  background: #eceef1;
  color: var(--text-primary);
}

.slim-home {
  margin-top: auto;
}

/* Minimal Clean Top Bar */
.topbar {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  height: var(--nav-height);
  background: rgba(255, 255, 255, 0.92);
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
  gap: 14px;
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: 12px;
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

.topbar-crumb {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-secondary);
  white-space: nowrap;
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
  min-height: 34px;
  padding: 0 10px;
  border-radius: var(--radius-sm);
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
  border-radius: var(--radius-pill);
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  font-size: 11px;
  font-weight: 700;
  text-align: center;
}

.wallet-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 34px;
  padding: 0 11px;
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  transition: background-color var(--transition-fast), border-color var(--transition-fast);
}

.wallet-link:hover {
  background: var(--bg-subtle);
  border-color: var(--border-strong);
}

.deal-tag {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--tone-success-bg);
  border: 1px solid var(--tone-success-border);
  color: var(--tone-success-text);
  font-size: 11px;
  font-weight: 700;
}

.frozen-chip {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--tone-warning-bg);
  color: var(--tone-warning-text);
}

.balance-skeleton {
  width: 44px;
  height: 13px;
}

.inbox-link {
  position: relative;
  min-width: 34px;
  padding: 0 8px;
}

.inbox-count {
  position: absolute;
  top: 2px;
  right: 1px;
  min-width: 16px;
  padding: 0 4px;
  border-radius: 99px;
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  font-size: 10px;
  font-weight: 700;
  line-height: 16px;
  text-align: center;
}

.account-wrap {
  position: relative;
}

.account-trigger {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 34px;
  padding: 0 9px 0 6px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 550;
}

.account-trigger:hover {
  background: var(--bg-subtle);
  border-color: var(--border-strong);
}

.account-dropdown {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  min-width: 192px;
  padding: 6px;
  border-radius: var(--radius-md);
  background: var(--bg-surface);
  color: var(--text-primary);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
  z-index: var(--z-modal);
}

.dropdown-header {
  padding: 8px 10px;
}

.dropdown-phone {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
}

.dropdown-divider {
  height: 1px;
  margin: 5px 0;
  background: var(--border-subtle);
}

.dropdown-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-primary);
  font-size: 13px;
  text-align: left;
  transition: background-color var(--transition-fast);
}

.dropdown-item:hover {
  background: var(--bg-subtle);
}

.dropdown-item.danger {
  color: var(--tone-danger-text);
}

@media (max-width: 960px) {
  .light-sidebar,
  .slim-rail {
    display: none;
  }

  .brand-link.mobile-brand-only {
    display: inline-flex;
  }

  .topbar-crumb {
    display: none;
  }
}

@media (max-width: 768px) {
  .action-label,
  .desktop-only,
  .frozen-chip {
    display: none;
  }

  .topbar-right {
    gap: 6px;
  }

  .header-action,
  .wallet-link,
  .account-trigger {
    min-height: 38px;
  }
}
</style>
