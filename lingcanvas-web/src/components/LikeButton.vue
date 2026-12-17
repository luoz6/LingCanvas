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
.like { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-height: 38px;
  border-radius: 24px; padding: 0 12px; background: #101125a6; backdrop-filter: blur(12px);
  border: 1px solid #ffffff35; color: white; font-size: 13px; font-weight: 600; font-variant-numeric: tabular-nums; }
.like[aria-pressed=true], .like:hover { background: #fff5f7; color: #c3204b; }
.like[aria-pressed=true] svg { color: #ee3158; }
.like:focus-visible { outline: 3px solid white; box-shadow: 0 0 0 6px #443d98; }
.like:disabled { cursor: progress; }
@media (prefers-reduced-motion: no-preference) {
  .like { transition: transform .18s, background .18s, color .18s; }
  .like:active { transform: scale(.92); }
  .like[aria-pressed=true] svg { animation: beat .36s var(--ease-out); }
}
@keyframes beat { 0% { transform: scale(.65); } 45% { transform: scale(1.33) rotate(-10deg); } }
@media (max-width: 700px) { .like { padding: 0 8px; gap: 3px; font-size: 12px; } }
</style>
