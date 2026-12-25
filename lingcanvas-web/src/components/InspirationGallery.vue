<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhBookmarkSimple, PhCaretLeft, PhCaretRight, PhMagicWand, PhX } from '@phosphor-icons/vue'
import { categories, references, referenceApp, referenceImage, type Category, type Reference } from '@/inspiration'
import LikeButton from './LikeButton.vue'
import { useReferenceLikes } from '@/stores/referenceLikes'
import { useCreationStore } from '@/stores/creation'
import { useReferenceFavorites } from '@/stores/referenceFavorites'

const props = defineProps<{ compact?: boolean; savedOnly?: boolean; ranked?: boolean; likedOnly?: boolean; hideHeading?: boolean }>()
const likes = useReferenceLikes()
void likes.refresh()
const saved = useReferenceFavorites()
const router = useRouter()
const creation = useCreationStore()
const category = ref<Category>('全部')
const search = ref('')
const visible = computed(() => {
  if (props.savedOnly) return saved.items
  if (props.likedOnly) return references.filter(item => likes.has(item.id))
  const keyword = search.value.trim().toLowerCase()
  const filtered = references.filter(item => (category.value === '全部' || item.category === category.value) &&
    [item.title, item.category, item.prompt].some(value => value.toLowerCase().includes(keyword)))
  // References are appended in catalog order. Stable sort retains newest first on ties.
  return props.ranked ? filtered.reverse().sort((a,b) => likes.count(b.id) - likes.count(a.id)) : filtered
})
const displayed = computed(() => (props.compact ? visible.value.slice(0, 8) : visible.value))
const selected = ref<Reference>()
const modal = ref<HTMLDialogElement>()
const replacing = ref(false)

const selectedIndex = computed(() =>
  selected.value ? displayed.value.findIndex(item => item.id === selected.value?.id) : -1
)

function stepSelected(delta: number) {
  if (selectedIndex.value < 0 || displayed.value.length <= 1) return
  const nextIdx = (selectedIndex.value + delta + displayed.value.length) % displayed.value.length
  selected.value = displayed.value[nextIdx]
  replacing.value = false
}

function onDialogKeydown(event: KeyboardEvent) {
  if (event.key === 'ArrowLeft') {
    event.preventDefault()
    stepSelected(-1)
  } else if (event.key === 'ArrowRight') {
    event.preventDefault()
    stepSelected(1)
  }
}

async function open(item: Reference) {
  selected.value = item
  replacing.value = false
  await nextTick()
  modal.value?.showModal()
}

function usePrompt() {
  const item = selected.value
  if (!item) return
  const draft = creation.draftFor(referenceApp(item)).trim()
  if (draft && draft !== item.prompt && !replacing.value) {
    replacing.value = true
    return
  }
  creation.selectedAppId = referenceApp(item)
  creation.promptDraft = item.prompt
  creation.referenceId = item.id
  creation.activeTaskId = null
  modal.value?.close()
  void router.push('/create')
}
</script>

<template>
  <section class="inspiration" :class="{ compact, 'no-heading': hideHeading }" aria-label="灵感图库">
    <div v-if="compact && !hideHeading" class="heading">
      <h2>灵感精选</h2>
      <RouterLink to="/explore?tab=inspiration">全部图库 <PhCaretRight /></RouterLink>
    </div>
    <div v-if="!savedOnly && !likedOnly" class="categories" role="group" aria-label="参考图分类">
      <button v-for="name in categories" :key="name" type="button"
              :aria-pressed="category === name" @click="category = name">{{ name }}</button>
    </div>
    <input v-if="!compact && !savedOnly && !likedOnly" v-model="search" class="gallery-search" aria-label="搜索图库" type="search" placeholder="搜索画面、标题或分类" />
    <p v-if="search.trim() && !visible.length" class="placeholder">
      当前分类暂无匹配图片。<button class="btn btn-ghost" @click="search = ''; category = '全部'">清除筛选</button>
    </p>
    <div v-if="likes.error && !compact && !savedOnly" class="sync" role="status">
      {{ likes.error }} <button type="button" class="btn btn-sm btn-secondary" @click="likes.refresh">重试</button>
    </div>
    <p v-if="likedOnly && !visible.length && !likes.error" class="placeholder">
      {{ likes.loading ? '正在同步喜欢的图片…' : '点击图片右下角的爱心，把喜欢的参考图留在这里。' }}
    </p>
    <TransitionGroup tag="div" class="wall" name="tile">
      <article v-for="(item, i) in displayed" :key="item.id" class="tile">
        <button type="button" class="work" :aria-label="'查看参考图和描述，' + item.title" @click="open(item)">
          <span class="work-media">
            <img :src="referenceImage(item)" :alt="item.title" :loading="i < 4 ? 'eager' : 'lazy'" />
          </span>
          <strong class="work-title">{{ item.title }}</strong>
        </button>
        <span v-if="ranked && likes.count(item.id)" class="rank frosted-pill tabular-nums">{{ String(i + 1).padStart(2, '0') }}</span>
        <button type="button" class="bookmark frosted-pill" :aria-pressed="saved.has(item.id)"
          :title="saved.has(item.id) ? '取消收藏' : '收藏到本机'"
          :aria-label="(saved.has(item.id) ? '取消收藏' : '收藏') + '，' + item.title" @click="saved.toggle(item.id)">
          <PhBookmarkSimple :size="15" :weight="saved.has(item.id) ? 'fill' : 'bold'" />
        </button>
        <div class="tile-foot">
          <span class="tile-cat">{{ item.category }}</span>
          <LikeButton class="tile-like" :title="item.title" :count="likes.count(item.id)" :liked="likes.has(item.id)"
            :disabled="likes.disabled(item.id)" @click="likes.toggle(item.id)" />
        </div>
      </article>
    </TransitionGroup>

    <dialog ref="modal" aria-labelledby="reference-title" @click.self="modal?.close()" @keydown="onDialogKeydown" @close="selected = undefined">
      <div v-if="selected" class="detail">
        <div class="detail-media studio-dot-canvas">
          <img :src="referenceImage(selected)" :alt="selected.title" />
          <div v-if="displayed.length > 1" class="lightbox-nav">
            <button type="button" class="nav-pill frosted-pill" aria-label="上一张参考图" @click="stepSelected(-1)">
              <PhCaretLeft :size="18" weight="bold" />
            </button>
            <button type="button" class="nav-pill frosted-pill" aria-label="下一张参考图" @click="stepSelected(1)">
              <PhCaretRight :size="18" weight="bold" />
            </button>
          </div>
        </div>
        <div class="description">
          <button type="button" class="close" aria-label="关闭参考图" autofocus @click="modal?.close()"><PhX :size="18" /></button>
          <div class="reactions">
            <LikeButton :title="selected.title" :count="likes.count(selected.id)" :liked="likes.has(selected.id)"
              :disabled="likes.disabled(selected.id)" @click="likes.toggle(selected.id)" />
            <button type="button" class="save-detail" :aria-pressed="saved.has(selected.id)" @click="saved.toggle(selected.id)">
              <PhBookmarkSimple :size="18" :weight="saved.has(selected.id) ? 'fill' : 'regular'" />
              {{ saved.has(selected.id) ? '取消收藏' : '收藏到本机' }}
            </button>
          </div>
          <small class="detail-badge">{{ selected.category }}参考图 · 支持方向键 ←/→ 切换</small>
          <small v-if="saved.error" role="alert">{{ saved.error }}</small>
          <h2 id="reference-title">{{ selected.title }}</h2>
          <p class="detail-prompt">{{ selected.prompt }}</p>
          <p v-if="replacing" role="alert" class="notice-banner warning">工作台已有草稿，替换后原描述将丢失。</p>
          <small v-else>图片来自策展灵感库。仅带入提示词文本，可在工作台自由润色。</small>
          <button type="button" class="btn btn-primary" @click="usePrompt">
            <PhMagicWand :size="18" />{{ replacing ? '替换草稿并继续' : '使用这段描述' }}
          </button>
          <button v-if="replacing" type="button" class="btn btn-secondary" @click="modal?.close()">保留原稿</button>
        </div>
      </div>
    </dialog>
  </section>
</template>

<style scoped>
.inspiration { display: grid; grid-template-columns: minmax(0,1fr); gap: 18px; }
.heading, .heading a, .categories { display: flex; align-items: center; }
.heading { justify-content: space-between; }
.heading h2, .description h2 { margin: 0; font-size: 21px; font-weight: 700; letter-spacing: -0.02em; text-wrap: balance; color: var(--text-primary); }
.heading a { gap: 4px; font-size: 13.5px; font-weight: 600; color: var(--text-secondary); }
.heading a:hover { color: var(--text-primary); text-decoration: underline; }
.categories { gap: 7px; flex-wrap: wrap; }
.categories button, .work, .close { border: 0; padding: 0; }
.categories button {
  min-height: 34px;
  border-radius: var(--radius-pill);
  padding: 0 14px;
  background: var(--btn-surface-bg);
  border: 1px solid var(--btn-surface-border);
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550;
  box-shadow: var(--btn-surface-shadow);
  transition: background 150ms var(--ease-out), color 150ms var(--ease-out), border-color 150ms var(--ease-out), box-shadow 150ms var(--ease-out), transform 130ms var(--ease-out);
}
.categories button:hover {
  color: var(--text-primary);
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  box-shadow: var(--btn-surface-shadow-hover);
}
.categories button:active { transform: scale(0.975); }
.categories button[aria-pressed=true] {
  color: var(--brand-on-primary);
  background: var(--btn-primary-bg);
  border-color: #161619;
  font-weight: 600;
  box-shadow: var(--btn-primary-shadow);
}
.wall { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 20px 18px; }
.placeholder {
  background: var(--bg-canvas);
  border: 1px dashed var(--border-strong);
  padding: 36px 16px;
  text-align: center;
  margin: 0;
  color: var(--text-secondary);
  border-radius: 14px;
}
.sync { grid-column: 1 / -1; color: var(--text-secondary); font-size: 13px; }
.gallery-search {
  border: 1px solid var(--border-default);
  background: var(--bg-subtle);
  padding: 0 16px;
  height: 38px;
  border-radius: var(--radius-pill);
  min-width: 0;
  width: min(100%, 300px);
  font-size: 13.5px;
  color: var(--text-primary);
}
.gallery-search::placeholder { color: var(--text-muted); }
.gallery-search:focus {
  outline: none;
  background: var(--bg-surface);
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}
@media(min-width:970px) {
  .inspiration:has(.gallery-search) .categories, .gallery-search { grid-column: 1; grid-row: 1; }
  .gallery-search { justify-self: end; }
}
.tile {
  position: relative;
  min-width: 0;
  display: flex;
  flex-direction: column;
}
.tile:hover .work-media {
  border-color: var(--border-strong);
  box-shadow: 0 10px 24px rgba(24, 24, 27, 0.09);
}
.frosted-pill {
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  border: 1px solid rgba(24, 24, 27, 0.08);
  color: var(--text-primary);
  box-shadow: 0 2px 8px rgba(24, 24, 27, 0.1);
}
.rank {
  position: absolute;
  top: 10px;
  left: 10px;
  pointer-events: none;
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  font: 700 11.5px/1.3 var(--font-mono);
}
.bookmark, .save-detail { display: inline-flex; align-items: center; justify-content: center; border: none; }
.bookmark {
  position: absolute;
  right: 10px;
  top: 10px;
  width: 30px;
  height: 30px;
  border-radius: 9px;
  color: var(--text-primary);
  opacity: 0;
  transition: opacity var(--transition-fast), background-color var(--transition-fast);
  -webkit-tap-highlight-color: transparent;
}
.tile:hover .bookmark,
.tile:focus-within .bookmark,
.bookmark[aria-pressed=true] {
  opacity: 1;
}
.bookmark[aria-pressed=true] {
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  border-color: var(--brand-primary);
}
@media (hover: none) {
  .bookmark { opacity: 1; }
}
@media (hover: hover) {
  .bookmark:hover { background: #ffffff; }
  .bookmark[aria-pressed=true]:hover { background: var(--brand-hover); }
}
.reactions { display: flex; align-items: center; gap: 10px; }
.reactions .like, .save-detail {
  color: var(--text-secondary);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  box-shadow: none;
  border-radius: 10px;
}
.reactions .like :deep(svg) { filter: none; }
.reactions .like[aria-pressed=true] { color: var(--tone-danger-text); border-color: var(--tone-danger-border); background: var(--tone-danger-bg); }
.save-detail { gap: 5px; padding: 0 12px; min-height: 36px; font-size: 13px; font-weight: 550; }
.save-detail[aria-pressed=true], .save-detail:hover {
  color: var(--text-primary);
  border-color: var(--brand-primary);
  background: var(--bg-surface);
}
.work {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
  background: transparent;
  text-align: left;
}
.work-media {
  width: 100%;
  display: block;
  overflow: hidden;
  border-radius: 14px;
  background: var(--bg-subtle);
  border: 1px solid rgba(24, 24, 27, 0.06);
  aspect-ratio: 1 / 1;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}
.work-media img { width: 100%; height: 100%; object-fit: cover; display: block; }
.work-title {
  font-size: 14px;
  font-weight: 650;
  color: var(--text-primary);
  padding: 0 2px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.tile-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 1px 2px 0;
}
.tile-cat {
  font-size: 12px;
  color: var(--text-muted);
}
.tile-foot :deep(.like) {
  min-height: 24px;
  padding: 0 4px;
  background: transparent;
  backdrop-filter: none;
  border: 0;
  box-shadow: none;
  color: var(--text-muted);
  font-size: 12px;
  font-weight: 550;
}
.tile-foot :deep(.like:hover) {
  background: var(--bg-subtle);
  color: var(--text-primary);
}
.tile-foot :deep(.like[aria-pressed=true]) {
  color: #be123c;
  background: transparent;
}
@media (prefers-reduced-motion: no-preference) {
  .tile-move, .tile-enter-active { transition: transform .28s var(--ease-out), opacity .22s; }
  .tile-enter-from { opacity: 0; transform: translateY(6px); }
  dialog[open] { animation: modal-up .22s var(--ease-out); }
  .bookmark, .categories button, .save-detail, .close { transition: background-color .16s, color .16s, border-color .16s; }
}
dialog {
  padding: 0;
  width: min(880px, 92vw);
  max-height: 90dvh;
  border: 1px solid var(--border-default);
  border-radius: 20px;
  color: var(--text-primary);
  background: var(--bg-surface);
  box-shadow: var(--shadow-modal);
  overflow: hidden;
}
dialog::backdrop {
  background: rgba(24, 24, 27, 0.44);
  backdrop-filter: blur(6px);
}
:global(body:has(dialog[open])) { overflow: hidden; }
.detail { display: grid; grid-template-columns: 1.25fr 1fr; }
.detail-media { position: relative; padding: 24px; display: flex; align-items: center; justify-content: center; min-height: 360px; }
.detail-media img {
  width: auto;
  height: auto;
  max-width: 100%;
  max-height: 74dvh;
  object-fit: contain;
  border-radius: 12px;
  box-shadow: 0 16px 36px rgba(24, 24, 27, 0.14);
}
.lightbox-nav {
  position: absolute;
  left: 12px;
  right: 12px;
  top: 50%;
  transform: translateY(-50%);
  display: flex;
  justify-content: space-between;
  pointer-events: none;
}
.nav-pill {
  pointer-events: auto;
  width: 36px;
  height: 36px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.nav-pill:hover { background: #ffffff; }
.description { position: relative; padding: 44px 28px 28px; display: flex; flex-direction: column; justify-content: center; gap: 12px; background: var(--bg-surface); }
.detail-badge { color: var(--text-muted); font-weight: 600; font-size: 12px; }
.detail-prompt { line-height: 1.75; margin: 0 0 4px; color: var(--text-primary); font-size: 14px; }
.description small { color: var(--text-muted); }
.close {
  position: absolute;
  right: 14px;
  top: 14px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border-radius: 50%;
}
.close:hover { background: var(--bg-muted); color: var(--text-primary); }
@media (min-width: 850px) {
  .compact:not(.no-heading) { grid-template-columns: auto 1fr auto; align-items: center; gap: 18px 24px; }
  .compact:not(.no-heading) .heading { display: contents; }
  .compact:not(.no-heading) .heading a { grid-column: 3; grid-row: 1; }
  .compact:not(.no-heading) .categories { grid-column: 2; grid-row: 1; }
  .compact:not(.no-heading) .wall { grid-column: 1 / -1; }
}
@media (max-width: 940px) { .wall { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 700px) {
  .wall { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
  .tile > .like { bottom: 6px; right: 6px; }
  .bookmark { right: 6px; top: 6px; width: 32px; height: 32px; }
  .work { border-radius: 12px; aspect-ratio: 0.94; }
  .caption { padding: 34px 64px 10px 10px; }
  .caption strong { font-size: 13px; }
  .categories { gap: 6px; display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); }
  .categories button { padding: 0; font-size: 12px; min-height: 32px; }
  .heading h2 { font-size: 19px; }
  .inspiration { gap: 13px; }
  .detail { grid-template-columns: 1fr; }
  .description { padding: 20px; gap: 9px; }
  .detail-media { padding: 14px; }
  .detail-media img { min-height: 0; height: 32dvh; }
}
</style>
