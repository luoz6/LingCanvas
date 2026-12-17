<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PhArrowsClockwise, PhWarningCircle } from '@phosphor-icons/vue'
import { useMediaStore } from '@/stores/media'

const MAX_AUTO_DECODE_RETRIES = 1

const props = withDefaults(
  defineProps<{
    assetId: string
    alt?: string
    fit?: 'contain' | 'cover'
    compact?: boolean
  }>(),
  {
    alt: '创作作品',
    fit: 'contain',
    compact: false
  }
)

const mediaStore = useMediaStore()
const entry = computed(() => mediaStore.getEntry(props.assetId))
const autoDecodeRetries = ref(0)

watch(
  () => props.assetId,
  (id) => {
    autoDecodeRetries.value = 0
    if (id) {
      void mediaStore.ensureLoaded(id)
    }
  },
  { immediate: true }
)

function handleManualRetry(): void {
  autoDecodeRetries.value = 0
  if (props.assetId) {
    void mediaStore.ensureLoaded(props.assetId, true)
  }
}

function handleImageDecodeError(): void {
  if (!props.assetId) return
  // P2-3: Bound automatic retries on image decode failure; stop and wait for manual retry
  if (autoDecodeRetries.value < MAX_AUTO_DECODE_RETRIES) {
    autoDecodeRetries.value += 1
    void mediaStore.ensureLoaded(props.assetId, true)
    return
  }
  mediaStore.markDecodeError(props.assetId, '图片解码失败，请手动重试加载。')
}
</script>

<template>
  <div class="private-img-wrap" :class="{ compact }">
    <div v-if="entry.status === 'loading' || entry.status === 'idle'" class="private-img-loading">
      <span class="skeleton img-skeleton" />
    </div>

    <div v-else-if="entry.status === 'error'" class="private-img-error">
      <PhWarningCircle :size="compact ? 20 : 34" weight="duotone" class="error-icon" />
      <template v-if="!compact">
        <h3>图片暂时加载失败</h3>
        <p>{{ entry.errorMessage || '作品已安全保存，无需重新生成，也不会重复扣点。' }}</p>
        <button type="button" class="btn btn-secondary btn-sm" @click.stop="handleManualRetry">
          <PhArrowsClockwise :size="15" />
          <span>重新加载图片</span>
        </button>
      </template>
      <button v-else type="button" class="retry-mini" @click.stop="handleManualRetry">
        重试
      </button>
    </div>

    <img
      v-else-if="entry.objectUrl"
      :src="entry.objectUrl"
      :alt="alt"
      class="private-img"
      :class="fit"
      @error="handleImageDecodeError"
    />
  </div>
</template>

<style scoped>
.private-img-wrap {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--bg-surface);
  overflow: hidden;
}

.private-img-loading {
  width: 100%;
  height: 100%;
  display: flex;
}

.img-skeleton {
  width: 100%;
  height: 100%;
  border-radius: 0;
}

.private-img {
  width: 100%;
  height: 100%;
  display: block;
}

.private-img.contain {
  object-fit: contain;
}

.private-img.cover {
  object-fit: cover;
}

.private-img-error {
  padding: 20px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
}

.compact .private-img-error {
  padding: 6px;
  gap: 4px;
}

.private-img-error h3 {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-primary);
}

.private-img-error p {
  margin: 0 0 4px;
  font-size: 13px;
  color: var(--text-secondary);
}

.error-icon {
  color: var(--tone-danger-text);
}

.retry-mini {
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-sm);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 11px;
  padding: 2px 6px;
}
</style>
