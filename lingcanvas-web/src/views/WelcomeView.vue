<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { getActivePinia } from 'pinia'
import {
  PhArrowRight,
  PhArrowUpRight,
  PhArrowsLeftRight,
  PhArrowsOutSimple,
  PhSlidersHorizontal,
  PhX
} from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { references, referenceImage } from '@/inspiration'
import { capturePointerOrigin, setShellTransitionIntent } from '@/utils/viewTransition'

interface FlowerStyle {
  id: string
  num: string
  label: string
  medium: string
  note: string
  image: string
  alt: string
}

interface StarterTopic {
  templateId: string
  num: string
  title: string
  subtitle: string
  promptHint: string
  image: string
  featured?: boolean
}

const flowers: FlowerStyle[] = [
  {
    id: 'glass',
    num: '01',
    label: '琉璃棚拍',
    medium: '柔箱侧逆光 · 商业静物',
    note: '保留器皿通透折射与花瓣绒感，影调干净克制。',
    image: '/welcome/magnolia-glass.jpg',
    alt: '琉璃瓶中的白玉兰 · 琉璃棚拍'
  },
  {
    id: 'watercolor',
    num: '02',
    label: '透明水彩',
    medium: '冷压棉纸 · 湿画法晕染',
    note: '水色自然渗化，留出画纸呼吸感与轻盈笔锋。',
    image: '/welcome/magnolia-watercolor.jpg',
    alt: '琉璃瓶中的白玉兰 · 透明水彩'
  },
  {
    id: 'impasto',
    num: '03',
    label: '厚涂油画',
    medium: '亚麻画布 · 刮刀颜料肌理',
    note: '厚重暖调堆叠出雕塑般的光影层次与手工温度。',
    image: '/welcome/magnolia-impasto.jpg',
    alt: '琉璃瓶中的白玉兰 · 厚涂油画'
  }
]

const starterTopics: StarterTopic[] = [
  {
    templateId: '1001',
    num: '01',
    title: '商品场景',
    subtitle: '自然侧光 · 棚拍质感 · 商业陈列',
    promptHint: '一只哑光白瓷杯，晨光透过薄纱，在桌面上投下叶影。',
    image: '/samples/styles/daylight.webp',
    featured: true
  },
  {
    templateId: '1004',
    num: '02',
    title: '风景壁纸',
    subtitle: '晴空治愈 · 山湖光影 · 宽幅构图',
    promptHint: '群山环抱的湖面上，一叶白帆驶过，远处山顶覆着薄雪。',
    image: '/samples/styles/sunny.webp'
  },
  {
    templateId: '1002',
    num: '03',
    title: '灵感插画',
    subtitle: '水彩绘本 · 轻盈笔触 · 故事氛围',
    promptHint: '红顶小屋藏在山腰，松林间漂着一层薄雾。',
    image: '/samples/styles/watercolor.webp'
  }
]

const moreTopics = [
  { templateId: '1003', title: '人像写真', image: '/samples/styles/breeze.webp' },
  { templateId: '1005', title: '室内设计', image: '/samples/styles/nordic.webp' },
  { templateId: '1007', title: '国风艺术', image: '/samples/styles/mineral.webp' },
  { templateId: '1008', title: '创意海报', image: '/samples/styles/scifi.webp' }
]

const practiceSteps = [
  {
    num: '01',
    title: '写下主体',
    desc: '先说你想画什么，环境和光线可以晚点再补。'
  },
  {
    num: '02',
    title: '选择画风',
    desc: '试试看同一件物品在不同光线下的样子。正式生成前会请你核对报价。'
  },
  {
    num: '03',
    title: '比一比，留一张',
    desc: '把两张作品并排，选出你喜欢的版本。失败的图片会返还对应算力。'
  }
]

const hasPinia = Boolean(getActivePinia())
const authStore = hasPinia ? useAuthStore() : null
const uiStore = hasPinia ? useUiStore() : null

const flowerIndex = ref(0)
const compareOpen = ref(false)
const comparePercent = ref(50)
const practiceOpen = ref(false)
const lightboxOpen = ref(false)
const setsSectionRef = ref<HTMLElement | null>(null)
const rhythmSectionRef = ref<HTMLElement | null>(null)
const setsRevealed = ref(typeof IntersectionObserver === 'undefined')
const rhythmRevealed = ref(typeof IntersectionObserver === 'undefined')
const isScrolled = ref(false)

// Restrained ambient spotlight & gentle arch parallax (fine mouse pointer only)
const heroSpot = ref({ x: 66, y: 40, active: false })
const archTilt = ref({ rx: 0, ry: 0, imgX: 0, imgY: 0 })

const heroSpotlightStyle = computed(() => ({
  '--spot-x': `${heroSpot.value.x}%`,
  '--spot-y': `${heroSpot.value.y}%`,
  '--spot-opacity': heroSpot.value.active ? '0.85' : '0.4'
}))

const posterTransformStyle = computed(() => ({
  '--rx': `${archTilt.value.rx}deg`,
  '--ry': `${archTilt.value.ry}deg`,
  '--img-x': `${archTilt.value.imgX}px`,
  '--img-y': `${archTilt.value.imgY}px`
}))

function onHeroPointerMove(event: PointerEvent): void {
  if (event.pointerType !== 'mouse') return
  const target = event.currentTarget as HTMLElement | null
  if (!target) return
  const rect = target.getBoundingClientRect()
  if (rect.width <= 0 || rect.height <= 0) return
  const nx = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width))
  const ny = Math.max(0, Math.min(1, (event.clientY - rect.top) / rect.height))
  heroSpot.value = { x: nx * 100, y: ny * 100, active: true }
  archTilt.value = {
    rx: Number(((0.5 - ny) * 2.4).toFixed(2)),
    ry: Number(((nx - 0.5) * 3.0).toFixed(2)),
    imgX: Number(((0.5 - nx) * 6).toFixed(2)),
    imgY: Number(((0.5 - ny) * 5).toFixed(2))
  }
}

function onHeroPointerLeave(): void {
  heroSpot.value = { x: 66, y: 40, active: false }
  archTilt.value = { rx: 0, ry: 0, imgX: 0, imgY: 0 }
}

function onWindowScroll(): void {
  isScrolled.value = (window.scrollY || 0) > 24
}

const currentFlower = computed(() => flowers[flowerIndex.value])
const nextFlower = computed(() => flowers[(flowerIndex.value + 1) % flowers.length])
const isLoggedIn = computed(() => Boolean(authStore?.isLoggedIn))

function setFlower(index: number): void {
  flowerIndex.value = index
}

function cycleComparePair(): void {
  flowerIndex.value = (flowerIndex.value + 1) % flowers.length
  comparePercent.value = 50
}

function scrollToSection(id: string): void {
  document.getElementById(id)?.scrollIntoView({ behavior: 'smooth' })
}

let prefetchedPlaza = false
let idlePrefetchId: number | null = null
let revealObserver: IntersectionObserver | null = null

function prefetchPlaza(): void {
  if (prefetchedPlaza) return
  prefetchedPlaza = true
  void import('@/views/PlazaView.vue')
  if (typeof Image !== 'undefined') {
    const urls = [
      ...starterTopics.map((item) => item.image),
      ...references.slice(0, 4).map((item) => referenceImage(item))
    ]
    for (const src of urls) {
      const img = new Image()
      img.decoding = 'async'
      img.src = src
    }
  }
}

function onEnterWorkspace(event: MouseEvent): void {
  prefetchPlaza()
  setShellTransitionIntent({
    origin: capturePointerOrigin(event)
  })
}

function onEnterFromPractice(event: MouseEvent): void {
  practiceOpen.value = false
  onEnterWorkspace(event)
}

function openAuthModal(): void {
  prefetchPlaza()
  uiStore?.openLoginModal('登录后可查看实时报价、保存私人作品与同步创作记录。', undefined, {
    keepRoute: true,
    returnTo: '/plaza'
  })
}

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key !== 'Escape') return
  if (lightboxOpen.value) lightboxOpen.value = false
  else if (compareOpen.value) compareOpen.value = false
  else if (practiceOpen.value) practiceOpen.value = false
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeydown)
  window.addEventListener('scroll', onWindowScroll, { passive: true })
  onWindowScroll()
  const w = window as Window & {
    requestIdleCallback?: (cb: () => void, opts?: { timeout: number }) => number
    cancelIdleCallback?: (id: number) => void
  }
  if (typeof w.requestIdleCallback === 'function') {
    idlePrefetchId = w.requestIdleCallback(() => prefetchPlaza(), { timeout: 1000 })
  } else {
    idlePrefetchId = window.setTimeout(() => prefetchPlaza(), 600)
  }

  if (typeof IntersectionObserver !== 'undefined') {
    revealObserver = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (!entry.isIntersecting) continue
          if (entry.target === setsSectionRef.value) setsRevealed.value = true
          if (entry.target === rhythmSectionRef.value) rhythmRevealed.value = true
          revealObserver?.unobserve(entry.target)
        }
      },
      { threshold: 0.12 }
    )
    if (setsSectionRef.value) revealObserver.observe(setsSectionRef.value)
    if (rhythmSectionRef.value) revealObserver.observe(rhythmSectionRef.value)
  } else {
    setsRevealed.value = true
    rhythmRevealed.value = true
  }
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
  window.removeEventListener('scroll', onWindowScroll)
  revealObserver?.disconnect()
  revealObserver = null
  if (idlePrefetchId !== null) {
    const w = window as Window & { cancelIdleCallback?: (id: number) => void }
    if (typeof w.cancelIdleCallback === 'function') {
      w.cancelIdleCallback(idlePrefetchId)
    } else {
      window.clearTimeout(idlePrefetchId)
    }
    idlePrefetchId = null
  }
})
</script>

<template>
  <div class="welcome-page" :style="heroSpotlightStyle">
    <div class="welcome-ambient" aria-hidden="true" />
    <div class="paper-grain" aria-hidden="true" />

    <!-- Editorial Gallery Masthead -->
    <div class="mast-wrap" :class="{ 'is-scrolled': isScrolled }">
      <header class="leaf mast">
        <RouterLink to="/" class="brand" aria-label="灵绘 LingCanvas">
          <span class="brand-badge" data-vt-brand="welcome" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="18" height="18" />
          </span>
          <span class="brand-zh">灵绘</span>
          <span class="brand-en">LingCanvas</span>
        </RouterLink>

        <nav class="mast-nav" aria-label="页面导览">
          <button type="button" class="nav-link" @click="scrollToSection('sets')">画风主题</button>
          <button type="button" class="nav-link" @click="scrollToSection('rhythm')">创作节拍</button>
          <button type="button" class="nav-link" @click="practiceOpen = true">流程说明</button>
        </nav>

        <RouterLink
          v-if="isLoggedIn"
          to="/plaza"
          class="mast-pill"
          @mouseenter="prefetchPlaza"
          @focus="prefetchPlaza"
          @click="onEnterWorkspace"
        >
          <span>进入工作室</span>
          <PhArrowUpRight :size="15" aria-hidden="true" />
        </RouterLink>
        <button v-else type="button" class="mast-pill" @click="openAuthModal">
          <span>登录 / 注册</span>
          <PhArrowUpRight :size="15" aria-hidden="true" />
        </button>
      </header>
    </div>

    <!-- First Fold: Curatorial Magnolia Hero -->
    <main>
      <section
        class="leaf flower"
        aria-label="灵绘主视觉展示"
        @pointermove="onHeroPointerMove"
        @pointerleave="onHeroPointerLeave"
      >
        <div class="hero-copy">
          <div class="flow">
            <span class="flow-line" aria-hidden="true" />
            <span class="flow-text">灵绘 · AI 视觉创作工作室</span>
          </div>
          <h1>
            <span class="h1-mask"><span class="h1-line line-1">同一朵花，</span></span>
            <span class="h1-mask"><span class="h1-line line-2"><em>三种画法。</em></span></span>
          </h1>
          <p class="hero-desc">
            让一枝白玉兰从镜头走上画纸。轻点右侧画风，观察同一句描述在不同媒介下的光影与笔触。
          </p>

          <div class="floweractions">
            <RouterLink
              to="/plaza"
              class="hero-primary-pill"
              @mouseenter="prefetchPlaza"
              @focus="prefetchPlaza"
              @click="onEnterWorkspace"
            >
              <span>进入灵绘</span>
              <PhArrowRight :size="16" weight="bold" class="hero-primary-arrow" aria-hidden="true" />
            </RouterLink>
            <button type="button" class="inklink" @click="compareOpen = true">
              <PhSlidersHorizontal :size="16" aria-hidden="true" />
              <span>对比笔触</span>
            </button>
          </div>

          <!-- Live Curatorial Prompt & Medium Specimen -->
          <div class="specimen-note" aria-live="polite">
            <div class="specimen-row">
              <span class="specimen-kicker mono">SPECIMEN {{ currentFlower.num }}</span>
              <span class="specimen-subject">主体：琉璃瓶中的白玉兰</span>
            </div>
            <Transition name="specimen-fade" mode="out-in">
              <div :key="currentFlower.id" class="specimen-medium">
                <strong>{{ currentFlower.label }} · {{ currentFlower.medium }}</strong>
                <span>{{ currentFlower.note }}</span>
              </div>
            </Transition>
          </div>
        </div>

        <div class="still" :style="posterTransformStyle">
          <div class="poster-stage">
            <span class="poster-frame-ring" aria-hidden="true" />
            <button
              type="button"
              class="poster"
              :aria-label="`放大查看 ${currentFlower.label}`"
              @click="lightboxOpen = true"
            >
              <Transition name="art-dissolve">
                <img :key="currentFlower.id" :src="currentFlower.image" :alt="currentFlower.alt" class="poster-img" />
              </Transition>
              <span class="poster-sheen" aria-hidden="true" />
              <span class="poster-plate" aria-hidden="true">
                <span class="plate-num mono">{{ currentFlower.num }}</span>
                <span class="plate-sep" />
                <span>{{ currentFlower.label }}</span>
              </span>
              <span class="cap" aria-hidden="true">
                <PhArrowsOutSimple :size="15" />
              </span>
            </button>
            <span class="sign" aria-hidden="true">
              Magnolia &nbsp;/&nbsp;
              <Transition name="sign-flip" mode="out-in">
                <span :key="flowerIndex" class="sign-num">0{{ flowerIndex + 1 }}</span>
              </Transition>
            </span>
          </div>

          <div class="flips" role="group" aria-label="切换白玉兰画风">
            <button
              v-for="(item, idx) in flowers"
              :key="item.id"
              type="button"
              :aria-pressed="flowerIndex === idx"
              @click="setFlower(idx)"
            >
              <img :src="item.image" alt="" />
              <span>{{ item.label }}</span>
            </button>
          </div>
        </div>
      </section>

      <!-- Second Fold: Compact Single-Row Asymmetric Gallery Horizon -->
      <section
        id="sets"
        ref="setsSectionRef"
        class="leaf wcontent"
        :class="{ 'is-revealed': setsRevealed }"
        aria-label="选择创作主题"
      >
        <div class="section-meta-bar">
          <span class="section-index mono">01 &nbsp;/&nbsp; CURATED THEMES</span>
          <RouterLink
            to="/plaza"
            class="section-more-link"
            @mouseenter="prefetchPlaza"
            @focus="prefetchPlaza"
            @click="onEnterWorkspace"
          >
            <span>进入全部发现广场</span>
            <PhArrowUpRight :size="15" aria-hidden="true" />
          </RouterLink>
        </div>

        <div class="wcontent-head">
          <h2>下一幅，想画什么？</h2>
          <small class="wcontent-note">点击主题直达对应画布</small>
        </div>

        <div class="spread-grid">
          <RouterLink
            v-for="(item, idx) in starterTopics"
            :key="item.templateId"
            :to="{ path: '/plaza', query: { topic: item.templateId } }"
            class="spread-card"
            :class="{ 'is-featured': item.featured }"
            :style="{ '--card-index': idx }"
            @mouseenter="prefetchPlaza"
            @focus="prefetchPlaza"
            @click="onEnterWorkspace"
          >
            <div class="spread-media" :data-vt-topic="item.templateId">
              <img :src="item.image" :alt="item.title" decoding="async" />
              <span class="spread-corner-num mono" aria-hidden="true">{{ item.num }}</span>
            </div>
            <div class="spread-bar">
              <div>
                <h3>{{ item.title }}</h3>
                <small>{{ item.subtitle }}</small>
              </div>
              <PhArrowUpRight :size="16" class="trio-arrow" aria-hidden="true" />
            </div>
          </RouterLink>
        </div>

        <!-- Architectural Index Strip for Additional Real Plaza Topics -->
        <div class="more-topics-row" aria-label="更多画风入口">
          <span class="more-topics-label">更多画风</span>
          <div class="more-topics-links">
            <RouterLink
              v-for="item in moreTopics"
              :key="item.templateId"
              :to="{ path: '/plaza', query: { topic: item.templateId } }"
              class="more-topic-chip"
              @mouseenter="prefetchPlaza"
              @focus="prefetchPlaza"
              @click="onEnterWorkspace"
            >
              <img :src="item.image" alt="" loading="lazy" decoding="async" />
              <span>{{ item.title }}</span>
              <PhArrowUpRight :size="13" class="chip-arrow" aria-hidden="true" />
            </RouterLink>
          </div>
        </div>
      </section>

      <!-- Third Fold: Minimalist Hairline 3-Step Studio Rhythm -->
      <section
        id="rhythm"
        ref="rhythmSectionRef"
        class="leaf rhythm-band"
        :class="{ 'is-revealed': rhythmRevealed }"
        aria-label="三步创作节拍"
      >
        <div class="section-meta-bar">
          <span class="section-index mono">02 &nbsp;/&nbsp; STUDIO RHYTHM</span>
          <button type="button" class="section-more-link" @click="compareOpen = true">
            <span>先比一比白玉兰笔触</span>
            <PhSlidersHorizontal :size="14" aria-hidden="true" />
          </button>
        </div>

        <div class="rhythm-head">
          <h2>从一句描述，到满意定稿。</h2>
        </div>

        <ol class="rhythm-list">
          <li v-for="(step, idx) in practiceSteps" :key="step.num" class="rhythm-item" :style="{ '--step-index': idx }">
            <span class="rhythm-num mono">{{ step.num }}</span>
            <h3>{{ step.title }}</h3>
            <p>{{ step.desc }}</p>
          </li>
        </ol>
      </section>

      <!-- Closing Editorial Invitation -->
      <section class="leaf closing-band" aria-label="进入工作室">
        <div class="closing-inner">
          <span class="closing-kicker mono">LINGCANVAS STUDIO</span>
          <h2>把脑海里的光影，<br />落到画纸上。</h2>
          <div class="closing-actions">
            <RouterLink
              to="/plaza"
              class="hero-primary-pill"
              @mouseenter="prefetchPlaza"
              @focus="prefetchPlaza"
              @click="onEnterWorkspace"
            >
              <span>进入灵绘工作室</span>
              <PhArrowRight :size="16" weight="bold" class="hero-primary-arrow" aria-hidden="true" />
            </RouterLink>
          </div>
        </div>
      </section>
    </main>

    <footer class="leaf welcome-footer">
      <small>灵绘 LingCanvas · AI 视觉创作工作室</small>
      <RouterLink
        to="/plaza"
        class="footer-link"
        @mouseenter="prefetchPlaza"
        @focus="prefetchPlaza"
        @click="onEnterWorkspace"
      >
        发现广场 ↗
      </RouterLink>
    </footer>

    <!-- Interactive Magnolia Brushwork Compare Dialog -->
    <Teleport to="body">
      <div
        v-if="compareOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="白玉兰对比笔触"
        @click.self="compareOpen = false"
        @keydown.esc="compareOpen = false"
      >
        <div class="modal-card petals-modal">
          <div class="dialog-head">
            <h2>白玉兰 · 对比笔触</h2>
            <button type="button" class="dialog-close" aria-label="关闭" @click="compareOpen = false">
              <PhX :size="18" />
            </button>
          </div>

          <div class="petals-body">
            <div class="bloom-split" :style="{ '--v': `${comparePercent}%` }">
              <img :src="nextFlower.image" :alt="nextFlower.label" class="bloom-base" />
              <img :src="currentFlower.image" :alt="currentFlower.label" class="bloom-overlay" />
              <div class="bloom-divider" aria-hidden="true">
                <b><PhArrowsLeftRight :size="16" /></b>
              </div>
              <input
                v-model.number="comparePercent"
                type="range"
                min="0"
                max="100"
                step="1"
                class="bloom-range"
                aria-label="拖动对比画风"
              />
            </div>

            <div class="bloom-labels">
              <strong>{{ currentFlower.label }}</strong>
              <small>左右拖动对比</small>
              <strong>{{ nextFlower.label }}</strong>
            </div>

            <button type="button" class="btn btn-secondary btn-block" @click="cycleComparePair">
              换一组画风 →
            </button>
          </div>
        </div>
      </div>

      <!-- Practice / Workflow 3-Step Modal -->
      <div
        v-if="practiceOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="创作流程"
        @click.self="practiceOpen = false"
        @keydown.esc="practiceOpen = false"
      >
        <div class="modal-card practice-modal">
          <div class="dialog-head">
            <h2>从一句描述开始</h2>
            <button type="button" class="dialog-close" aria-label="关闭" @click="practiceOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="practice-body">
            <div v-for="step in practiceSteps" :key="step.num" class="practice-step">
              <strong>{{ step.num }} &nbsp;{{ step.title }}</strong>
              <p>{{ step.desc }}</p>
            </div>
            <RouterLink
              to="/plaza"
              class="btn btn-primary btn-block"
              @mouseenter="prefetchPlaza"
              @click="onEnterFromPractice"
            >
              <span>进入灵绘</span>
              <PhArrowRight :size="15" weight="bold" />
            </RouterLink>
          </div>
        </div>
      </div>

      <!-- Magnolia Fullscreen Zoom -->
      <div
        v-if="lightboxOpen"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        :aria-label="`白玉兰 · ${currentFlower.label}`"
        @click.self="lightboxOpen = false"
        @keydown.esc="lightboxOpen = false"
      >
        <div class="modal-card zoom-modal">
          <div class="dialog-head">
            <h2>白玉兰 · {{ currentFlower.label }}</h2>
            <button type="button" class="dialog-close" aria-label="关闭" @click="lightboxOpen = false">
              <PhX :size="18" />
            </button>
          </div>
          <div class="zoom-body">
            <img :src="currentFlower.image" :alt="currentFlower.alt" class="zoom-img" />
            <small>画风示例参考图 · 进入发现广场后可用一句描述生成你的专属作品</small>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.welcome-page {
  position: relative;
  min-height: 100dvh;
  background: var(--bg-warm, #fbfaf7);
  color: var(--text-primary);
  overflow-x: clip;
}

.welcome-ambient {
  position: fixed;
  inset: 0;
  pointer-events: none;
  z-index: 0;
  background: radial-gradient(
    720px circle at var(--spot-x, 66%) var(--spot-y, 40%),
    rgba(176, 154, 118, 0.11),
    rgba(251, 250, 247, 0) 68%
  );
  opacity: var(--spot-opacity, 0.4);
  transition: opacity 480ms var(--ease-out);
}

/* Subtle warm cotton-paper texture */
.paper-grain {
  position: fixed;
  inset: 0;
  pointer-events: none;
  z-index: 0;
  opacity: 0.028;
  background-image: url("data:image/svg+xml,%3Csvg viewBox='0 0 180 180' xmlns='http://www.w3.org/2000/svg'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='0.82' numOctaves='3' stitchTiles='stitch'/%3E%3C/filter%3E%3Crect width='100%25' height='100%25' filter='url(%23n)'/%3E%3C/svg%3E");
}

.leaf {
  position: relative;
  z-index: 1;
  width: min(88%, 1360px);
  margin: 0 auto;
}

/* Header */
.mast-wrap {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  transition: background-color 260ms var(--ease-out), border-color 260ms var(--ease-out), backdrop-filter 260ms var(--ease-out);
  border-bottom: 1px solid transparent;
}

.mast-wrap.is-scrolled {
  background: rgba(251, 250, 247, 0.88);
  backdrop-filter: blur(14px);
  -webkit-backdrop-filter: blur(14px);
  border-bottom-color: rgba(113, 99, 80, 0.12);
}

.mast {
  height: 82px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  transition: height 260ms var(--ease-out);
}

.mast-wrap.is-scrolled .mast {
  height: 66px;
}

.brand {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  color: var(--text-primary);
}

.brand-badge {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  background: #18181b;
  display: inline-grid;
  place-items: center;
  padding: 5px;
  flex-shrink: 0;
}

.brand-zh {
  font-size: 18px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.brand-en {
  font-size: 13.5px;
  font-weight: 500;
  color: #696259;
}

.mast-nav {
  display: flex;
  align-items: center;
  gap: 32px;
  color: #5e5a52;
}

.nav-link {
  border: 0;
  background: transparent;
  padding: 6px 2px;
  font-size: 14px;
  font-weight: 500;
  color: inherit;
  transition: color var(--transition-fast);
}

.nav-link:hover {
  color: var(--text-primary);
}

.mast-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 40px;
  padding: 0 18px;
  border-radius: 10px;
  border: 1px solid #d8d3c8;
  background: rgba(255, 255, 255, 0.55);
  color: var(--text-primary);
  font-size: 13.5px;
  font-weight: 560;
  transition: background-color var(--transition-fast), border-color var(--transition-fast), transform var(--transition-fast);
}

.mast-pill:hover {
  background: #ffffff;
  border-color: #bcb6a8;
  transform: translateY(-0.5px);
}

.mast-pill:active {
  transform: scale(0.985);
}

/* Hero Fold */
.flower {
  display: grid;
  grid-template-columns: minmax(0, 1.04fr) minmax(0, 0.96fr);
  align-items: center;
  gap: clamp(36px, 5.5vw, 88px);
  min-height: calc(100dvh - 82px);
  padding: 2vh 0 7vh;
}

.hero-copy {
  max-width: 560px;
}

.flow {
  display: flex;
  align-items: center;
  gap: 13px;
  color: #7a6d59;
  font-size: 12.5px;
  font-weight: 520;
  letter-spacing: 0.12em;
}

.flow-line {
  width: 30px;
  height: 1px;
  background: #9f8f76;
  transform-origin: left center;
}

.hero-copy h1 {
  margin: 20px 0 22px;
  font-family: var(--font-serif);
  font-size: clamp(48px, 5.2vw, 88px);
  font-weight: 500;
  line-height: 1.16;
  letter-spacing: -0.045em;
  color: var(--text-primary);
  text-wrap: balance;
}

.h1-mask {
  display: block;
  overflow: hidden;
  padding: 0.04em 0;
}

.h1-line {
  display: block;
}

.hero-copy h1 em {
  font-style: normal;
  color: var(--ink-warm, #716350);
}

.hero-desc {
  margin: 0;
  color: #5e5a52;
  font-size: clamp(15px, 1.15vw, 17.5px);
  line-height: 1.88;
  max-width: 28em;
  text-wrap: pretty;
}

.floweractions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: clamp(20px, 2.4vw, 34px);
  margin-top: 30px;
}

.hero-primary-pill {
  position: relative;
  overflow: hidden;
  display: inline-flex;
  align-items: center;
  gap: 18px;
  min-height: 48px;
  padding: 0 26px;
  border-radius: 12px;
  background: #18181b;
  color: #ffffff;
  font-size: 15px;
  font-weight: 560;
  letter-spacing: 0.01em;
  box-shadow: 0 1px 2px rgba(24, 24, 27, 0.12);
  transition: background-color 200ms var(--ease-out), transform 180ms var(--ease-out), box-shadow 220ms var(--ease-out);
}

.hero-primary-pill:hover {
  background: #2c2c31;
  transform: translateY(-1px);
  box-shadow: 0 10px 24px -10px rgba(24, 24, 27, 0.34);
}

.hero-primary-pill:active {
  transform: scale(0.98);
}

.hero-primary-arrow {
  transition: transform 220ms var(--ease-out);
}

.hero-primary-pill:hover .hero-primary-arrow {
  transform: translateX(3px);
}

.inklink {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: 0;
  border-bottom: 1px solid #b5a892;
  background: transparent;
  padding: 8px 0;
  color: #655943;
  font-size: 14.5px;
  font-weight: 500;
  transition: color var(--transition-fast), border-color var(--transition-fast);
}

.inklink:hover {
  color: var(--text-primary);
  border-color: var(--text-primary);
}

/* Curatorial Live Specimen Slip */
.specimen-note {
  margin-top: 42px;
  padding-top: 20px;
  border-top: 1px solid rgba(113, 99, 80, 0.18);
  display: grid;
  gap: 8px;
  max-width: 440px;
}

.specimen-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.specimen-kicker {
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.1em;
  color: #746652;
}

.specimen-subject {
  font-size: 12.5px;
  color: #6b655c;
}

.specimen-medium {
  display: grid;
  gap: 3px;
}

.specimen-medium strong {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}

.specimen-medium span {
  font-size: 13px;
  line-height: 1.6;
  color: #6b655c;
}

.specimen-fade-enter-active,
.specimen-fade-leave-active {
  transition: opacity 220ms var(--ease-out), transform 220ms var(--ease-out);
}

.specimen-fade-enter-from {
  opacity: 0;
  transform: translateY(4px);
}

.specimen-fade-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

/* Right Arched Magnolia Frame */
.still {
  position: relative;
  width: min(100%, 58svh);
  justify-self: center;
  display: flex;
  flex-direction: column;
  align-items: center;
}

.poster-stage {
  position: relative;
  width: 100%;
  perspective: 1200px;
}

/* Delicate architectural offset arch hairline */
.poster-frame-ring {
  position: absolute;
  inset: -10px -10px 12px 12px;
  border-radius: 45% 45% 8px 8px / 32% 32% 8px 8px;
  border: 1px solid rgba(113, 99, 80, 0.22);
  pointer-events: none;
}

.poster {
  width: 100%;
  height: clamp(380px, 60svh, 720px);
  display: block;
  position: relative;
  padding: 0;
  border: 1px solid rgba(113, 99, 80, 0.14);
  border-radius: 45% 45% 8px 8px / 32% 32% 8px 8px;
  overflow: hidden;
  background: #ece8de;
  box-shadow: 0 24px 56px -26px rgba(48, 39, 29, 0.22);
  transform: rotateX(var(--rx, 0deg)) rotateY(var(--ry, 0deg));
  transition: box-shadow 420ms var(--ease-out), transform 500ms var(--ease-out);
}

.poster:hover {
  box-shadow: 0 30px 68px -22px rgba(48, 39, 29, 0.28);
}

.poster-img {
  position: absolute;
  inset: -2.5%;
  width: 105%;
  height: 105%;
  object-fit: cover;
  transform: translate3d(var(--img-x, 0px), var(--img-y, 0px), 0) scale(1);
  transition: transform 640ms var(--ease-out);
}

.poster:hover .poster-img {
  transform: translate3d(var(--img-x, 0px), var(--img-y, 0px), 0) scale(1.028);
}

.poster-sheen {
  position: absolute;
  inset: 0;
  z-index: 3;
  pointer-events: none;
  background: radial-gradient(
    380px circle at var(--spot-x, 60%) var(--spot-y, 35%),
    rgba(255, 255, 255, 0.14),
    transparent 65%
  );
  opacity: 0;
  transition: opacity 380ms var(--ease-out);
}

.poster:hover .poster-sheen {
  opacity: 1;
}

.poster-plate {
  position: absolute;
  left: 14px;
  bottom: 14px;
  z-index: 4;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-radius: 8px;
  background: rgba(251, 250, 247, 0.9);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  border: 1px solid rgba(113, 99, 80, 0.14);
  font-size: 12.5px;
  font-weight: 560;
  color: var(--text-primary);
}

.plate-num {
  font-size: 11px;
  color: #70624d;
}

.plate-sep {
  width: 1px;
  height: 10px;
  background: rgba(113, 99, 80, 0.26);
}

.art-dissolve-enter-active {
  transition: opacity 440ms var(--ease-out), transform 520ms var(--ease-out), filter 440ms var(--ease-out);
  z-index: 2;
}

.art-dissolve-leave-active {
  transition: opacity 360ms var(--ease-out), transform 440ms var(--ease-out);
  z-index: 1;
}

.art-dissolve-enter-from {
  opacity: 0;
  transform: scale(1.05);
  filter: blur(3px);
}

.art-dissolve-leave-to {
  opacity: 0;
  transform: scale(0.985);
}

.cap {
  position: absolute;
  right: 14px;
  bottom: 14px;
  z-index: 4;
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: rgba(251, 250, 247, 0.9);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  border: 1px solid rgba(113, 99, 80, 0.14);
  color: var(--text-primary);
  display: grid;
  place-items: center;
  transition: transform var(--transition-fast), background-color var(--transition-fast);
}

.poster:hover .cap {
  background: #ffffff;
  transform: scale(1.05);
}

.sign {
  font: italic 16px Georgia, serif;
  position: absolute;
  right: -36px;
  top: 46%;
  writing-mode: vertical-rl;
  letter-spacing: 0.08em;
  color: #8a7c66;
}

.sign-num {
  display: inline-block;
}

.sign-flip-enter-active,
.sign-flip-leave-active {
  transition: opacity 220ms var(--ease-out), transform 240ms var(--ease-out);
}

.sign-flip-enter-from {
  opacity: 0;
  transform: translateY(6px);
}

.sign-flip-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}

/* Tactile Gallery Medium Switcher Tray */
.flips {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin-top: 20px;
  padding: 5px;
  border-radius: 13px;
  background: #f2eee5;
  border: 1px solid rgba(113, 99, 80, 0.14);
}

.flips button {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: 1px solid transparent;
  border-radius: 9px;
  background: transparent;
  padding: 6px 12px 6px 6px;
  font-size: 13.5px;
  font-weight: 500;
  color: #6c665c;
  transition:
    color 180ms var(--ease-out),
    background-color 200ms var(--ease-out),
    border-color 200ms var(--ease-out),
    box-shadow 200ms var(--ease-out);
}

.flips button:hover {
  color: #1f1e1c;
}

.flips button[aria-pressed='true'] {
  color: #18181b;
  background: #ffffff;
  border-color: rgba(113, 99, 80, 0.14);
  box-shadow: 0 2px 8px rgba(48, 39, 29, 0.07);
  font-weight: 600;
}

.flips img {
  width: 28px;
  height: 28px;
  border-radius: 6px;
  object-fit: cover;
}

/* Shared Editorial Section Header */
.section-meta-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}

.section-index {
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.1em;
  color: #746652;
}

.section-more-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 0;
  background: transparent;
  padding: 4px 0;
  font-size: 13.5px;
  font-weight: 540;
  color: #5e5a52;
  transition: color var(--transition-fast);
}

.section-more-link:hover {
  color: var(--text-primary);
}

/* Second Fold: Compact Single-Row Asymmetric Gallery Horizon */
.wcontent {
  padding: 64px 0 56px;
  border-top: 1px solid rgba(113, 99, 80, 0.16);
}

.wcontent-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.wcontent-head h2,
.rhythm-head h2 {
  margin: 0;
  font-family: var(--font-serif);
  font-size: clamp(28px, 2.6vw, 42px);
  font-weight: 500;
  line-height: 1.18;
  letter-spacing: -0.03em;
  color: var(--text-primary);
}

.wcontent-note {
  font-size: 13.5px;
  color: #6b655c;
  white-space: nowrap;
}

.spread-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.48fr) minmax(0, 1fr) minmax(0, 1fr);
  gap: 20px;
  margin-top: 28px;
}

.spread-card {
  display: flex;
  flex-direction: column;
  gap: 11px;
  color: var(--text-primary);
  min-width: 0;
}

.spread-media {
  position: relative;
  overflow: hidden;
  border-radius: 12px;
  border: 1px solid rgba(113, 99, 80, 0.14);
  background: #ece8de;
  height: clamp(220px, 23vw, 310px);
  transition: border-color 260ms var(--ease-out), box-shadow 300ms var(--ease-out);
}

.spread-card:hover .spread-media {
  border-color: rgba(113, 99, 80, 0.3);
  box-shadow: 0 16px 34px -20px rgba(48, 39, 29, 0.22);
}

.spread-media img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform 480ms var(--ease-out);
}

.spread-card:hover .spread-media img {
  transform: scale(1.032);
}

.spread-corner-num {
  position: absolute;
  top: 11px;
  left: 11px;
  padding: 2px 7px;
  border-radius: 6px;
  background: rgba(251, 250, 247, 0.88);
  backdrop-filter: blur(8px);
  border: 1px solid rgba(113, 99, 80, 0.14);
  font-size: 11px;
  font-weight: 600;
  color: #655943;
}

.spread-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  padding: 0 2px;
}

.spread-bar h3 {
  margin: 0;
  font-size: 15.5px;
  font-weight: 620;
  letter-spacing: -0.01em;
}

.spread-bar small {
  display: block;
  margin-top: 2px;
  font-size: 12.5px;
  color: #706a60;
}

.trio-arrow {
  color: #6b655c;
  flex-shrink: 0;
  margin-top: 2px;
  transition: transform 240ms var(--ease-out), color 200ms ease;
}

.spread-card:hover .trio-arrow {
  transform: translate(3px, -3px);
  color: var(--text-primary);
}

/* Curated More-Topics Index Strip */
.more-topics-row {
  margin-top: 26px;
  padding-top: 18px;
  border-top: 1px solid rgba(113, 99, 80, 0.14);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.more-topics-label {
  font-size: 13px;
  font-weight: 550;
  color: #696259;
  letter-spacing: 0.04em;
}

.more-topics-links {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.more-topic-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 5px 12px 5px 5px;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.72);
  border: 1px solid rgba(113, 99, 80, 0.14);
  font-size: 13.5px;
  font-weight: 540;
  color: var(--text-primary);
  transition: background-color 180ms var(--ease-out), border-color 180ms var(--ease-out), transform 180ms var(--ease-out);
}

.more-topic-chip:hover {
  background: #ffffff;
  border-color: rgba(113, 99, 80, 0.32);
  transform: translateY(-1px);
}

.more-topic-chip img {
  width: 26px;
  height: 26px;
  border-radius: 6px;
  object-fit: cover;
}

.chip-arrow {
  color: #82735e;
  transition: transform 200ms var(--ease-out);
}

.more-topic-chip:hover .chip-arrow {
  transform: translate(2px, -2px);
  color: var(--text-primary);
}

/* Third Fold: Minimalist Hairline 3-Step Studio Rhythm */
.rhythm-band {
  padding: 64px 0;
  border-top: 1px solid rgba(113, 99, 80, 0.16);
}

.rhythm-list {
  list-style: none;
  margin: 34px 0 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: clamp(24px, 3.6vw, 52px);
}

.rhythm-item {
  padding-top: 22px;
  border-top: 1px solid rgba(113, 99, 80, 0.24);
  display: grid;
  align-content: start;
  gap: 10px;
}

.rhythm-num {
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.08em;
  color: #746652;
}

.rhythm-item h3 {
  margin: 4px 0 0;
  font-family: var(--font-serif);
  font-size: 22px;
  font-weight: 500;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.rhythm-item p {
  margin: 0;
  font-size: 14px;
  line-height: 1.78;
  color: #625d55;
  text-wrap: pretty;
}

/* Closing Editorial Band */
.closing-band {
  padding: 58px 0 72px;
  border-top: 1px solid rgba(113, 99, 80, 0.16);
}

.closing-inner {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 20px;
}

.closing-kicker {
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.14em;
  color: #746652;
}

.closing-inner h2 {
  margin: 0;
  font-family: var(--font-serif);
  font-size: clamp(32px, 3.6vw, 56px);
  font-weight: 500;
  line-height: 1.2;
  letter-spacing: -0.035em;
  color: var(--text-primary);
}

.closing-actions {
  margin-top: 8px;
}

/* Quiet Editorial Opening & Scroll Reveal */
@media (prefers-reduced-motion: no-preference) {
  .mast {
    animation: w-drop-in 420ms var(--ease-out) both;
  }

  .flow-line {
    animation: w-line-draw 480ms var(--ease-out) 60ms both;
  }

  .flow-text {
    animation: w-fade-right 440ms var(--ease-out) 90ms both;
  }

  .h1-line.line-1 {
    animation: w-mask-rise 600ms var(--ease-out) 110ms both;
  }

  .h1-line.line-2 {
    animation: w-mask-rise 620ms var(--ease-out) 190ms both;
  }

  .hero-desc {
    animation: w-float-up 520ms var(--ease-out) 260ms both;
  }

  .floweractions {
    animation: w-float-up 520ms var(--ease-out) 320ms both;
  }

  .specimen-note {
    animation: w-float-up 540ms var(--ease-out) 380ms both;
  }

  .poster {
    animation: w-arch-unveil 720ms var(--ease-out) 140ms backwards;
  }

  .sign {
    animation: w-fade-in 520ms var(--ease-out) 380ms both;
  }

  .flips {
    animation: w-float-up 520ms var(--ease-out) 360ms both;
  }

  .wcontent .wcontent-head,
  .wcontent .spread-card,
  .rhythm-band .rhythm-head,
  .rhythm-band .rhythm-item {
    opacity: 0;
    transform: translateY(16px);
    transition:
      opacity 560ms var(--ease-out),
      transform 560ms var(--ease-out);
  }

  .wcontent.is-revealed .wcontent-head,
  .rhythm-band.is-revealed .rhythm-head {
    opacity: 1;
    transform: translateY(0);
  }

  .wcontent.is-revealed .spread-card {
    opacity: 1;
    transform: translateY(0);
    transition-delay: calc(60ms + var(--card-index, 0) * 80ms);
  }

  .rhythm-band.is-revealed .rhythm-item {
    opacity: 1;
    transform: translateY(0);
    transition-delay: calc(60ms + var(--step-index, 0) * 80ms);
  }
}

@keyframes w-drop-in {
  from {
    opacity: 0;
    transform: translateY(-8px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes w-line-draw {
  from {
    transform: scaleX(0);
  }
  to {
    transform: scaleX(1);
  }
}

@keyframes w-fade-right {
  from {
    opacity: 0;
    transform: translateX(-6px);
  }
  to {
    opacity: 1;
    transform: translateX(0);
  }
}

@keyframes w-mask-rise {
  from {
    opacity: 0;
    transform: translateY(105%);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes w-float-up {
  from {
    opacity: 0;
    transform: translateY(14px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes w-arch-unveil {
  from {
    opacity: 0;
    transform: translateY(18px) scale(0.97);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}

@keyframes w-fade-in {
  from {
    opacity: 0;
  }
  to {
    opacity: 1;
  }
}

/* Footer */
.welcome-footer {
  padding: 24px 0 40px;
  border-top: 1px solid rgba(113, 99, 80, 0.14);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: #696259;
  font-size: 13px;
}

.footer-link {
  font-weight: 550;
  color: #5e5a52;
}

.footer-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
  text-underline-offset: 3px;
}

/* Dialogs */
.dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 18px 22px;
  border-bottom: 1px solid var(--border-subtle);
}

.dialog-head h2 {
  margin: 0;
  font-size: 18px;
}

.dialog-close {
  width: 34px;
  height: 34px;
  border: 0;
  border-radius: 10px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
}

.petals-modal {
  max-width: min(640px, 94vw);
}

.petals-body {
  padding: 20px 22px 22px;
  display: grid;
  gap: 14px;
}

.bloom-split {
  position: relative;
  width: 100%;
  aspect-ratio: 1;
  border-radius: 12px;
  overflow: hidden;
  background: #ece8de;
}

.bloom-base,
.bloom-overlay {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.bloom-overlay {
  clip-path: inset(0 calc(100% - var(--v, 50%)) 0 0);
}

.bloom-divider {
  position: absolute;
  top: 0;
  bottom: 0;
  left: var(--v, 50%);
  width: 2px;
  background: #ffffff;
  pointer-events: none;
}

.bloom-divider b {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  width: 36px;
  height: 36px;
  border-radius: 50%;
  background: #ffffff;
  display: grid;
  place-items: center;
  box-shadow: 0 2px 10px rgba(0, 0, 0, 0.2);
}

.bloom-range {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: ew-resize;
}

.bloom-labels {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13.5px;
}

.bloom-labels small {
  color: var(--text-muted);
}

.practice-modal {
  max-width: 440px;
}

.practice-body {
  padding: 20px 22px 22px;
  display: grid;
  gap: 16px;
}

.practice-step strong {
  display: block;
  font-size: 15px;
  font-weight: 650;
}

.practice-step p {
  margin: 4px 0 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.65;
}

.zoom-modal {
  max-width: min(760px, 94vw);
}

.zoom-body {
  padding: 18px 22px 22px;
  display: grid;
  gap: 10px;
}

.zoom-img {
  width: 100%;
  max-height: 68dvh;
  object-fit: contain;
  border-radius: 12px;
  background: #f5f3ee;
}

.zoom-body small {
  font-size: 12.5px;
  color: var(--text-muted);
}

@media (max-width: 1020px) {
  .sign {
    display: none;
  }

  .flower {
    min-height: auto;
    padding: 36px 0 56px;
  }

  .hero-copy h1 {
    font-size: 46px;
  }

  .poster {
    height: 430px;
  }

  .spread-grid {
    grid-template-columns: 1fr 1fr;
  }

  .spread-card.is-featured {
    grid-column: 1 / -1;
  }

  .spread-media {
    height: 240px;
  }

  .rhythm-list {
    grid-template-columns: 1fr;
    gap: 28px;
  }
}

@media (max-width: 730px) {
  .mast {
    height: 64px;
  }

  .mast-nav,
  .brand-en {
    display: none;
  }

  .flower {
    display: flex;
    flex-direction: column;
    gap: 32px;
    padding: 20px 0 42px;
  }

  .hero-copy h1 {
    font-size: clamp(34px, 9vw, 48px);
    margin: 14px 0;
  }

  .specimen-note {
    margin-top: 28px;
  }

  .still {
    width: min(100%, 420px);
  }

  .poster-frame-ring {
    inset: -6px -6px 8px 8px;
  }

  .poster {
    height: clamp(300px, 46svh, 440px);
  }

  .flips {
    width: 100%;
    justify-content: space-between;
  }

  .flips button {
    flex: 1;
    justify-content: center;
    padding: 6px 8px 6px 5px;
    font-size: 12.5px;
    gap: 6px;
  }

  .flips img {
    width: 24px;
    height: 24px;
  }

  .wcontent,
  .rhythm-band,
  .closing-band {
    padding: 44px 0;
  }

  .spread-grid {
    grid-template-columns: 1fr;
  }

  .spread-media {
    height: 220px;
  }
}
</style>
