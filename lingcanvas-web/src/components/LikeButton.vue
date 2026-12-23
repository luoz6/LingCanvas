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
.like {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  min-height: 32px;
  padding: 0 10px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  border: 1px solid rgba(24, 24, 27, 0.08);
  border-radius: var(--radius-pill);
  color: var(--text-primary);
  font-size: 12px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.1);
  -webkit-tap-highlight-color: transparent;
}
.like svg { filter: none; }
.like[aria-pressed=true] {
  color: #be123c;
  border-color: rgba(225, 29, 72, 0.25);
}
.like[aria-pressed=true] svg { color: #e11d48; }
@media (hover: hover) {
  .like:not(:disabled):hover { background: #ffffff; }
  .like:not(:disabled):hover svg { color: #e11d48; }
}
.like:focus-visible { outline: 2px solid var(--brand-primary); outline-offset: 2px; }
.like:disabled { cursor: progress; }
@media (prefers-reduced-motion: no-preference) {
  .like { transition: transform 0.18s, background-color 0.16s; }
  .like:active { transform: scale(0.92); }
  .like[aria-pressed=true] svg { animation: beat 0.36s var(--ease-out); }
}
@keyframes beat { 0% { transform: scale(0.65); } 45% { transform: scale(1.33) rotate(-10deg); } }
@media (prefers-reduced-transparency: reduce) {
  .like {
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
    background: var(--bg-surface);
  }
}
@media (max-width: 700px) { .like { padding: 0 7px; gap: 3px; font-size: 11.5px; } }
</style>
