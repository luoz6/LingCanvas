<script setup lang="ts">
import { PhHeart } from '@phosphor-icons/vue'
defineProps<{ liked: boolean; count: number; title: string }>()
</script>

<template>
  <button type="button" class="like" :aria-pressed="liked" :title="liked ? '取消点赞' : '点赞'"
    :aria-label="(liked ? '取消点赞' : '点赞') + '，' + title + '，' + count + ' 赞'">
    <PhHeart :size="19" :weight="liked ? 'fill' : 'bold'" />{{ count > 9999 ? (count / 10000).toFixed(1) + '万' : count }}
  </button>
</template>

<style scoped>
.like { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-height: 42px;
  padding: 0 8px; background: transparent; border: 0; border-radius: 10px; color: white;
  text-shadow: 0 1px 4px #08091fcc; font-size: 13px; font-weight: 600; font-variant-numeric: tabular-nums;
  -webkit-tap-highlight-color: transparent; }
.like svg { filter: drop-shadow(0 1px 3px #08091fa6); }
.like[aria-pressed=true] svg { color: #ff3c64; }
@media (hover: hover) { .like:not(:disabled):hover svg { color: #ff5576; } }
.like:focus-visible { outline: 2px solid #ad9aff; }
.like:disabled { cursor: progress; }
@media (prefers-reduced-motion: no-preference) {
  .like { transition: transform .18s; }
  .like:active { transform: scale(.92); }
  .like[aria-pressed=true] svg { animation: beat .36s var(--ease-out); }
}
@keyframes beat { 0% { transform: scale(.65); } 45% { transform: scale(1.33) rotate(-10deg); } }
@media (max-width: 700px) { .like { padding: 0 5px; gap: 3px; font-size: 12px; } }
</style>
