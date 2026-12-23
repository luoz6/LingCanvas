<script setup lang="ts">
import { PhArrowLeft, PhCompass, PhSparkle } from '@phosphor-icons/vue'
</script>

<template>
  <main class="page-container not-found">
    <section class="panel not-found-card">
      <span class="status-badge info tabular-nums">404 · 画布未找到</span>
      <h1 class="page-title">这一页暂时是空白画布</h1>
      <p class="page-subtitle">
        你访问的页面可能已移动或链接拼写有误，可以从应用广场或灵感社区继续探索。
      </p>
      <div class="nf-actions">
        <RouterLink to="/plaza" class="btn btn-primary">
          <PhArrowLeft :size="16" /> 返回应用广场
        </RouterLink>
        <RouterLink to="/explore" class="btn btn-secondary">
          <PhCompass :size="16" /> 逛逛灵感社区
        </RouterLink>
        <RouterLink to="/create" class="btn btn-ghost">
          <PhSparkle :size="16" /> 开始创作
        </RouterLink>
      </div>
    </section>
  </main>
</template>

<style scoped>
.not-found {
  display: grid;
  place-items: center;
  min-height: 62dvh;
}

.not-found-card {
  width: min(560px, 100%);
  padding: 40px 32px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 14px;
}

.nf-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 8px;
}
</style>
