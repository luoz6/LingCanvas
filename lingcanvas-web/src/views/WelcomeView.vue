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

interface FlowerStyle {
  id: string
  label: string
  image: string
  alt: string
}

const flowers: FlowerStyle[] = [
  {
    id: 'glass',
    label: '琉璃棚拍',
    image: '/welcome/magnolia-glass.jpg',
    alt: '琉璃瓶中的白玉兰 · 琉璃棚拍'
  },
  {
    id: 'watercolor',
    label: '透明水彩',
    image: '/welcome/magnolia-watercolor.jpg',
    alt: '琉璃瓶中的白玉兰 · 透明水彩'
  },
  {
    id: 'impasto',
    label: '厚涂油画',
    image: '/welcome/magnolia-impasto.jpg',
    alt: '琉璃瓶中的白玉兰 · 厚涂油画'
  }
]

const starterTopics = [
  {
    templateId: '1001',
    title: '商品场景',
    image: '/samples/styles/daylight.webp'
  },
  {
    templateId: '1004',
    title: '风景壁纸',
    image: '/samples/styles/sunny.webp'
  },
  {
    templateId: '1002',
    title: '灵感插画',
    image: '/samples/styles/watercolor.webp'
  }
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

function scrollToSets(): void {
  document.getElementById('sets')?.scrollIntoView({ behavior: 'smooth' })
}

function openAuthModal(): void {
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

onMounted(() => window.addEventListener('keydown', onWindowKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onWindowKeydown))
</script>

<template>
  <div class="welcome-page">
    <!-- V2 Calm Warm-Alabaster Editorial Header -->
    <header class="leaf mast">
      <RouterLink to="/" class="brand" aria-label="灵绘 LingCanvas">
        <span class="brand-badge" aria-hidden="true">
          <img :src="'/mark.svg'" alt="" width="18" height="18" />
        </span>
        <span class="brand-zh">灵绘</span>
        <span class="brand-en">LingCanvas</span>
      </RouterLink>

      <nav class="mast-nav" aria-label="页面导览">
        <button type="button" class="nav-link" @click="scrollToSets">作品示例</button>
        <button type="button" class="nav-link" @click="practiceOpen = true">创作流程</button>
      </nav>

      <RouterLink v-if="isLoggedIn" to="/plaza" class="mast-pill">
        <span>进入工作室</span>
        <PhArrowUpRight :size="15" aria-hidden="true" />
      </RouterLink>
      <button v-else type="button" class="mast-pill" @click="openAuthModal">
        <span>登录 / 注册</span>
        <PhArrowUpRight :size="15" aria-hidden="true" />
      </button>
    </header>

    <!-- V2 Single-Frame Magnolia Hero -->
    <main>
      <section class="leaf flower" aria-label="灵绘主视觉展示">
        <div class="hero-copy">
          <div class="flow">灵绘 · AI 视觉创作工作室</div>
          <h1>
            同一朵花，<br />
            <em>三种画法。</em>
          </h1>
          <p>让一枝白玉兰从镜头走上画纸。轻点画风，看看光影与笔触的变化。</p>
          <div class="floweractions">
            <RouterLink to="/plaza" class="hero-primary-pill">
              <span>进入灵绘</span>
              <PhArrowRight :size="17" weight="bold" aria-hidden="true" />
            </RouterLink>
            <button type="button" class="inklink" @click="compareOpen = true">
              <PhSlidersHorizontal :size="16" aria-hidden="true" />
              <span>对比笔触</span>
            </button>
          </div>
        </div>

        <div class="still">
          <button
            type="button"
            class="poster"
            :aria-label="`放大查看 ${currentFlower.label}`"
            @click="lightboxOpen = true"
          >
            <Transition name="art-fade" mode="out-in">
              <img :key="currentFlower.id" :src="currentFlower.image" :alt="currentFlower.alt" />
            </Transition>
            <span class="cap" aria-hidden="true">
              <PhArrowsOutSimple :size="16" />
            </span>
          </button>
          <span class="sign" aria-hidden="true">Magnolia &nbsp;/&nbsp; 0{{ flowerIndex + 1 }}</span>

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

      <!-- V2 Second Fold: Clean 3-Card Entry into Plaza -->
      <section id="sets" class="leaf wcontent" aria-label="选择创作主题">
        <div class="wcontent-head">
          <h2>下一幅，想画什么？</h2>
          <small>风格参考 · 选择主题进入广场</small>
        </div>

        <div class="trio">
          <RouterLink
            v-for="item in starterTopics"
            :key="item.templateId"
            :to="{ path: '/plaza', query: { topic: item.templateId } }"
            class="trio-card"
          >
            <div class="trio-media">
              <img :src="item.image" :alt="item.title" loading="lazy" />
            </div>
            <div class="trio-bar">
              <h3>{{ item.title }}</h3>
              <PhArrowUpRight :size="17" aria-hidden="true" />
            </div>
          </RouterLink>
        </div>
      </section>
    </main>

    <footer class="leaf welcome-footer">
      <small>灵绘 LingCanvas · AI 视觉创作工作室</small>
      <RouterLink to="/plaza" class="footer-link">发现广场 ↗</RouterLink>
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
            <RouterLink to="/plaza" class="btn btn-primary btn-block" @click="practiceOpen = false">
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
  min-height: 100dvh;
  background: var(--bg-warm, #fbfaf7);
  color: var(--text-primary);
}

.leaf {
  width: min(88%, 1440px);
  margin: 0 auto;
}

/* Header */
.mast {
  height: 84px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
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
  font-size: 14px;
  font-weight: 500;
  color: var(--text-muted);
}

.mast-nav {
  display: flex;
  align-items: center;
  gap: 34px;
  color: #585753;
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
  min-height: 41px;
  padding: 0 18px;
  border-radius: 40px;
  border: 1px solid #d7d4cc;
  background: transparent;
  color: var(--text-primary);
  font-size: 13.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), border-color var(--transition-fast);
}

.mast-pill:hover {
  background: #ffffff;
  border-color: #c2beb3;
}

/* Hero Fold */
.flower {
  display: grid;
  grid-template-columns: 1fr 1fr;
  align-items: center;
  gap: 6%;
  min-height: calc(100dvh - 84px);
  padding: 2vh 0 6vh;
}

.flow {
  display: flex;
  align-items: center;
  gap: 13px;
  color: #756955;
  font-size: 13px;
  letter-spacing: 0.1em;
}

.flow::before {
  content: '';
  width: 32px;
  height: 1px;
  background: #99896e;
}

.hero-copy h1 {
  margin: 22px 0 22px;
  font-family: var(--font-serif);
  font-size: clamp(50px, 5.4vw, 96px);
  font-weight: 500;
  line-height: 1.24;
  letter-spacing: -0.055em;
  color: var(--text-primary);
}

.hero-copy h1 em {
  font-style: normal;
  color: var(--ink-warm, #716350);
}

.hero-copy p {
  margin: 0;
  color: #635f58;
  font-size: clamp(15.5px, 1.2vw, 19px);
  line-height: 1.95;
  max-width: 25em;
}

.floweractions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: clamp(20px, 2.5vw, 40px);
  margin-top: 30px;
}

.hero-primary-pill {
  display: inline-flex;
  align-items: center;
  gap: 22px;
  padding: 15px 26px;
  border-radius: 40px;
  background: var(--brand-primary);
  color: #ffffff;
  font-size: 15.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), transform var(--transition-fast), box-shadow var(--transition-fast);
}

.hero-primary-pill:hover {
  background: #343437;
  transform: translateY(-1px);
  box-shadow: 0 8px 22px rgba(22, 22, 26, 0.12);
}

.inklink {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: 0;
  border-bottom: 1px solid #a59882;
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

/* Right Arched Magnolia Frame */
.still {
  position: relative;
  width: min(100%, 62svh);
  justify-self: center;
}

.poster {
  width: 100%;
  height: clamp(390px, 64svh, 780px);
  display: block;
  position: relative;
  padding: 0;
  border: 0;
  border-radius: 45% 45% 6px 6px / 32% 32% 6px 6px;
  overflow: hidden;
  background: #ece8de;
}

.poster img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.art-fade-enter-active,
.art-fade-leave-active {
  transition: opacity 200ms ease;
}

.art-fade-enter-from,
.art-fade-leave-to {
  opacity: 0.45;
}

.cap {
  position: absolute;
  right: 14px;
  bottom: 16px;
  width: 38px;
  height: 38px;
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.92);
  color: var(--text-primary);
  display: grid;
  place-items: center;
  transition: transform var(--transition-fast);
}

.poster:hover .cap {
  transform: scale(1.06);
}

.sign {
  font: italic 18px Georgia, serif;
  position: absolute;
  right: -38px;
  top: 48%;
  writing-mode: vertical-rl;
  letter-spacing: 0.06em;
  color: #877964;
}

.flips {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 20px;
  margin-top: 18px;
}

.flips button {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  padding: 0 0 7px;
  font-size: 14px;
  color: #736d65;
  transition: color var(--transition-fast), border-color var(--transition-fast);
}

.flips button:hover {
  color: #201f1d;
}

.flips button[aria-pressed='true'] {
  color: #201f1d;
  border-bottom-color: #30271d;
  font-weight: 600;
}

.flips img {
  width: 32px;
  height: 32px;
  border-radius: 50%;
  object-fit: cover;
}

/* Second Section: Trio Starter Cards */
.wcontent {
  padding: 64px 0;
  border-top: 1px solid #ddd9ce;
}

.wcontent-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
}

.wcontent-head h2 {
  margin: 0;
  font-family: var(--font-serif);
  font-size: clamp(28px, 3vw, 52px);
  font-weight: 500;
  letter-spacing: -0.02em;
}

.wcontent-head small {
  font-size: 13.5px;
  color: var(--text-muted);
}

.trio {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
  margin-top: 32px;
}

.trio-card {
  display: grid;
  gap: 12px;
  color: var(--text-primary);
}

.trio-media {
  overflow: hidden;
  border-radius: 14px;
  aspect-ratio: 1.22;
  background: #ece8de;
}

.trio-media img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform 280ms var(--ease-out), filter 220ms ease;
}

.trio-card:hover .trio-media img {
  transform: scale(1.025);
  filter: brightness(0.96);
}

.trio-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.trio-bar h3 {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
}

/* Footer */
.welcome-footer {
  padding: 24px 0 36px;
  border-top: 1px solid #eae6dc;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: var(--text-muted);
  font-size: 13px;
}

.footer-link {
  font-weight: 550;
  color: var(--text-secondary);
}

.footer-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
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

@media (max-width: 960px) {
  .sign {
    display: none;
  }

  .flower {
    min-height: auto;
    padding: 36px 0;
  }

  .hero-copy h1 {
    font-size: 46px;
  }

  .poster {
    height: 420px;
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
    gap: 28px;
    padding: 20px 0 38px;
  }

  .hero-copy h1 {
    font-size: clamp(34px, 9vw, 48px);
    margin: 14px 0;
  }

  .still {
    width: min(100%, 420px);
  }

  .poster {
    height: clamp(290px, 44svh, 440px);
  }

  .flips {
    gap: 10px;
  }

  .flips img {
    width: 26px;
    height: 26px;
  }

  .flips button {
    font-size: 12.5px;
  }

  .trio {
    grid-template-columns: 1fr;
    gap: 22px;
  }

  .wcontent {
    padding: 36px 0;
  }
}
</style>
