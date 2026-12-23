<script setup lang="ts">
import { computed, nextTick, onMounted, onScopeDispose, ref } from 'vue'
import { getActivePinia } from 'pinia'
import {
  PhArrowUpRight,
  PhArrowsLeftRight,
  PhArrowsOutSimple,
  PhSlidersHorizontal,
  PhX
} from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

interface StyleSample {
  image: string
  label: string
  category: string
  tone: string
  aspect: 'portrait' | 'square'
}

interface ThemeShowcase {
  id: string
  label: string
  prompt: string
  columns: 3 | 4
  samples: StyleSample[]
}

interface ComparisonPair {
  id: string
  title: string
  prompt: string
  leftLabel: string
  leftImage: string
  rightLabel: string
  rightImage: string
  aspect: 'portrait' | 'square'
}

interface LightboxPayload {
  image: string
  label: string
  category: string
  prompt?: string
}

const heroPrimary: LightboxPayload = {
  image: '/welcome/magnolia-glass.jpg',
  label: '琉璃白玉兰',
  category: '静物摄影',
  prompt: '日光穿过拱形壁龛，一只吹制半透明琉璃瓶盛着白玉兰静立于洞石台面。'
}

const heroCompanion: LightboxPayload = {
  image: '/welcome/hero-prism.jpg',
  label: '光影绸带',
  category: '材质示例',
  prompt: '半透明磨砂水晶绸带悬浮于浅灰洞石之上，折射清透冰蓝晨光。'
}

const themes: ThemeShowcase[] = [
  {
    id: 'atelier',
    label: '同构图多画风',
    prompt: '日光穿过拱形壁龛，一只吹制半透明琉璃瓶盛着白玉兰静立于洞石台面。',
    columns: 3,
    samples: [
      {
        image: '/welcome/magnolia-glass.jpg',
        label: '琉璃棚拍',
        category: '同构图多画风',
        tone: '光学折射',
        aspect: 'portrait'
      },
      {
        image: '/welcome/magnolia-watercolor.jpg',
        label: '透明水彩',
        category: '同构图多画风',
        tone: '冷压棉纸',
        aspect: 'portrait'
      },
      {
        image: '/welcome/magnolia-impasto.jpg',
        label: '厚涂油画',
        category: '同构图多画风',
        tone: '立体刮刀',
        aspect: 'portrait'
      }
    ]
  },
  {
    id: 'product',
    label: '商品场景',
    prompt: '器物与日常商品置于自然柔光下的材质、轮廓与空间光影呈现。',
    columns: 4,
    samples: [
      {
        image: '/samples/product-scene-sample.jpg',
        label: '自然侧光',
        category: '商品场景',
        tone: '哑光陶釉',
        aspect: 'square'
      },
      {
        image: '/inspiration/amber.jpg',
        label: '琥珀叶影',
        category: '商品场景',
        tone: '暖调玻璃',
        aspect: 'square'
      },
      {
        image: '/inspiration/time.jpg',
        label: '极简漫射',
        category: '商品场景',
        tone: '净白俯拍',
        aspect: 'square'
      },
      {
        image: '/inspiration/sage.jpg',
        label: '磨砂纯色',
        category: '商品场景',
        tone: '清透轮廓',
        aspect: 'square'
      }
    ]
  },
  {
    id: 'illustration',
    label: '插画与风光',
    prompt: '晨光穿过山谷、湖面与林间，以水彩、古典油画与自然摄影诠释氛围。',
    columns: 4,
    samples: [
      {
        image: '/samples/illustration-sample.jpg',
        label: '晨光水彩',
        category: '插画与风光',
        tone: '手绘木屋',
        aspect: 'square'
      },
      {
        image: '/inspiration/grove.jpg',
        label: '林间牧歌',
        category: '插画与风光',
        tone: '古典油画',
        aspect: 'square'
      },
      {
        image: '/inspiration/refuge.jpg',
        label: '雾中木屋',
        category: '插画与风光',
        tone: '静谧清晨',
        aspect: 'square'
      },
      {
        image: '/inspiration/shore.jpg',
        label: '潮汐晨光',
        category: '插画与风光',
        tone: '柔焦海岸',
        aspect: 'square'
      }
    ]
  }
]

const comparisonPairs: ComparisonPair[] = [
  {
    id: 'magnolia-oil',
    title: '棚拍光影与厚涂油画',
    prompt: '日光穿过拱形壁龛，一只吹制半透明琉璃瓶盛着白玉兰静立于洞石台面。',
    leftLabel: '琉璃棚拍',
    leftImage: '/welcome/magnolia-glass.jpg',
    rightLabel: '厚涂油画',
    rightImage: '/welcome/magnolia-impasto.jpg',
    aspect: 'portrait'
  },
  {
    id: 'magnolia-water',
    title: '棚拍光影与透明水彩',
    prompt: '日光穿过拱形壁龛，一只吹制半透明琉璃瓶盛着白玉兰静立于洞石台面。',
    leftLabel: '琉璃棚拍',
    leftImage: '/welcome/magnolia-glass.jpg',
    rightLabel: '透明水彩',
    rightImage: '/welcome/magnolia-watercolor.jpg',
    aspect: 'portrait'
  },
  {
    id: 'water-oil',
    title: '透明水彩与厚涂油画',
    prompt: '日光穿过拱形壁龛，一只吹制半透明琉璃瓶盛着白玉兰静立于洞石台面。',
    leftLabel: '透明水彩',
    leftImage: '/welcome/magnolia-watercolor.jpg',
    rightLabel: '厚涂油画',
    rightImage: '/welcome/magnolia-impasto.jpg',
    aspect: 'portrait'
  }
]

const curationStrip = [
  { image: '/inspiration/instant.jpg', alt: '浅灰台面上的白色复古拍立得相机' },
  { image: '/inspiration/facets.jpg', alt: '晴空下的现代白色几何建筑立面' },
  { image: '/inspiration/boat.jpg', alt: '群山环抱的翡翠色清透湖泊与木舟' }
]

const hasPinia = Boolean(getActivePinia())
const authStore = hasPinia ? useAuthStore() : null
const uiStore = hasPinia ? useUiStore() : null

const pageRef = ref<HTMLElement | null>(null)
const themeIndex = ref(0)
const compareIndex = ref(0)
const splitPercent = ref(50)
const isDraggingCompare = ref(false)
const compareStageRef = ref<HTMLElement | null>(null)

const lightboxItem = ref<LightboxPayload | null>(null)
const lightboxRef = ref<HTMLDialogElement | null>(null)

const currentTheme = computed(() => themes[themeIndex.value])
const currentPair = computed(() => comparisonPairs[compareIndex.value])

let revealObserver: IntersectionObserver | null = null

onMounted(() => {
  const root = pageRef.value
  if (!root) return
  const targets = Array.from(root.querySelectorAll<HTMLElement>('[data-reveal]'))
  const reducedMotion =
    typeof window !== 'undefined' &&
    window.matchMedia?.('(prefers-reduced-motion: reduce)').matches

  if (reducedMotion || typeof IntersectionObserver === 'undefined') {
    targets.forEach((el) => el.classList.add('is-visible'))
    return
  }

  revealObserver = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        if (entry.isIntersecting) {
          entry.target.classList.add('is-visible')
          revealObserver?.unobserve(entry.target)
        }
      }
    },
    { threshold: 0.12, rootMargin: '0px 0px -40px 0px' }
  )

  targets.forEach((el) => revealObserver?.observe(el))
})

onScopeDispose(() => {
  revealObserver?.disconnect()
  revealObserver = null
})

function openLogin(): void {
  uiStore?.openLoginModal('登录后即可开始创作并保存你的作品。')
}

async function openSample(item: LightboxPayload): Promise<void> {
  lightboxItem.value = item
  await nextTick()
  lightboxRef.value?.showModal()
}

function closeLightbox(): void {
  lightboxRef.value?.close()
}

function selectComparePair(idx: number): void {
  compareIndex.value = idx
  splitPercent.value = 50
}

function updateSplitFromClientX(clientX: number): void {
  const stage = compareStageRef.value
  if (!stage) return
  const rect = stage.getBoundingClientRect()
  if (rect.width <= 0) return
  const raw = ((clientX - rect.left) / rect.width) * 100
  splitPercent.value = Math.round(Math.min(92, Math.max(8, raw)))
}

function onComparePointerDown(event: PointerEvent): void {
  const stage = compareStageRef.value
  if (!stage) return
  isDraggingCompare.value = true
  stage.setPointerCapture?.(event.pointerId)
  updateSplitFromClientX(event.clientX)
}

function onComparePointerMove(event: PointerEvent): void {
  if (!isDraggingCompare.value) return
  updateSplitFromClientX(event.clientX)
}

function onComparePointerUp(event: PointerEvent): void {
  if (!isDraggingCompare.value) return
  isDraggingCompare.value = false
  compareStageRef.value?.releasePointerCapture?.(event.pointerId)
}
</script>

<template>
  <div ref="pageRef" class="welcome-atelier">
    <!-- Fixed tactile cotton-paper grain overlay (GPU-safe, pointer-events-none) -->
    <div class="atelier-grain" aria-hidden="true" />

    <!-- Floating Fluid-Island Frosted Glass Navigation -->
    <header class="island-header">
      <div class="island-bar">
        <RouterLink to="/" class="island-brand">
          <span class="island-mark" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="17" height="17" />
          </span>
          <strong>灵绘</strong>
          <span class="brand-latin">LingCanvas</span>
        </RouterLink>

        <nav class="island-nav" aria-label="欢迎页导航">
          <a href="#gallery">作品示例</a>
          <a href="#compare">双图比稿</a>
          <a href="#atelier">创作流程</a>
        </nav>

        <div class="island-actions">
          <button
            v-if="authStore && !authStore.isLoggedIn"
            type="button"
            class="island-login"
            @click="openLogin"
          >
            登录
          </button>
          <RouterLink to="/plaza" class="cta-pill cta-pill-sm">
            <span>进入灵绘</span>
            <span class="cta-orb" aria-hidden="true">
              <PhArrowUpRight :size="13" weight="bold" />
            </span>
          </RouterLink>
        </div>
      </div>
    </header>

    <main>
      <!-- Section 01: Sunlit Architectural Glass Hero with Z-Axis Double-Bezel Stage -->
      <section class="hero-stage" aria-label="产品介绍">
        <div class="hero-backdrop" aria-hidden="true">
          <img :src="'/welcome/hero-backdrop.jpg'" alt="" class="hero-backdrop-img" />
          <div class="hero-veil" />
        </div>

        <div class="atelier-wrap hero-grid">
          <div class="hero-copy">
            <span class="hero-eyebrow">AI 视觉创作工作室</span>
            <h1 class="hero-title">
              一句话，画出<br />心中所想。
            </h1>
            <p class="hero-subtitle">
              输入画面描述，一键并行生成多种画风，<br class="desktop-break" />按成功交付张数透明结算。
            </p>

            <div class="hero-actions">
              <RouterLink to="/plaza" class="cta-pill cta-pill-lg">
                <span>进入灵绘</span>
                <span class="cta-orb cta-orb-lg" aria-hidden="true">
                  <PhArrowUpRight :size="16" weight="bold" />
                </span>
              </RouterLink>
              <a href="#gallery" class="cta-glass-secondary">
                查看作品示例
              </a>
            </div>
          </div>

          <div class="hero-cascade" aria-label="光影代表作品">
            <button
              type="button"
              class="bezel-shell cascade-main"
              @click="openSample(heroPrimary)"
            >
              <div class="bezel-core cascade-main-core">
                <img
                  :src="heroPrimary.image"
                  :alt="`${heroPrimary.category} · ${heroPrimary.label}`"
                  loading="eager"
                />
                <span class="zoom-lens" aria-hidden="true">
                  <PhArrowsOutSimple :size="15" weight="light" />
                </span>
              </div>
              <div class="bezel-caption">
                <span class="cap-title">{{ heroPrimary.label }}</span>
                <span class="cap-meta">{{ heroPrimary.category }}</span>
              </div>
            </button>

            <button
              type="button"
              class="bezel-shell cascade-float"
              @click="openSample(heroCompanion)"
            >
              <div class="bezel-core cascade-float-core">
                <img
                  :src="heroCompanion.image"
                  :alt="`${heroCompanion.category} · ${heroCompanion.label}`"
                  loading="eager"
                />
                <span class="zoom-lens" aria-hidden="true">
                  <PhArrowsOutSimple :size="14" weight="light" />
                </span>
              </div>
              <div class="bezel-caption">
                <span class="cap-title">{{ heroCompanion.label }}</span>
                <span class="cap-meta">{{ heroCompanion.category }}</span>
              </div>
            </button>
          </div>
        </div>
      </section>

      <!-- Section 02: Same-Prompt Multi-Style Exhibition -->
      <section id="gallery" class="exhibition-section" aria-labelledby="gallery-heading">
        <div class="atelier-wrap">
          <div class="section-intro" data-reveal>
            <h2 id="gallery-heading">同一画面灵感，多种画风表达</h2>
            <p>
              保持构图结构稳定，一键切换棚拍光影、透明水彩、厚涂油画与多元场景风格。
            </p>
          </div>

          <!-- Frosted Double-Bezel Specimen Console -->
          <div class="specimen-console bezel-shell-flat" data-reveal>
            <div class="specimen-console-inner">
              <div class="theme-switcher" role="tablist" aria-label="切换示例主题">
                <button
                  v-for="(theme, idx) in themes"
                  :key="theme.id"
                  type="button"
                  role="tab"
                  :aria-selected="themeIndex === idx"
                  :class="{ active: themeIndex === idx }"
                  @click="themeIndex = idx"
                >
                  {{ theme.label }}
                </button>
              </div>

              <div class="specimen-quote" aria-live="polite">
                <span class="specimen-label mono">PROMPT</span>
                <p>“{{ currentTheme.prompt }}”</p>
              </div>
            </div>
          </div>

          <div data-reveal>
            <div
              class="exhibition-grid"
              :class="`cols-${currentTheme.columns}`"
              aria-live="polite"
            >
              <button
                v-for="(sample, idx) in currentTheme.samples"
                :key="`${currentTheme.id}-${sample.label}`"
                type="button"
                class="bezel-shell exhibition-card"
                :class="{
                  'is-elevated': currentTheme.columns === 3 && idx === 1,
                  'is-staggered': currentTheme.columns === 4 && idx % 2 === 1
                }"
                @click="openSample({ ...sample, prompt: currentTheme.prompt })"
              >
                <div class="bezel-core exhibition-media" :class="`aspect-${sample.aspect}`">
                  <img
                    :src="sample.image"
                    :alt="`${currentTheme.label} · ${sample.label}`"
                    :loading="idx < 4 ? 'eager' : 'lazy'"
                  />
                  <span class="zoom-lens" aria-hidden="true">
                    <PhArrowsOutSimple :size="15" weight="light" />
                  </span>
                </div>
                <div class="exhibition-meta">
                  <span class="meta-idx mono">0{{ idx + 1 }}</span>
                  <span class="meta-name">{{ sample.label }}</span>
                  <span class="meta-tone">{{ sample.tone }}</span>
                </div>
              </button>
            </div>
          </div>
        </div>
      </section>

      <!-- Section 03: Recessed Light-Studio Split-Curtain Comparison -->
      <section id="compare" class="studio-bay-section" aria-labelledby="compare-heading">
        <div class="atelier-wrap compare-grid" data-reveal>
          <div class="compare-workbench bezel-shell">
            <div class="compare-workbench-core studio-dot-canvas">
              <div
                ref="compareStageRef"
                class="compare-viewport"
                :class="[`aspect-${currentPair.aspect}`, { dragging: isDraggingCompare }]"
                @pointerdown="onComparePointerDown"
                @pointermove="onComparePointerMove"
                @pointerup="onComparePointerUp"
                @pointercancel="onComparePointerUp"
              >
                <img
                  :src="currentPair.rightImage"
                  :alt="`${currentPair.title} 右侧画风 ${currentPair.rightLabel}`"
                  class="compare-img"
                  draggable="false"
                />
                <div
                  class="compare-mask"
                  :style="{ clipPath: `inset(0 ${100 - splitPercent}% 0 0)` }"
                >
                  <img
                    :src="currentPair.leftImage"
                    :alt="`${currentPair.title} 左侧画风 ${currentPair.leftLabel}`"
                    class="compare-img"
                    draggable="false"
                  />
                </div>

                <div
                  class="compare-seam"
                  :style="{ left: `${splitPercent}%` }"
                  aria-hidden="true"
                >
                  <span class="compare-lens-knob">
                    <PhArrowsLeftRight :size="15" weight="bold" />
                  </span>
                </div>

                <input
                  v-model.number="splitPercent"
                  type="range"
                  min="8"
                  max="92"
                  class="compare-range"
                  :aria-label="`拖动对比 ${currentPair.leftLabel} 与 ${currentPair.rightLabel}`"
                />
              </div>

              <div class="compare-hud">
                <span class="hud-side">
                  <strong>{{ currentPair.leftLabel }}</strong>
                  <span class="mono">{{ splitPercent }}%</span>
                </span>
                <span class="hud-guide">
                  <PhSlidersHorizontal :size="14" weight="light" aria-hidden="true" />
                  <span>左右拖动滑杆对比细节</span>
                </span>
                <span class="hud-side">
                  <span class="mono">{{ 100 - splitPercent }}%</span>
                  <strong>{{ currentPair.rightLabel }}</strong>
                </span>
              </div>
            </div>
          </div>

          <div class="compare-narrative">
            <h2 id="compare-heading">
              拖动中线，细看<br class="desktop-break" />画风与笔触差异
            </h2>
            <p class="compare-copy">
              灵绘批次工作台内置并排与滑杆双图比稿模式。在同一构图基准下直接审视光影折射、肌理颗粒与色彩层次，让每一次挑图有据可依。
            </p>

            <div class="pair-list" role="tablist" aria-label="切换比稿组合">
              <button
                v-for="(pair, idx) in comparisonPairs"
                :key="pair.id"
                type="button"
                role="tab"
                class="pair-item"
                :aria-selected="compareIndex === idx"
                :class="{ active: compareIndex === idx }"
                @click="selectComparePair(idx)"
              >
                <span class="pair-name">{{ pair.title }}</span>
                <span class="pair-tag">{{ pair.leftLabel }} / {{ pair.rightLabel }}</span>
              </button>
            </div>

            <div class="compare-base-note">
              <span class="mono">构图基准</span>
              <p>{{ currentPair.prompt }}</p>
            </div>
          </div>
        </div>
      </section>

      <!-- Section 04: Asymmetric Double-Bezel Atelier Bento -->
      <section id="atelier" class="bento-section" aria-labelledby="atelier-heading">
        <div class="atelier-wrap">
          <div class="section-intro" data-reveal>
            <h2 id="atelier-heading">从灵感到成片，每一步皆清晰可控</h2>
            <p>
              省去晦涩参数堆砌，将创作体验归还给画面判断与透明结算。
            </p>
          </div>

          <div class="atelier-bento" data-reveal>
            <!-- Tile 1: Tall Architectural Light Photography -->
            <div class="bezel-shell bento-tall">
              <div class="bezel-core bento-tall-core">
                <img
                  :src="'/inspiration/folds.jpg'"
                  alt="纯白纸张弧面与冷灰光影层次"
                  loading="lazy"
                />
              </div>
              <div class="bento-tall-foot">
                <span class="mono bento-step">ATELIER</span>
                <strong>让画面本身成为唯一主角</strong>
                <p>纯净浅色工作台摒弃干扰色块，忠实还原每一次色彩与影调判断。</p>
              </div>
            </div>

            <!-- Tile 2: Wide Curation & Prompt Inspiration Strip -->
            <article class="bezel-shell bento-wide">
              <div class="bezel-core bento-surface-alabaster">
                <div class="bento-head">
                  <span class="mono bento-step">01</span>
                  <h3>写下画面想法，或带入灵感构图</h3>
                  <p>
                    用自然语言描述主体、材质与光线，也可直接从精选灵感图库一键带入成熟构图继续延展。
                  </p>
                </div>
                <div class="curation-strip">
                  <div v-for="item in curationStrip" :key="item.image" class="curation-thumb">
                    <img :src="item.image" :alt="item.alt" loading="lazy" />
                  </div>
                </div>
              </div>
            </article>

            <!-- Tile 3: Parallel Styles & Upfront Quote -->
            <article class="bezel-shell bento-half">
              <div class="bezel-core bento-surface-mist">
                <span class="mono bento-step">02</span>
                <div class="bento-body">
                  <h3>多画风并行与前置报价</h3>
                  <p>
                    一次勾选多个参考画风并行出图，提交任务前清晰核对预计冻结点数，杜绝暗箱消耗。
                  </p>
                </div>
              </div>
            </article>

            <!-- Tile 4: Transparent Delivery Settlement -->
            <article class="bezel-shell bento-half">
              <div class="bezel-core bento-surface-pearl">
                <span class="mono bento-step">03</span>
                <div class="bento-body">
                  <h3>按交付结算，失败自动返还</h3>
                  <p>
                    支持双图比稿与无损打包导出，仅按最终成功交付张数扣费，异常或失败项自动全额退回。
                  </p>
                </div>
              </div>
            </article>
          </div>
        </div>
      </section>

      <!-- Section 05: Sunlit Horizon Closing Sanctuary -->
      <section class="horizon-closing" aria-labelledby="closing-heading">
        <div class="horizon-backdrop" aria-hidden="true">
          <img :src="'/welcome/hero-prism.jpg'" alt="" class="horizon-backdrop-img" />
          <div class="horizon-veil" />
        </div>

        <div class="atelier-wrap horizon-inner" data-reveal>
          <h2 id="closing-heading">把下一组画面灵感，交给灵绘。</h2>
          <p>无需繁琐配置，立即体验多画风并行生成与双图精细比稿。</p>
          <RouterLink to="/plaza" class="cta-pill cta-pill-lg horizon-cta">
            <span>进入灵绘</span>
            <span class="cta-orb cta-orb-lg" aria-hidden="true">
              <PhArrowUpRight :size="16" weight="bold" />
            </span>
          </RouterLink>
        </div>
      </section>
    </main>

    <footer class="atelier-footer">
      <div class="atelier-wrap footer-row">
        <div class="footer-brand">
          <span class="island-mark footer-mark" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="14" height="14" />
          </span>
          <strong>灵绘 LingCanvas</strong>
          <span class="footer-divider" aria-hidden="true">/</span>
          <span class="footer-desc">AI 视觉创作平台</span>
        </div>

        <div class="footer-links">
          <a href="#gallery">作品示例</a>
          <a href="#compare">双图比稿</a>
          <a href="#atelier">创作流程</a>
          <RouterLink to="/plaza">进入灵绘</RouterLink>
        </div>
      </div>
    </footer>

    <!-- Full-Resolution Lightbox Modal -->
    <dialog
      ref="lightboxRef"
      class="atelier-dialog"
      aria-labelledby="welcome-lightbox-title"
      @click.self="closeLightbox"
      @close="lightboxItem = null"
    >
      <div v-if="lightboxItem" class="dialog-frame">
        <div class="dialog-header">
          <div>
            <h3 id="welcome-lightbox-title">{{ lightboxItem.category }} · {{ lightboxItem.label }}</h3>
            <p v-if="lightboxItem.prompt" class="dialog-prompt">示例描述：{{ lightboxItem.prompt }}</p>
          </div>
          <button type="button" class="dialog-close" aria-label="关闭大图" @click="closeLightbox">
            <PhX :size="17" weight="light" />
          </button>
        </div>
        <img :src="lightboxItem.image" :alt="lightboxItem.label" class="dialog-image" />
      </div>
    </dialog>
  </div>
</template>

<style scoped>
/* ==========================================================================
   LingCanvas Welcome: Luminous Light Atelier
   Atmospheric cool-alabaster gallery surfaces + optical glassmorphism
   + Double-Bezel concentric framing + Button-in-Button spring physics
   ========================================================================== */
.welcome-atelier {
  position: relative;
  min-height: 100dvh;
  background: #f4f6fa;
  color: #16181d;
  overflow-x: clip;

  --atelier-ink: #16181d;
  --atelier-ink-soft: #4c5260;
  --atelier-ink-muted: #6c7383;
  --atelier-ring: rgba(22, 24, 29, 0.075);
  --atelier-ring-strong: rgba(22, 24, 29, 0.14);
  --atelier-glass: rgba(255, 255, 255, 0.66);
  --atelier-glass-strong: rgba(255, 255, 255, 0.84);
  --atelier-shadow: 0 26px 64px -28px rgba(15, 23, 42, 0.18), 0 4px 14px -4px rgba(15, 23, 42, 0.06);
  --atelier-shadow-lift: 0 34px 72px -24px rgba(15, 23, 42, 0.24), 0 10px 22px -6px rgba(15, 23, 42, 0.08);
  --ease-spring: cubic-bezier(0.32, 0.72, 0, 1);
  --ease-reveal: cubic-bezier(0.22, 1, 0.36, 1);
}

/* Fixed subtle cotton-paper film grain (GPU-safe) */
.atelier-grain {
  position: fixed;
  inset: 0;
  z-index: 30;
  pointer-events: none;
  opacity: 0.028;
  background-image: url("data:image/svg+xml,%3Csvg viewBox='0 0 200 200' xmlns='http://www.w3.org/2000/svg'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='0.85' numOctaves='3' stitchTiles='stitch'/%3E%3C/filter%3E%3Crect width='100%25' height='100%25' filter='url(%23n)'/%3E%3C/svg%3E");
  background-size: 180px 180px;
}

.atelier-wrap {
  width: 100%;
  max-width: 1280px;
  margin: 0 auto;
  padding: 0 clamp(20px, 4vw, 52px);
}

/* Scroll Reveal Choreography (GPU-only transform + opacity) */
[data-reveal] {
  opacity: 0;
  transform: translateY(24px);
  transition: opacity 760ms var(--ease-reveal), transform 760ms var(--ease-reveal);
}

[data-reveal].is-visible {
  opacity: 1;
  transform: translateY(0);
}

/* ==========================================================================
   Floating Fluid-Island Navbar (Web Glassmorphism Approximation)
   ========================================================================== */
.island-header {
  position: fixed;
  top: calc(var(--preview-banner-h, 0px) + 16px);
  left: 50%;
  transform: translateX(-50%);
  z-index: var(--z-header);
  width: min(1020px, calc(100% - 32px));
}

.island-bar {
  height: 60px;
  padding: 0 8px 0 18px;
  border-radius: 9999px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  background: linear-gradient(135deg, rgba(255, 255, 255, 0.84), rgba(248, 250, 253, 0.72));
  backdrop-filter: blur(22px) saturate(165%);
  -webkit-backdrop-filter: blur(22px) saturate(165%);
  border: 1px solid rgba(255, 255, 255, 0.72);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    0 0 0 1px rgba(22, 24, 29, 0.065),
    0 18px 42px -18px rgba(15, 23, 42, 0.16);
}

@media (prefers-reduced-transparency: reduce) {
  .island-bar {
    background: #ffffff;
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}

.island-brand {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  font-size: 15.5px;
  letter-spacing: -0.02em;
  white-space: nowrap;
}

.island-mark {
  width: 28px;
  height: 28px;
  border-radius: 9px;
  background: #16181d;
  display: inline-grid;
  place-items: center;
}

.brand-latin {
  font-size: 13px;
  font-weight: 500;
  color: var(--atelier-ink-muted);
}

.island-nav {
  display: flex;
  align-items: center;
  gap: 28px;
}

.island-nav a {
  font-size: 13.5px;
  font-weight: 500;
  color: var(--atelier-ink-soft);
  white-space: nowrap;
  transition: color 240ms var(--ease-spring);
}

.island-nav a:hover {
  color: var(--atelier-ink);
}

.island-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.island-login {
  height: 40px;
  padding: 0 16px;
  border-radius: 9999px;
  border: 1px solid var(--atelier-ring);
  background: rgba(255, 255, 255, 0.72);
  color: var(--atelier-ink);
  font-size: 13px;
  font-weight: 550;
  white-space: nowrap;
  transition: background-color 260ms var(--ease-spring), border-color 260ms var(--ease-spring), transform 260ms var(--ease-spring);
}

.island-login:hover {
  background: #ffffff;
  border-color: var(--atelier-ring-strong);
}

.island-login:active {
  transform: scale(0.975);
}

/* ==========================================================================
   Button-in-Button Primary CTA with Kinetic Orb
   ========================================================================== */
.cta-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  border-radius: 9999px;
  background: #16181d;
  color: #ffffff;
  font-weight: 600;
  white-space: nowrap;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.16),
    0 14px 30px -12px rgba(22, 24, 29, 0.45);
  transition:
    background-color 320ms var(--ease-spring),
    transform 320ms var(--ease-spring),
    box-shadow 320ms var(--ease-spring);
}

.cta-pill-sm {
  height: 42px;
  padding: 0 6px 0 18px;
  font-size: 13.5px;
}

.cta-pill-lg {
  height: 52px;
  padding: 0 7px 0 24px;
  font-size: 15px;
}

.cta-pill:hover {
  background: #23262f;
  transform: translateY(-1px);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.2),
    0 20px 38px -12px rgba(22, 24, 29, 0.52);
}

.cta-pill:active {
  transform: scale(0.975);
}

.cta-orb {
  width: 30px;
  height: 30px;
  border-radius: 9999px;
  background: rgba(255, 255, 255, 0.14);
  display: inline-grid;
  place-items: center;
  transition: transform 360ms var(--ease-spring), background-color 320ms var(--ease-spring);
}

.cta-orb-lg {
  width: 38px;
  height: 38px;
}

.cta-pill:hover .cta-orb {
  background: rgba(255, 255, 255, 0.22);
  transform: translate(1.5px, -1.5px) scale(1.06);
}

.cta-glass-secondary {
  height: 52px;
  padding: 0 24px;
  border-radius: 9999px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 14.5px;
  font-weight: 550;
  color: var(--atelier-ink);
  white-space: nowrap;
  background: rgba(255, 255, 255, 0.68);
  border: 1px solid rgba(255, 255, 255, 0.85);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    0 0 0 1px rgba(22, 24, 29, 0.08),
    0 10px 26px -14px rgba(15, 23, 42, 0.16);
  transition: background-color 300ms var(--ease-spring), transform 300ms var(--ease-spring);
}

.cta-glass-secondary:hover {
  background: rgba(255, 255, 255, 0.94);
  transform: translateY(-1px);
}

.cta-glass-secondary:active {
  transform: scale(0.975);
}

/* ==========================================================================
   Double-Bezel (Doppelrand) Machined Glass Architecture
   ========================================================================== */
.bezel-shell {
  padding: 9px;
  border-radius: 26px;
  border: 1px solid rgba(255, 255, 255, 0.82);
  background: linear-gradient(160deg, rgba(255, 255, 255, 0.82), rgba(246, 248, 252, 0.62));
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.96),
    0 0 0 1px var(--atelier-ring),
    var(--atelier-shadow);
  text-align: left;
  transition:
    transform 520ms var(--ease-spring),
    box-shadow 520ms var(--ease-spring),
    border-color 360ms var(--ease-spring);
}

.bezel-shell-flat {
  padding: 7px;
  border-radius: 24px;
  border: 1px solid rgba(255, 255, 255, 0.84);
  background: rgba(255, 255, 255, 0.62);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    0 0 0 1px var(--atelier-ring),
    0 18px 40px -24px rgba(15, 23, 42, 0.12);
}

.bezel-core {
  position: relative;
  border-radius: 17px;
  overflow: hidden;
  background: #eceff4;
  box-shadow: inset 0 0 0 1px rgba(22, 24, 29, 0.06);
}

.zoom-lens {
  position: absolute;
  right: 12px;
  top: 12px;
  width: 34px;
  height: 34px;
  border-radius: 9999px;
  background: rgba(255, 255, 255, 0.88);
  border: 1px solid rgba(255, 255, 255, 0.95);
  box-shadow: 0 6px 16px rgba(15, 23, 42, 0.14);
  color: var(--atelier-ink);
  display: grid;
  place-items: center;
  opacity: 0;
  transform: scale(0.9);
  transition: opacity 260ms var(--ease-spring), transform 320ms var(--ease-spring);
}

button.bezel-shell:hover .zoom-lens,
button.bezel-shell:focus-visible .zoom-lens {
  opacity: 1;
  transform: scale(1);
}

/* ==========================================================================
   Section 01: Sunlit Architectural Glass Hero
   ========================================================================== */
.hero-stage {
  position: relative;
  min-height: min(94dvh, 880px);
  display: flex;
  align-items: center;
  padding: clamp(106px, 12vh, 134px) 0 clamp(68px, 8vh, 98px);
  overflow: hidden;
}

.hero-backdrop {
  position: absolute;
  inset: 0;
  z-index: 0;
  pointer-events: none;
}

.hero-backdrop-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  object-position: center right;
  opacity: 0.72;
  transform: scale(1.02);
}

.hero-veil {
  position: absolute;
  inset: 0;
  background:
    radial-gradient(880px 520px at 14% 24%, rgba(255, 255, 255, 0.92), transparent 68%),
    linear-gradient(96deg, rgba(246, 248, 252, 0.92) 0%, rgba(246, 248, 252, 0.72) 44%, rgba(246, 248, 252, 0.24) 100%),
    linear-gradient(180deg, rgba(244, 246, 250, 0.18) 0%, rgba(244, 246, 250, 0) 68%, #f4f6fa 100%);
}

.hero-grid {
  position: relative;
  z-index: 1;
  display: grid;
  grid-template-columns: minmax(0, 5.2fr) minmax(0, 6.8fr);
  gap: clamp(32px, 5vw, 72px);
  align-items: center;
}

.hero-copy {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  animation: stage-enter 720ms var(--ease-reveal) both;
}

.hero-eyebrow {
  display: inline-flex;
  align-items: center;
  padding: 6px 14px;
  border-radius: 9999px;
  background: rgba(255, 255, 255, 0.78);
  border: 1px solid rgba(255, 255, 255, 0.92);
  box-shadow: 0 0 0 1px var(--atelier-ring), 0 6px 18px -10px rgba(15, 23, 42, 0.14);
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.14em;
  color: var(--atelier-ink-soft);
}

.hero-title {
  margin: 22px 0 0;
  font-size: clamp(42px, 5vw, 66px);
  line-height: 1.07;
  font-weight: 700;
  letter-spacing: -0.042em;
  color: var(--atelier-ink);
  text-wrap: balance;
}

.hero-subtitle {
  margin: 22px 0 0;
  font-size: clamp(15px, 1.3vw, 17.5px);
  line-height: 1.75;
  color: var(--atelier-ink-soft);
  max-width: 36ch;
  text-wrap: pretty;
}

.hero-actions {
  margin-top: 34px;
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

/* Z-Axis Cascade Art Stage */
.hero-cascade {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  justify-items: end;
  padding-bottom: 44px;
  animation: stage-enter 860ms var(--ease-reveal) 100ms both;
}

.cascade-main {
  width: min(440px, 82%);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.cascade-main:hover {
  transform: translateY(-4px);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.98),
    0 0 0 1px var(--atelier-ring-strong),
    var(--atelier-shadow-lift);
}

.cascade-main-core {
  width: 100%;
  aspect-ratio: 3 / 3.72;
}

.cascade-main-core img,
.cascade-float-core img,
.exhibition-media img,
.bento-tall-core img,
.curation-thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform 640ms var(--ease-spring);
}

.cascade-main:hover img,
.cascade-float:hover img,
.exhibition-card:hover img {
  transform: scale(1.035);
}

.cascade-float {
  position: absolute;
  left: 0;
  bottom: 0;
  width: min(296px, 56%);
  display: flex;
  flex-direction: column;
  gap: 8px;
  transform: rotate(-1.5deg);
  z-index: 2;
}

.cascade-float:hover {
  transform: rotate(0deg) translateY(-5px);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.98),
    0 0 0 1px var(--atelier-ring-strong),
    var(--atelier-shadow-lift);
}

.cascade-float-core {
  width: 100%;
  aspect-ratio: 4 / 3;
}

.bezel-caption {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  padding: 2px 6px 4px;
}

.cascade-main .bezel-caption {
  justify-content: flex-end;
  gap: 10px;
}

.cap-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--atelier-ink);
}

.cap-meta {
  font-size: 12px;
  color: var(--atelier-ink-muted);
}

/* ==========================================================================
   Section 02: Same-Prompt Multi-Style Exhibition
   ========================================================================== */
.exhibition-section {
  position: relative;
  scroll-margin-top: 96px;
  padding: clamp(88px, 11vh, 136px) 0;
  background:
    radial-gradient(960px 540px at 88% 12%, rgba(224, 234, 248, 0.56), transparent 66%),
    radial-gradient(760px 460px at 8% 82%, rgba(244, 237, 228, 0.54), transparent 64%),
    linear-gradient(180deg, #f4f6fa 0%, #f9fafc 52%, #f1f3f8 100%);
}

.section-intro {
  max-width: 56ch;
}

.section-intro h2 {
  margin: 0;
  font-size: clamp(28px, 3.2vw, 42px);
  line-height: 1.15;
  font-weight: 700;
  letter-spacing: -0.035em;
  color: var(--atelier-ink);
  text-wrap: balance;
}

.section-intro p {
  margin: 14px 0 0;
  font-size: 15.5px;
  line-height: 1.72;
  color: var(--atelier-ink-soft);
  text-wrap: pretty;
}

.specimen-console {
  margin-top: 38px;
}

.specimen-console-inner {
  padding: 12px 18px 12px 12px;
  border-radius: 17px;
  background: rgba(255, 255, 255, 0.88);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  flex-wrap: wrap;
}

.theme-switcher {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px;
  border-radius: 9999px;
  background: #eef1f6;
  border: 1px solid rgba(22, 24, 29, 0.05);
}

.theme-switcher button {
  min-height: 38px;
  padding: 0 20px;
  border: 0;
  border-radius: 9999px;
  background: transparent;
  color: var(--atelier-ink-soft);
  font-size: 13.5px;
  font-weight: 500;
  white-space: nowrap;
  transition: background-color 280ms var(--ease-spring), color 280ms var(--ease-spring), box-shadow 280ms var(--ease-spring);
}

.theme-switcher button:hover {
  color: var(--atelier-ink);
}

.theme-switcher button.active {
  background: #16181d;
  color: #ffffff;
  font-weight: 600;
  box-shadow: 0 8px 18px -8px rgba(22, 24, 29, 0.45);
}

.specimen-quote {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex: 1;
  min-width: 240px;
  justify-content: flex-end;
}

.specimen-label {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.12em;
  color: var(--atelier-ink-muted);
}

.specimen-quote p {
  margin: 0;
  font-size: 14px;
  line-height: 1.58;
  color: var(--atelier-ink);
  text-align: right;
}

.exhibition-grid {
  margin-top: 44px;
  display: grid;
  gap: clamp(18px, 2.2vw, 28px);
  align-items: start;
}

.exhibition-grid.cols-3 {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

.exhibition-grid.cols-4 {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}

.exhibition-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
  animation: tile-fade 420ms var(--ease-reveal) both;
}

.exhibition-card.is-elevated {
  transform: translateY(-18px);
}

.exhibition-card.is-staggered {
  margin-top: 26px;
}

.exhibition-card:hover {
  transform: translateY(-6px);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.98),
    0 0 0 1px var(--atelier-ring-strong),
    var(--atelier-shadow-lift);
}

.exhibition-card.is-elevated:hover {
  transform: translateY(-24px);
}

.exhibition-media.aspect-portrait {
  aspect-ratio: 3 / 3.85;
}

.exhibition-media.aspect-square {
  aspect-ratio: 1 / 1;
}

.exhibition-meta {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 2px 6px 4px;
}

.meta-idx {
  font-size: 11.5px;
  color: var(--atelier-ink-muted);
}

.meta-name {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--atelier-ink);
}

.meta-tone {
  margin-left: auto;
  font-size: 12px;
  color: var(--atelier-ink-muted);
}

/* ==========================================================================
   Section 03: Recessed Light-Studio Split-Curtain Comparison
   ========================================================================== */
.studio-bay-section {
  position: relative;
  scroll-margin-top: 96px;
  padding: clamp(88px, 11vh, 136px) 0;
  background:
    radial-gradient(980px 560px at 32% 18%, rgba(255, 255, 255, 0.92), transparent 66%),
    linear-gradient(180deg, #eff2f7 0%, #eaedf4 100%);
  border-top: 1px solid rgba(22, 24, 29, 0.055);
  border-bottom: 1px solid rgba(22, 24, 29, 0.055);
}

.compare-grid {
  display: grid;
  grid-template-columns: minmax(0, 6.4fr) minmax(0, 5.6fr);
  gap: clamp(36px, 5vw, 76px);
  align-items: center;
}

.compare-workbench {
  padding: 12px;
  border-radius: 30px;
}

.compare-workbench-core {
  padding: clamp(16px, 2vw, 24px);
  border-radius: 20px;
  border: 1px solid rgba(22, 24, 29, 0.06);
}

.compare-viewport {
  position: relative;
  width: 100%;
  border-radius: 14px;
  overflow: hidden;
  background: #ffffff;
  box-shadow: 0 22px 46px -22px rgba(15, 23, 42, 0.22);
  user-select: none;
  touch-action: none;
  cursor: ew-resize;
}

.compare-viewport.aspect-portrait {
  aspect-ratio: 4 / 4.45;
}

.compare-viewport.aspect-square {
  aspect-ratio: 1 / 0.95;
}

.compare-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
  pointer-events: none;
}

.compare-mask {
  position: absolute;
  inset: 0;
  pointer-events: none;
}

.compare-seam {
  position: absolute;
  top: 0;
  bottom: 0;
  width: 2px;
  background: rgba(255, 255, 255, 0.96);
  transform: translateX(-50%);
  box-shadow: 0 0 0 1px rgba(22, 24, 29, 0.14), 0 0 22px rgba(22, 24, 29, 0.22);
  pointer-events: none;
}

.compare-lens-knob {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 42px;
  height: 42px;
  border-radius: 9999px;
  background: rgba(255, 255, 255, 0.94);
  color: var(--atelier-ink);
  border: 1px solid rgba(255, 255, 255, 0.98);
  box-shadow: 0 0 0 1px rgba(22, 24, 29, 0.1), 0 12px 26px rgba(15, 23, 42, 0.22);
  display: grid;
  place-items: center;
  transition: transform 240ms var(--ease-spring);
}

.compare-viewport.dragging .compare-lens-knob {
  transform: translate(-50%, -50%) scale(1.09);
}

.compare-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: ew-resize;
}

.compare-hud {
  margin-top: 16px;
  padding: 0 4px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
}

.hud-side {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
  color: var(--atelier-ink);
}

.hud-side strong {
  font-weight: 600;
}

.hud-side .mono {
  font-size: 12px;
  color: var(--atelier-ink-muted);
}

.hud-guide {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--atelier-ink-muted);
}

.compare-narrative h2 {
  margin: 0;
  font-size: clamp(28px, 3vw, 40px);
  line-height: 1.18;
  font-weight: 700;
  letter-spacing: -0.034em;
  color: var(--atelier-ink);
  text-wrap: balance;
}

.compare-copy {
  margin: 18px 0 0;
  font-size: 15.5px;
  line-height: 1.75;
  color: var(--atelier-ink-soft);
  text-wrap: pretty;
}

.pair-list {
  margin-top: 30px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.pair-item {
  width: 100%;
  padding: 16px 18px;
  border-radius: 16px;
  border: 1px solid rgba(255, 255, 255, 0.72);
  background: rgba(255, 255, 255, 0.56);
  box-shadow: 0 0 0 1px rgba(22, 24, 29, 0.05);
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 14px;
  text-align: left;
  transition: background-color 280ms var(--ease-spring), transform 280ms var(--ease-spring), box-shadow 280ms var(--ease-spring);
}

.pair-item:hover {
  background: rgba(255, 255, 255, 0.84);
}

.pair-item.active {
  background: #ffffff;
  padding-left: 22px;
  box-shadow:
    inset 3px 0 0 #16181d,
    0 0 0 1px rgba(22, 24, 29, 0.08),
    0 14px 30px -18px rgba(15, 23, 42, 0.18);
}

.pair-name {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--atelier-ink);
}

.pair-tag {
  font-size: 12.5px;
  color: var(--atelier-ink-muted);
}

.compare-base-note {
  margin-top: 22px;
  padding-top: 18px;
  border-top: 1px solid rgba(22, 24, 29, 0.08);
}

.compare-base-note .mono {
  display: block;
  font-size: 11px;
  letter-spacing: 0.1em;
  color: var(--atelier-ink-muted);
}

.compare-base-note p {
  margin: 6px 0 0;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--atelier-ink-soft);
}

/* ==========================================================================
   Section 04: Asymmetric Double-Bezel Atelier Bento
   ========================================================================== */
.bento-section {
  position: relative;
  scroll-margin-top: 96px;
  padding: clamp(88px, 11vh, 136px) 0;
  background:
    radial-gradient(900px 520px at 14% 20%, rgba(235, 241, 250, 0.72), transparent 64%),
    radial-gradient(840px 520px at 88% 82%, rgba(246, 240, 233, 0.62), transparent 66%),
    #f6f8fb;
}

.atelier-bento {
  margin-top: 42px;
  display: grid;
  grid-template-columns: repeat(12, minmax(0, 1fr));
  gap: 22px;
}

.bento-tall {
  grid-column: span 5;
  grid-row: span 2;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.bento-tall-core {
  flex: 1;
  min-height: 300px;
}

.bento-tall-foot {
  padding: 6px 10px 8px;
}

.bento-tall-foot strong {
  display: block;
  margin-top: 6px;
  font-size: 17px;
  font-weight: 650;
  color: var(--atelier-ink);
}

.bento-tall-foot p {
  margin: 6px 0 0;
  font-size: 13.5px;
  line-height: 1.68;
  color: var(--atelier-ink-soft);
}

.bento-wide {
  grid-column: span 7;
  display: flex;
}

.bento-half {
  grid-column: span 7;
  display: flex;
}

@media (min-width: 961px) {
  .bento-half {
    grid-column: span 3;
  }

  .bento-half:last-child {
    grid-column: span 4;
  }
}

.bento-wide .bezel-core,
.bento-half .bezel-core {
  width: 100%;
  padding: 28px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 22px;
}

.bento-surface-alabaster {
  background: linear-gradient(145deg, #ffffff 0%, #f7f9fc 100%);
}

.bento-surface-mist {
  background: linear-gradient(150deg, #f0f4fa 0%, #f8fafd 100%);
}

.bento-surface-pearl {
  background: linear-gradient(150deg, #faf8f5 0%, #ffffff 100%);
}

.bento-step {
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.1em;
  color: var(--atelier-ink-muted);
}

.bento-wide h3,
.bento-half h3 {
  margin: 10px 0 0;
  font-size: 19px;
  font-weight: 650;
  letter-spacing: -0.02em;
  color: var(--atelier-ink);
}

.bento-wide p,
.bento-half p {
  margin: 10px 0 0;
  font-size: 14px;
  line-height: 1.72;
  color: var(--atelier-ink-soft);
}

.curation-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.curation-thumb {
  aspect-ratio: 4 / 3;
  border-radius: 12px;
  overflow: hidden;
  box-shadow: 0 10px 22px -12px rgba(15, 23, 42, 0.22);
}

/* ==========================================================================
   Section 05: Sunlit Horizon Closing Sanctuary
   ========================================================================== */
.horizon-closing {
  position: relative;
  padding: clamp(92px, 12vh, 140px) 0;
  overflow: hidden;
  border-top: 1px solid rgba(22, 24, 29, 0.06);
}

.horizon-backdrop {
  position: absolute;
  inset: 0;
  z-index: 0;
  pointer-events: none;
}

.horizon-backdrop-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  object-position: center;
  opacity: 0.42;
  transform: scale(1.06);
}

.horizon-veil {
  position: absolute;
  inset: 0;
  background:
    radial-gradient(720px 360px at 50% 48%, rgba(255, 255, 255, 0.86), rgba(244, 246, 250, 0.72) 72%),
    linear-gradient(180deg, #f6f8fb 0%, rgba(246, 248, 251, 0.45) 35%, rgba(246, 248, 251, 0.88) 100%);
}

.horizon-inner {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
}

.horizon-inner h2 {
  margin: 0;
  font-size: clamp(30px, 3.8vw, 48px);
  line-height: 1.14;
  font-weight: 700;
  letter-spacing: -0.038em;
  color: var(--atelier-ink);
  text-wrap: balance;
}

.horizon-inner p {
  margin: 16px 0 0;
  font-size: 16px;
  line-height: 1.7;
  color: var(--atelier-ink-soft);
  max-width: 54ch;
  text-wrap: balance;
}

.horizon-cta {
  margin-top: 34px;
}

/* ==========================================================================
   Translucent Studio Footer
   ========================================================================== */
.atelier-footer {
  border-top: 1px solid rgba(22, 24, 29, 0.07);
  background: #f1f3f8;
  padding: 28px 0;
}

.footer-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  flex-wrap: wrap;
}

.footer-brand {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  font-size: 13.5px;
  color: var(--atelier-ink);
}

.footer-mark {
  width: 24px;
  height: 24px;
  border-radius: 7px;
}

.footer-divider {
  color: rgba(22, 24, 29, 0.22);
}

.footer-desc {
  color: var(--atelier-ink-muted);
}

.footer-links {
  display: flex;
  align-items: center;
  gap: 24px;
  font-size: 13px;
  color: var(--atelier-ink-soft);
}

.footer-links a:hover {
  color: var(--atelier-ink);
}

/* ==========================================================================
   Lightbox Modal
   ========================================================================== */
.atelier-dialog {
  width: min(760px, 92vw);
  max-height: 90dvh;
  padding: 9px;
  border: 1px solid rgba(255, 255, 255, 0.85);
  border-radius: 26px;
  background: rgba(255, 255, 255, 0.94);
  color: var(--atelier-ink);
  box-shadow: 0 32px 80px -20px rgba(15, 23, 42, 0.28);
}

.atelier-dialog::backdrop {
  background: rgba(22, 24, 29, 0.42);
  backdrop-filter: blur(8px);
}

@media (prefers-reduced-transparency: reduce) {
  .atelier-dialog::backdrop {
    backdrop-filter: none;
  }
}

.dialog-frame {
  padding: 18px 20px 20px;
  border-radius: 17px;
  background: #ffffff;
}

.dialog-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 14px;
}

.dialog-header h3 {
  margin: 0;
  font-size: 16.5px;
  font-weight: 650;
}

.dialog-prompt {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--atelier-ink-muted);
  line-height: 1.55;
}

.dialog-close {
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 9999px;
  border: 1px solid var(--atelier-ring);
  background: #f4f6fa;
  color: var(--atelier-ink);
  display: inline-grid;
  place-items: center;
  transition: background-color 220ms var(--ease-spring);
}

.dialog-close:hover {
  background: #e9ecf3;
}

.dialog-image {
  width: 100%;
  max-height: 68dvh;
  object-fit: contain;
  border-radius: 12px;
  background: #f4f6fa;
}

@keyframes stage-enter {
  from {
    opacity: 0;
    transform: translateY(20px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes tile-fade {
  from {
    opacity: 0;
    transform: translateY(12px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

/* ==========================================================================
   Responsive Collapse (< 1040px & < 768px)
   ========================================================================== */
@media (max-width: 1040px) {
  .hero-grid,
  .compare-grid {
    grid-template-columns: 1fr;
    gap: 44px;
  }

  .hero-cascade {
    justify-items: center;
  }

  .cascade-main {
    width: min(460px, 100%);
  }

  .specimen-quote {
    flex-basis: 100%;
    justify-content: flex-start;
  }

  .specimen-quote p {
    text-align: left;
  }

  .atelier-bento {
    grid-template-columns: 1fr;
  }

  .bento-tall,
  .bento-wide,
  .bento-half {
    grid-column: span 1;
    grid-row: span 1;
  }
}

@media (max-width: 768px) {
  .island-nav,
  .brand-latin,
  .hud-guide,
  .desktop-break {
    display: none;
  }

  .hero-stage {
    padding-top: 98px;
  }

  /* Clean mobile collapse: remove Z-axis overlap & rotation */
  .hero-cascade {
    padding-bottom: 0;
    display: grid;
    grid-template-columns: 1fr;
    gap: 16px;
  }

  .cascade-main,
  .cascade-float {
    position: static;
    width: 100%;
    transform: none;
  }

  .exhibition-grid.cols-3,
  .exhibition-grid.cols-4 {
    grid-template-columns: 1fr;
  }

  .exhibition-card.is-elevated,
  .exhibition-card.is-staggered {
    transform: none;
    margin-top: 0;
  }

  .hero-actions {
    width: 100%;
  }

  .hero-actions .cta-pill,
  .hero-actions .cta-glass-secondary {
    flex: 1;
  }

  .theme-switcher {
    width: 100%;
  }

  .theme-switcher button {
    flex: 1;
    padding: 0 10px;
  }
}
</style>
