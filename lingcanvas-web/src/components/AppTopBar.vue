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
const isPlaza = computed(() => route.name === 'plaza')
const isCreateRoute = computed(() => route.name === 'create')
const isBatchRoute = computed(() => route.name === 'batch-detail')
const accountMenuOpen = ref(false)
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
  { templateId: '1002', title: '灵感插画', cover: '/samples/styles/collage.webp' },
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

function openNewCreation(): void {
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
  <!-- Desktop Browse Sidebar (216px V2 Calm Light Sidebar) -->
  <aside v-if="!simplified && !isStudioRail" class="light-sidebar" aria-label="主导航">
    <RouterLink to="/plaza" class="sidebar-brand" aria-label="灵绘发现广场">
      <span class="brand-badge" aria-hidden="true">
        <img :src="'/mark.svg'" alt="" width="18" height="18" />
      </span>
      <span class="brand-title">灵绘</span>
      <span class="brand-en">LingCanvas</span>
    </RouterLink>

    <button type="button" class="sidebar-new-btn" @click="openNewCreation">
      <PhPlus :size="15" weight="bold" aria-hidden="true" />
      <span>新建创作</span>
    </button>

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

  <!-- Desktop 78px V2 Labeled Slim Studio Rail (canvas & batch proofing routes) -->
  <nav v-else-if="!simplified && isStudioRail" class="slim-rail" aria-label="工作台快捷导航">
    <RouterLink to="/plaza" class="slim-brand" title="返回发现广场" aria-label="灵绘发现广场">
      <span class="brand-badge" aria-hidden="true">
        <img :src="'/mark.svg'" alt="" width="18" height="18" />
      </span>
    </RouterLink>

    <button type="button" class="slim-new-btn" title="新建创作" aria-label="新建创作" @click="openNewCreation">
      <PhPlus :size="16" weight="bold" aria-hidden="true" />
      <span>新建创作</span>
    </button>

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
        <component :is="item.icon" :size="18" :weight="isNavActive(item.name) ? 'fill' : 'regular'" />
        <span class="slim-label">{{ item.railLabel }}</span>
      </RouterLink>
    </div>

    <RouterLink to="/" class="slim-item slim-home" title="产品介绍" aria-label="产品介绍">
      <PhHouseSimple :size="17" />
      <span class="slim-label">产品介绍</span>
    </RouterLink>
  </nav>

  <!-- V2 Clean Context-Aware Top Utility Bar -->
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

        <template v-if="!simplified">
          <RouterLink v-if="!isPlaza" to="/plaza" class="go-home-link">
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

          <RouterLink v-else-if="!isPlaza" to="/create" class="top-act-btn desktop-only-act">
            <PhPaintBrushBroad :size="15" aria-hidden="true" />
            <span>回画布</span>
          </RouterLink>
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

  <!-- V2 Global Theme Chooser Modal (+ 新建创作) -->
  <Teleport to="body">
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

/* 216px V2 Calm Light Sidebar */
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
}

.sidebar-brand {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 2px 6px 18px;
  color: var(--text-primary);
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
  height: 41px;
  margin-bottom: 14px;
  border-radius: 11px;
  border: 0;
  background: #1a1a1e;
  color: #ffffff;
  font-size: 13.5px;
  font-weight: 600;
  transition: background-color var(--transition-fast), transform var(--transition-fast);
}

.sidebar-new-btn:hover {
  background: #323236;
}

.sidebar-nav {
  display: flex;
  flex-direction: column;
  gap: 4px;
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
  transition: background-color var(--transition-fast), color var(--transition-fast), box-shadow var(--transition-fast);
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

.mini-sk {
  width: 34px;
  height: 12px;
}

/* 78px V2 Labeled Slim Studio Rail */
.slim-rail {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--rail-width);
  z-index: var(--z-rail);
  background: var(--bg-rail);
  border-right: 1px solid #eeeef0;
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 14px 6px 12px;
  gap: 4px;
  overflow-y: auto;
}

.slim-brand {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 2px 0 10px;
}

.slim-new-btn {
  width: 100%;
  padding: 8px 2px;
  margin-bottom: 4px;
  border: 0;
  border-radius: 11px;
  background: #1a1a1e;
  color: #ffffff;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  font-size: 10.5px;
  font-weight: 600;
  transition: background-color var(--transition-fast);
}

.slim-new-btn:hover {
  background: #323236;
}

.slim-links {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
}

.slim-item {
  width: 100%;
  padding: 8px 2px;
  border-radius: 11px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  color: #50515a;
  transition: background-color var(--transition-fast), color var(--transition-fast), box-shadow var(--transition-fast);
}

.slim-label {
  font-size: 10.5px;
  line-height: 1.2;
  white-space: nowrap;
}

.slim-item:hover {
  background: #eeefef;
  color: var(--text-primary);
}

.slim-item.active {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 6px rgba(37, 39, 41, 0.08);
}

.slim-home {
  margin-top: auto;
}

@media (max-height: 700px) and (min-width: 961px) {
  .slim-item,
  .slim-new-btn {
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
  padding: 7px 11px;
  border-radius: 10px;
  border: 0;
  background: #f4f5f4;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 550;
  white-space: nowrap;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.top-act-btn:hover {
  background: #e9f0ee;
  color: #146450;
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
  padding: 0 13px;
  border-radius: var(--radius-pill);
  background: #f3f4f4;
  border: 1px solid transparent;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  transition: background-color var(--transition-fast), border-color var(--transition-fast);
}

.wallet-link:hover {
  background: #e9ebeb;
}

.deal-tag {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--tone-success-bg);
  color: var(--tone-success-text);
  font-size: 11px;
  font-weight: 700;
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
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 12.5px;
  font-weight: 600;
}

.account-trigger:hover {
  background: var(--bg-subtle);
}

.account-dropdown {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  width: 212px;
  padding: 6px;
  border-radius: 14px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-modal);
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
  .light-sidebar,
  .slim-rail {
    display: none;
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
