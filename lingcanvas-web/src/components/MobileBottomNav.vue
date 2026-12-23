<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import {
  PhKanban,
  PhPaintBrushBroad,
  PhSquaresFour,
  PhUserCircle,
  PhWallet
} from '@phosphor-icons/vue'

const route = useRoute()
const hidden = computed(() => Boolean(route.meta.simplifiedHeader || route.meta.hideShell))

const tabs = [
  { name: 'plaza', to: '/plaza', label: '发现', icon: PhSquaresFour },
  { name: 'create', to: '/create', label: '创作', icon: PhPaintBrushBroad },
  { name: 'library', to: '/library', label: '任务', icon: PhKanban },
  { name: 'credits', to: '/credits', label: '算力', icon: PhWallet },
  { name: 'space', to: '/space', label: '我的', icon: PhUserCircle }
]

function isActive(name: string): boolean {
  if (name === 'create' && route.name === 'templates') return true
  if (name === 'library' && ['work-detail', 'batch-detail'].includes(String(route.name))) return true
  if (name === 'credits' && ['purchase-history', 'purchase-progress'].includes(String(route.name))) return true
  if (name === 'plaza' && ['explore', 'explore-post'].includes(String(route.name))) return true
  return route.name === name
}
</script>

<template>
  <nav v-if="!hidden" class="mobile-tabbar" aria-label="移动端主导航">
    <RouterLink
      v-for="tab in tabs"
      :key="tab.name"
      :to="tab.to"
      class="tab-item"
      :class="{ active: isActive(tab.name) }"
      :aria-current="isActive(tab.name) ? 'page' : undefined"
    >
      <component :is="tab.icon" :size="20" :weight="isActive(tab.name) ? 'fill' : 'regular'" />
      <span>{{ tab.label }}</span>
    </RouterLink>
  </nav>
</template>

<style scoped>
.mobile-tabbar {
  display: none;
}

@media (max-width: 768px) {
  .mobile-tabbar {
    position: fixed;
    left: 0;
    right: 0;
    bottom: 0;
    z-index: var(--z-mobile-nav);
    display: grid;
    grid-template-columns: repeat(5, 1fr);
    min-height: calc(var(--mobile-tab-height) + env(safe-area-inset-bottom));
    padding: 4px 6px env(safe-area-inset-bottom);
    background: rgba(255, 255, 255, 0.96);
    backdrop-filter: blur(12px);
    -webkit-backdrop-filter: blur(12px);
    border-top: 1px solid var(--border-default);
  }

  @media (prefers-reduced-transparency: reduce) {
    .mobile-tabbar {
      background: #ffffff;
      backdrop-filter: none;
      -webkit-backdrop-filter: none;
    }
  }

  .tab-item {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 3px;
    min-height: 50px;
    border-radius: 10px;
    font-size: 11px;
    font-weight: 550;
    color: var(--text-muted);
    transition: background-color var(--transition-fast), color var(--transition-fast);
  }

  .tab-item.active {
    color: var(--text-primary);
    background: var(--bg-subtle);
    font-weight: 650;
  }
}
</style>
