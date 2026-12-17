<script setup lang="ts">
import { onMounted, onScopeDispose, ref } from 'vue'
import { PhArrowRight } from '@phosphor-icons/vue'
import { listTemplates } from '@/api/templates'
import type { CreationTemplate } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{ compact?: boolean }>()
const templates = ref<CreationTemplate[]>([])
const loading = ref(true)
const error = ref('')
let request: AbortController | undefined

async function load(): Promise<void> {
  request?.abort()
  const current = new AbortController()
  request = current
  loading.value = true
  error.value = ''
  try {
    const result = await listTemplates(current.signal)
    if (!current.signal.aborted) templates.value = result.items
  } catch (err) {
    if (!current.signal.aborted) error.value = formatApiErrorMessage(err, '暂时无法加载模板。')
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

onMounted(load)
onScopeDispose(() => request?.abort())
</script>

<template>
  <section class="template-gallery" aria-label="创作模板">
    <header v-if="props.compact" class="gallery-heading">
      <h2>创作模板</h2>
      <RouterLink to="/templates" class="gallery-link">查看全部 <PhArrowRight :size="16" /></RouterLink>
    </header>
    <div v-if="loading" class="panel gallery-state" role="status">正在加载创作模板…</div>
    <div v-else-if="error" class="notice-banner danger gallery-state" role="alert">
      <span>{{ error }}</span>
      <button class="btn btn-secondary btn-sm" type="button" @click="load">重新加载</button>
    </div>
    <div v-else-if="!templates.length" class="panel gallery-state" role="status">当前没有可用模板。</div>
    <div v-else class="gallery-grid">
      <article v-for="template in templates" :key="template.templateId" class="template-card panel">
        <div class="template-media">
          <img :src="template.cover" :alt="template.example.description" loading="lazy" />
          <span class="sample-label">{{ template.example.source === 'WAN_SAMPLE' ? '真实模型样例' : '演示示例' }}</span>
        </div>
        <div class="template-copy">
          <h3>{{ template.title }}</h3>
          <p>{{ template.example.description }}</p>
          <ul class="style-list" aria-label="可选风格">
            <li v-for="style in template.styles" :key="style.key">{{ style.label }}</li>
          </ul>
          <RouterLink class="btn btn-secondary template-action"
            :to="{ path: '/create', query: { templateId: template.templateId } }">
            使用{{ template.title }}模板 <PhArrowRight :size="16" aria-hidden="true" />
          </RouterLink>
        </div>
      </article>
    </div>
  </section>
</template>

<style scoped>
.template-gallery { margin-block: 24px; }
.gallery-heading { display: flex; justify-content: space-between; align-items: baseline; gap: 12px; margin-bottom: 12px; }
.gallery-heading h2 { font-size: 1.35rem; margin: 0; }
.gallery-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.gallery-state { padding: 16px; display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.gallery-link, .template-action { display: inline-flex; align-items: center; gap: 8px; }
.template-card { display: grid; grid-template-columns: minmax(110px, 37%) minmax(0, 1fr); overflow: hidden; }
.template-media { position: relative; min-height: 180px; }
.template-media img { width: 100%; height: 100%; object-fit: cover; position: absolute; inset: 0; }
.sample-label { position: absolute; left: 10px; bottom: 10px; background: #17211c; color: #fff; padding: 3px 8px; border-radius: 4px; font-size: .75rem; }
.template-copy { padding: clamp(14px, 3vw, 22px); min-width: 0; }
.template-copy h3 { margin: 0 0 6px; font-size: 1.1rem; }
.template-copy p { margin: 0 0 12px; }
.style-list { display: flex; flex-wrap: wrap; gap: 5px 12px; padding: 0; margin: 0 0 14px; list-style: none; font-size: .82rem; }
@media (max-width: 870px) { .gallery-grid { grid-template-columns: 1fr; } }
@media (max-width: 420px) {
  .template-card { grid-template-columns: 1fr; }
  .template-media { min-height: 130px; }
}
</style>
