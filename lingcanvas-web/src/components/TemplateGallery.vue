<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from 'vue'
import { PhArrowRight, PhMagnifyingGlass, PhStack } from '@phosphor-icons/vue'
import { listTemplates } from '@/api/templates'
import type { CreationTemplate } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{ compact?: boolean }>()
const templates = ref<CreationTemplate[]>([])
const demoPrice = ref<number | null>()
const category = ref('全部')
const search = ref('')
const categories = computed(() => ['全部', ...new Set(templates.value.map(t => t.category || '其他'))])
const query = computed(() => search.value.trim().toLowerCase())
const matches = (text: string) => text.toLowerCase().includes(query.value)
function featuredStyles(t: CreationTemplate) {
  return t.styles.map(style => style.label)
    .sort((a, b) => Number(matches(b)) - Number(matches(a))).slice(0, 3).join(' · ')
}
const filtered = computed(() => {
  return templates.value.filter(t => (category.value === '全部' || (t.category || '其他') === category.value) &&
    [t.title,t.example.description, ...t.styles.map(style => style.label)].some(matches))
})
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
    if (!current.signal.aborted) {
      templates.value = result.items
      demoPrice.value = result.demoUnitCredits
    }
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
    <div v-if="loading" class="skeleton-grid" role="status" aria-label="正在加载创作模板">
      <div v-for="n in 8" :key="n" class="skeleton-card">
        <span class="skeleton skeleton-card-media" />
        <span class="skeleton skeleton-card-line" />
        <span class="skeleton skeleton-card-line short" />
      </div>
    </div>
    <div v-else-if="error" class="notice-banner danger gallery-state" role="alert">
      <span>{{ error }}</span>
      <button class="btn btn-secondary btn-sm" type="button" @click="load">重新加载</button>
    </div>
    <div v-else-if="!templates.length" class="panel gallery-state" role="status">当前没有可用模板。</div>
    <template v-else>
      <div class="controls">
        <div class="filters" role="group" aria-label="模板分类">
          <button v-for="name in categories" :key="name" type="button" :aria-pressed="name === category"
            @click="category = name">{{ name }}</button>
        </div>
        <label class="search">
          <PhMagnifyingGlass :size="18" />
          <input type="search" v-model="search" aria-label="搜索模板或风格" placeholder="搜索模板或风格" />
        </label>
      </div>
      <div v-if="!filtered.length" class="panel gallery-state" role="status">
        没找到匹配的模板
        <button type="button" class="btn btn-secondary btn-sm" @click="search = ''; category = '全部'">清空筛选</button>
      </div>
      <div v-else class="gallery-grid">
        <RouterLink v-for="t in filtered" :key="t.templateId" class="template-card panel"
          :to="{ path: '/create', query: { templateId: t.templateId } }">
          <div class="template-media">
            <img :src="t.cover" :alt="t.example.description" loading="lazy" />
            <span class="count"><PhStack :size="13" />{{ t.styles.length }} 种风格</span>
          </div>
          <div class="template-copy">
            <h3>{{ t.title }} <PhArrowRight :size="19" weight="bold" /></h3>
            <p :class="{ matched: query }">{{ featuredStyles(t) }}</p>
          </div>
        </RouterLink>
      </div>
      <div class="footnote">
        <span>共 {{ filtered.length }} 个模板 · {{ filtered.reduce((sum,t) => sum+t.styles.length,0) }} 种风格</span>
      </div>
    </template>
  </section>
</template>

<style scoped>
.template-gallery { margin-block: 24px; }
.gallery-heading,.controls,.footnote,.template-copy h3,.gallery-state {
  display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:12px;
}
.gallery-state { padding:16px; }
.gallery-heading h2 { margin:0 0 12px; }
.controls { margin-bottom:20px; }
.filters,.search,.count,.gallery-link { display:flex; align-items:center; gap:8px; }
.filters { flex-wrap:wrap; }
.filters button {
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550;
  min-height: 34px;
  padding: 0 14px;
  border-radius: var(--radius-pill);
  box-shadow: var(--btn-surface-shadow);
  transition: background 150ms var(--ease-out), color 150ms var(--ease-out), border-color 150ms var(--ease-out), box-shadow 150ms var(--ease-out), transform 130ms var(--ease-out);
}
.filters button:hover {
  color: var(--text-primary);
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  box-shadow: var(--btn-surface-shadow-hover);
}
.filters button:active { transform: scale(0.975); }
.filters button[aria-pressed=true] {
  background: var(--btn-primary-bg);
  border-color: #161619;
  color: var(--brand-on-primary);
  font-weight: 600;
  box-shadow: var(--btn-primary-shadow);
}
.search { background: var(--bg-subtle); border: 1px solid var(--border-default); color: var(--text-muted); border-radius: var(--radius-pill); padding: 0 14px; }
.search:focus-within { background: var(--bg-surface); border-color: var(--brand-primary); box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08); }
.search input { background: none; border: none; outline: none; color: var(--text-primary); height: 36px; font-size: 13.5px; width: 100%; min-width: 0; }
.gallery-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 22px 20px; }
.template-card {
  overflow: hidden;
  border-radius: 16px;
  border-color: var(--border-subtle);
  transition: border-color var(--transition-base), box-shadow var(--transition-base), transform var(--transition-base);
}
.template-card:hover, .template-card:focus-visible {
  border-color: var(--border-strong);
  box-shadow: 0 14px 32px rgba(24, 24, 27, 0.08);
  transform: translateY(-3px);
}
.template-media {
  position: relative;
  aspect-ratio: 1.25;
  overflow: hidden;
  background: var(--bg-subtle);
}
.template-media img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
  transition: transform 380ms var(--ease-out);
}
.template-card:hover .template-media img {
  transform: scale(1.045);
}
.count {
  position: absolute;
  bottom: 10px;
  left: 10px;
  padding: 4px 10px;
  gap: 5px;
  border-radius: var(--radius-pill);
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  border: 1px solid rgba(24, 24, 27, 0.07);
  color: var(--text-primary);
  font-size: 11.5px;
  font-weight: 600;
  box-shadow: 0 2px 10px rgba(24, 24, 27, 0.08);
}
.template-copy { padding: 14px 16px 16px; }
.template-copy h3 { font-size: 17px; font-weight: 650; letter-spacing: -0.015em; margin: 0; }
.template-copy svg {
  color: var(--text-muted);
  transition: transform var(--transition-fast), color var(--transition-fast);
}
.template-card:hover .template-copy svg {
  color: var(--brand-primary);
  transform: translateX(3px);
}
.template-card:hover h3 { color: var(--brand-primary); }
.template-copy p, .footnote { font-size: 13px; color: var(--text-muted); margin: 5px 0 0; }
.template-copy p { white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
.footnote { margin-top:16px; }
@media(max-width:1060px) { .gallery-grid { grid-template-columns:repeat(3,minmax(0,1fr)); } }
@media(max-width:800px) {
  .gallery-grid { grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; }
  .search { width:100%; }
}
@media(max-width:560px) {
  .template-gallery { margin-top:16px; }
  .filters { width:100%; gap:4px; justify-content:space-between; }
  .filters button { font-size:13px; padding:0 7px; flex:auto; min-height:36px; }
  .template-copy { padding:10px; }
  .template-copy h3 { font-size:16px; gap:4px; }
  .template-copy p:not(.matched) { display:none; }
  .template-media { aspect-ratio:1.1; }
  .count { bottom:7px; left:7px; padding:3px 7px; }
  .footnote { gap:4px; }
}
</style>
