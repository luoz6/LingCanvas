<script setup lang="ts">
import { ref, watch } from 'vue'

const props = defineProps<{ src: string; title: string; width: number; height: number; eager?: boolean }>()
const failed = ref(false)
const attempt = ref(0)
watch(() => props.src, () => { failed.value = false; attempt.value = 0 })

function retry(): void {
  attempt.value++
  failed.value = false
}
</script>

<template>
  <div class="community-thumbnail" :style="{ aspectRatio: width + ' / ' + height }">
    <div v-if="failed" class="thumbnail-error" role="status">
      <span>缩略图加载失败</span>
      <button type="button" class="btn btn-secondary btn-sm" @click="retry">重试图片</button>
    </div>
    <img v-else :key="attempt" :src="src" :width="width" :height="height" :alt="title"
      :loading="eager ? 'eager' : 'lazy'" decoding="async" @error="failed = true" />
  </div>
</template>

<style scoped>
.community-thumbnail { background: var(--bg-surface-soft, #f3f4f8); overflow: hidden; }
.community-thumbnail img { display: block; width: 100%; height: 100%; object-fit: contain; }
.thumbnail-error { height: 100%; display: grid; align-content: center; justify-items: center; gap: 8px;
  padding: 12px; text-align: center; color: var(--text-secondary); font-size: 13px; }
</style>
