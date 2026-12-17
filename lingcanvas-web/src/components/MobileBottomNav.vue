<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { PhSquaresFour, PhPaintBrushBroad, PhImagesSquare, PhBookmarkSimple, PhCompass } from '@phosphor-icons/vue'

const route = useRoute()
const hidden = computed(() => Boolean(route.meta.simplifiedHeader))

const tabs = [
  { name: 'plaza', to: '/', label: '广场', icon: PhSquaresFour },
  { name: 'explore', to: '/explore', label: '灵感', icon: PhCompass },
  { name: 'create', to: '/create', label: '创作', icon: PhPaintBrushBroad },
  { name: 'library', to: '/library', label: '作品', icon: PhImagesSquare },
  { name: 'favorites', to: '/favorites', label: '收藏', icon: PhBookmarkSimple }
]

function isActive(name: string): boolean {
  if (name === 'explore' && route.name === 'explore-post') return true
  if (name === 'library' && route.name === 'work-detail') return true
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
    z-index: 200;
    display: grid;
    grid-template-columns: repeat(5, 1fr);
    min-height: var(--mobile-tab-height);
    padding-bottom: env(safe-area-inset-bottom);
    background: rgba(255, 255, 255, 0.96);
    backdrop-filter: blur(8px);
    border-top: 1px solid var(--border-subtle);
  }

  .tab-item {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 3px;
    min-height: 52px;
    font-size: 11px;
    font-weight: 500;
    color: var(--text-muted);
  }

  .tab-item.active {
    color: var(--brand-primary);
  }
}
</style>
