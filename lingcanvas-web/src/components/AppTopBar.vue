<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhBell, PhCaretDown, PhCoins, PhSignOut, PhSparkle, PhUserCircle } from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useCreditsStore } from '@/stores/credits'
import { useUiStore } from '@/stores/ui'
import { useInboxStore } from '@/stores/inbox'
import { fetchOpsIdentity } from '@/api/ops'

const authStore = useAuthStore()
const creditsStore = useCreditsStore()
const uiStore = useUiStore()
const inbox = useInboxStore()
const route = useRoute()
const router = useRouter()

const simplified = computed(() => Boolean(route.meta.simplifiedHeader))
const accountMenuOpen = ref(false)
const canViewOps = ref(false)
const canReviewOps = ref(false)
const canAuditOps = ref(false)
const canReconcileOps = ref(false)
const menuRef = ref<HTMLElement | null>(null)

watch([() => authStore.session, accountMenuOpen, simplified], ([session, open, simple], _, onCleanup) => {
  canViewOps.value = false
  canReviewOps.value = false
  canAuditOps.value = false
  canReconcileOps.value = false
  if (!session || !open || simple) return
  const request = new AbortController()
  onCleanup(() => request.abort())
  void fetchOpsIdentity(request.signal).then(identity => {
    if (!request.signal.aborted && authStore.session === session) {
      canViewOps.value = identity.roles.some(grant => grant.role === 'VIEWER')
      canReviewOps.value = identity.roles.some(grant => grant.role === 'REVIEWER')
      canAuditOps.value = identity.roles.some(grant => grant.role === 'AUDITOR')
      canReconcileOps.value = identity.roles.some(grant => grant.role === 'FINANCE')
    }
  }).catch(() => {
    // A forbidden or unavailable profile leaves the operator link hidden.
  })
}, { flush: 'sync' })

const navItems = [
  { name: 'plaza', to: '/', label: '应用广场' },
  { name: 'explore', to: '/explore', label: '灵感社区' },
  { name: 'create', to: '/create', label: '创作' },
  { name: 'library', to: '/library', label: '任务与作品' },
  { name: 'favorites', to: '/favorites', label: '我的收藏' }
]

const showBalanceSkeleton = computed(
  () => creditsStore.balanceLoading || creditsStore.balance === null
)

function isNavActive(name: string): boolean {
  if (name === 'explore' && route.name === 'explore-post') return true
  if (name === 'library' && route.name === 'work-detail') return true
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
  <header class="topbar" :class="{ simplified }">
    <div class="topbar-inner">
      <div class="topbar-left">
        <RouterLink to="/" class="brand-link" aria-label="灵绘首页">
          <span class="brand-mark" aria-hidden="true">
            <svg width="24" height="24" viewBox="0 0 24 24" fill="none">
              <rect x="2" y="2" width="20" height="20" rx="6" fill="#5145CD" />
              <rect x="6.5" y="6.5" width="6.5" height="6.5" rx="1.5" fill="#FFFFFF" />
              <circle cx="15.5" cy="15.5" r="2.75" fill="#C7C2F7" />
            </svg>
          </span>
          <span class="brand-name">灵绘</span>
          <span v-if="!simplified" class="brand-en">LingCanvas</span>
        </RouterLink>

        <nav v-if="!simplified" class="desktop-nav" aria-label="主导航">
          <RouterLink
            v-for="item in navItems"
            :key="item.name"
            :to="item.to"
            class="nav-link"
            :class="{ active: isNavActive(item.name) }"
          >
            {{ item.label }}
          </RouterLink>
        </nav>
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
          <RouterLink v-else to="/favorites" class="btn btn-ghost btn-sm tabular-nums">
            {{ authStore.session?.maskedLabel }}
          </RouterLink>
        </template>

        <template v-else>
          <template v-if="!authStore.isLoggedIn">
            <RouterLink to="/credits" class="nav-link desktop-only">算力套餐</RouterLink>
            <button type="button" class="btn btn-primary btn-sm" @click="handleLoginClick">
              登录
            </button>
          </template>

          <template v-else>
            <RouterLink to="/credits" class="credits-pill" aria-label="进入算力中心">
              <PhCoins :size="16" weight="duotone" class="credits-icon" />
              <span v-if="showBalanceSkeleton" class="skeleton balance-skeleton" />
              <template v-else>
                <span class="tabular-nums">可用 {{ creditsStore.balance!.available }} 点</span>
                <span v-if="creditsStore.balance!.frozen > 0" class="frozen-chip tabular-nums">
                  冻结 {{ creditsStore.balance!.frozen }}
                </span>
              </template>
            </RouterLink>

            <RouterLink to="/messages" class="inbox-link btn btn-ghost btn-sm"
              :aria-label="inbox.unreadCount ? `消息，${inbox.unreadCount} 条未读` : '消息'">
              <PhBell :size="19" aria-hidden="true" />
              <span v-if="inbox.unreadCount" class="inbox-count" aria-hidden="true">
                {{ inbox.unreadCount > 99 ? '99+' : inbox.unreadCount }}
              </span>
            </RouterLink>

            <div ref="menuRef" class="account-wrap">
              <button
                type="button"
                class="account-trigger"
                :aria-expanded="accountMenuOpen"
                @click="accountMenuOpen = !accountMenuOpen"
              >
                <PhUserCircle :size="20" weight="duotone" />
                <span class="account-phone desktop-only tabular-nums">
                  {{ authStore.session?.maskedLabel }}
                </span>
                <PhCaretDown :size="14" class="desktop-only" />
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
                  @click="() => { accountMenuOpen = false; router.push('/library') }"
                >
                  <span>任务与作品</span>
                </button>
                <button v-if="canViewOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops') }">
                  <span>运营看板</span>
                </button>
                <button v-if="canViewOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops/tasks') }">
                  <span>任务排查</span>
                </button>
                <button v-if="canViewOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops/channels') }">
                  <span>渠道管理</span>
                </button>
                <button v-if="canAuditOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops/audit') }">
                  <span>操作审计</span>
                </button>
                <button v-if="canReconcileOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops/reconciliation') }">
                  <span>运营对账</span>
                </button>
                <button v-if="canReviewOps" type="button" class="dropdown-item"
                  @click="() => { accountMenuOpen = false; router.push('/ops/reviews') }">
                  <span>内容审核</span>
                </button>
                <div class="dropdown-divider" />
                <button type="button" class="dropdown-item danger" @click="handleLogout">
                  <PhSignOut :size="16" />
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
.inbox-link { position: relative; min-width: 36px; min-height: 36px; padding: 4px; display: inline-grid; place-items: center; }
.inbox-count { position: absolute; top: -2px; right: -4px; min-width: 15px; padding-inline: 3px; border-radius: 20px;
  background: var(--brand-primary); color: white; font-size: 10px; line-height: 15px; text-align: center; }
.topbar {
  position: sticky;
  top: 0;
  z-index: 200;
  height: var(--nav-height);
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(8px);
  border-bottom: 1px solid var(--border-subtle);
}

.topbar-inner {
  height: 100%;
  max-width: var(--container-max);
  margin: 0 auto;
  padding: 0 var(--space-6);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  min-width: 0;
}

.brand-link {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.brand-name {
  font-size: 17px;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--text-primary);
}

.brand-en {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 500;
  letter-spacing: 0.02em;
}

.desktop-nav {
  display: flex;
  align-items: center;
  gap: 4px;
}

.nav-link {
  padding: 8px 12px;
  border-radius: var(--radius-md);
  font-size: 14px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.nav-link:hover {
  background: var(--bg-canvas);
  color: var(--text-primary);
}

.nav-link.active {
  background: var(--brand-soft);
  color: var(--brand-soft-text);
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.credits-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 36px;
  padding: 0 12px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
  white-space: nowrap;
  transition: border-color var(--transition-fast), background-color var(--transition-fast);
}

.credits-pill:hover {
  border-color: var(--brand-soft-border);
  background: var(--brand-soft);
  color: var(--brand-soft-text);
}

.credits-icon {
  color: var(--brand-primary);
}

.balance-skeleton {
  width: 68px;
  height: 14px;
}

.frozen-chip {
  padding: 1px 6px;
  border-radius: var(--radius-pill);
  background: var(--tone-warning-bg);
  color: var(--tone-warning-text);
  font-size: 11px;
}

.account-wrap {
  position: relative;
}

.account-trigger {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 36px;
  padding: 0 10px;
  border-radius: var(--radius-md);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 500;
}

.account-trigger:hover {
  background: var(--bg-canvas);
  color: var(--text-primary);
}

.account-dropdown {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  width: 248px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-modal);
  padding: 8px;
  z-index: 300;
}

.dropdown-header {
  padding: 8px 10px;
}

.dropdown-phone {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}

.dropdown-divider {
  height: 1px;
  background: var(--border-subtle);
  margin: 6px 0;
}

.dropdown-item {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 10px;
  border: none;
  border-radius: var(--radius-md);
  background: transparent;
  font-size: 13px;
  color: var(--text-primary);
  text-align: left;
}

.dropdown-item:hover {
  background: var(--bg-canvas);
}

.dropdown-item.danger {
  justify-content: flex-start;
  color: var(--tone-danger-text);
}

@media (max-width: 768px) {
  .topbar-inner {
    padding: 0 var(--space-4);
  }

  .desktop-nav,
  .desktop-only,
  .brand-en {
    display: none;
  }

  .credits-pill {
    min-height: 36px;
    padding: 0 10px;
    font-size: 12px;
  }
}
</style>
