<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhBookmarkSimple, PhCaretRight, PhMagicWand, PhX } from '@phosphor-icons/vue'
import { categories, references, referenceApp, referenceImage, type Category, type Reference } from '@/inspiration'
import LikeButton from './LikeButton.vue'
import { useReferenceLikes } from '@/stores/referenceLikes'
import { useCreationStore } from '@/stores/creation'
import { useReferenceFavorites } from '@/stores/referenceFavorites'

const props = defineProps<{ compact?: boolean; savedOnly?: boolean; ranked?: boolean; likedOnly?: boolean }>()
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
const selected = ref<Reference>()
const modal = ref<HTMLDialogElement>()
const replacing = ref(false)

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
  <section class="inspiration" :class="{ compact }" aria-label="灵感图库">
    <div v-if="compact" class="heading">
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
      <article v-for="(item, i) in compact ? visible.slice(0,8) : visible" :key="item.id" class="tile">
        <button type="button" class="work" :aria-label="'查看参考图和描述，' + item.title" @click="open(item)">
          <img :src="referenceImage(item)" :alt="item.title" :loading="i < 4 ? 'eager' : 'lazy'" />
          <span class="caption"><strong>{{ item.title }}</strong></span>
        </button>
        <button type="button" class="bookmark" :aria-pressed="saved.has(item.id)"
          :title="saved.has(item.id) ? '取消收藏' : '收藏到本机'"
          :aria-label="(saved.has(item.id) ? '取消收藏' : '收藏') + '，' + item.title" @click="saved.toggle(item.id)">
          <PhBookmarkSimple :size="20" :weight="saved.has(item.id) ? 'fill' : 'bold'" />
        </button>
        <span v-if="ranked && likes.count(item.id)" class="rank">{{ String(i + 1).padStart(2, '0') }}</span>
        <LikeButton :title="item.title" :count="likes.count(item.id)" :liked="likes.has(item.id)"
          :disabled="likes.disabled(item.id)" @click="likes.toggle(item.id)" />
      </article>
    </TransitionGroup>
    <dialog ref="modal" aria-labelledby="reference-title" @click.self="modal?.close()" @close="selected = undefined">
      <div v-if="selected" class="detail">
        <img :src="referenceImage(selected)" :alt="selected.title" />
        <div class="description">
          <button type="button" class="close" aria-label="关闭参考图" autofocus @click="modal?.close()"><PhX :size="19" /></button>
          <div class="reactions">
            <LikeButton :title="selected.title" :count="likes.count(selected.id)" :liked="likes.has(selected.id)"
              :disabled="likes.disabled(selected.id)" @click="likes.toggle(selected.id)" />
            <button type="button" class="save-detail" :aria-pressed="saved.has(selected.id)" @click="saved.toggle(selected.id)">
              <PhBookmarkSimple :size="18" :weight="saved.has(selected.id) ? 'fill' : 'regular'" />
              {{ saved.has(selected.id) ? '取消收藏' : '收藏到本机' }}
            </button>
          </div>
          <small>{{ selected.category }}参考图</small>
          <small v-if="saved.error" role="alert">{{ saved.error }}</small>
          <h2 id="reference-title">{{ selected.title }}</h2>
          <p>{{ selected.prompt }}</p>
          <p v-if="replacing" role="alert" class="notice-banner warning">工作台已有草稿，替换后原描述将丢失。</p>
          <small v-else>图片来自 Unsplash。仅带入文字，可在工作台编辑。</small>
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
.heading, .heading a, .categories, .caption { display: flex; align-items: center; }
.heading, .caption { justify-content: space-between; }
.heading h2, .description h2 { margin: 0; font-size: 24px; letter-spacing: -.025em; }
.heading a { gap: 4px; font-size: 14px; color: var(--text-secondary); }
.heading a:hover { color: var(--brand-primary); }
.categories { gap: 8px; flex-wrap: wrap; }
.categories button, .work, .close { border: 0; padding: 0; }
.categories button { min-height: 40px; border-radius: 24px; padding: 0 18px; background: #edeef5; color: #4a5067; font-size: 14px; }
.categories button:hover { color: var(--brand-primary); background: #e6e3fc; }
.categories button[aria-pressed=true] { color: white; background: #292845; box-shadow: 0 3px 8px #28284821, inset 0 1px #ffffff40; }
.wall { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 18px; }
.placeholder { background: white; border: 1px dashed var(--border-strong); padding: 36px 16px; text-align: center;
  margin: 0; color: var(--text-secondary); border-radius: 16px; }
.sync { grid-column: 1 / -1; color:var(--text-secondary); font-size:13px; }
.gallery-search { border:1px solid var(--border-subtle); background:white; padding:0 16px; height:42px; border-radius:12px; min-width:0; width:min(100%,340px); }
@media(min-width:970px) {
  .inspiration:has(.gallery-search) .categories,.gallery-search { grid-column:1; grid-row:1; }
  .gallery-search { justify-self:end; }
}
.tile > .like { position: absolute; bottom: 8px; right: 8px; }
.rank { position: absolute; top: 10px; left: 10px; pointer-events: none; color: white; font: italic 750 20px/1.4 var(--font-sans);
  text-shadow: 0 1px 5px #121327; }
.tile { position: relative; min-width: 0; }
.bookmark, .save-detail { display: inline-flex; align-items: center; justify-content: center; border: none; }
.bookmark { position: absolute; right: 5px; top: 5px; width: 44px; height: 44px; border-radius: 12px;
  color: white; background: transparent; -webkit-tap-highlight-color: transparent; }
.bookmark svg { filter: drop-shadow(0 1px 3px #08091fb3); }
.bookmark[aria-pressed=true] { color: #a889ff; }
@media (hover: hover) { .bookmark:hover { color: #b7a2ff; } }
.reactions { display: flex; align-items: center; gap: 12px; }
.reactions .like, .save-detail { color: #48465e; background: transparent; text-shadow: none; }
.reactions .like :deep(svg) { filter: none; }
.reactions .like[aria-pressed=true] { color: #c3204b; }
.save-detail { gap: 5px; padding: 0 6px; min-height: 42px; font-size: 14px; }
.save-detail[aria-pressed=true], .save-detail:hover { color: var(--brand-primary); }
.work { width: 100%; display: block; position: relative; overflow: hidden; border-radius: 16px; background: #dddff1; aspect-ratio: 1.15; }
.work::after { content: ""; position: absolute; inset: 0;
  background: radial-gradient(ellipse 88px 82px at top right, #08091f75, transparent); }
.work img { width: 100%; height: 100%; object-fit: cover; }
.caption { position: absolute; inset: auto 0 0; color: white; font-size: 16px; padding: 52px 83px 16px 16px; text-align: left; background: linear-gradient(transparent,rgba(8,9,31,.74)); }
.caption strong { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
@media (prefers-reduced-motion: no-preference) {
  .tile-move, .tile-enter-active { transition: transform .32s var(--ease-out), opacity .25s; }
  .tile-enter-from { opacity: 0; transform: translateY(5px); }
  dialog[open] { animation: modal-up .24s var(--ease-out); }
  .bookmark, .categories button, .save-detail, .close { transition: background .2s, color .2s, transform .18s; }
  .bookmark:active, .categories button:active, .save-detail:active { transform: scale(.93); }
  .work img { transition: transform .45s var(--ease-out); }
  .work:hover img, .work:focus-visible img { transform: scale(1.055); }
}
dialog { padding: 0; width: min(840px,92vw); max-height: 90dvh; border: 0; border-radius: 20px; color: inherit; }
dialog::backdrop { background: rgba(15,14,43,.62); }
:global(body:has(dialog[open])) { overflow: hidden; }
.detail { display: grid; grid-template-columns: 1.25fr 1fr; }
.detail img { width: 100%; height: 100%; min-height: 340px; max-height: 82dvh; object-fit: contain; background: #191931; }
.description { padding: 52px 30px 32px; display: flex; flex-direction: column; justify-content: center; gap: 14px; }
.description p { line-height: 1.85; margin: 0 0 6px; }
.description small { color: var(--text-secondary); }
.close { position: absolute; right: 12px; top: 12px; background: #f1f1f9; display: grid; place-items: center; width: 36px; height: 36px; border-radius: 50%; }
@media (min-width: 850px) {
  .compact { grid-template-columns: auto 1fr auto; align-items: center; gap: 18px 26px; }
  .compact .heading { display: contents; }
  .compact .heading a { grid-column: 3; grid-row: 1; }
  .compact .categories { grid-column: 2; grid-row: 1; }
  .compact .wall { grid-column: 1 / -1; }
}
@media (max-width: 940px) { .wall { grid-template-columns: repeat(3,minmax(0,1fr)); } }
@media (max-width: 700px) {
  .wall { grid-template-columns: repeat(2,minmax(0,1fr)); gap: 12px; }
  .tile > .like { bottom: 4px; right: 5px; }
  .bookmark { right: 1px; top: 1px; }
  .work { border-radius: 12px; aspect-ratio: .88; }
  .caption { font-size: 14px; padding: 40px 68px 14px 10px; }
  .categories { gap: 4px; display: grid; grid-template-columns: repeat(6,minmax(0,1fr)); }
  .categories button { padding: 0; font-size: 13px; }
  .heading h2 { font-size: 21px; }
  .inspiration { gap: 13px; }
  .detail { grid-template-columns: 1fr; }
  .description { padding: 20px; gap: 9px; }
  .detail img { min-height: 0; height: 32dvh; }
}
</style>
