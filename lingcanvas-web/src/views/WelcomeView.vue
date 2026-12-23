<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { getActivePinia } from 'pinia'
import { PhArrowRight, PhArrowsOutSimple, PhX } from '@phosphor-icons/vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'

interface StyleSample {
  image: string
  label: string
  category: string
}

interface ThemeShowcase {
  id: string
  label: string
  prompt: string
  samples: StyleSample[]
}

const themes: ThemeShowcase[] = [
  {
    id: 'landscape',
    label: '风景壁纸',
    prompt: '群山环抱的湖面上，一艘白帆缓缓驶过，天空倒映在水中。',
    samples: [
      { image: '/samples/styles-jpg/galaxy.jpg', label: '梦幻星河', category: '风景壁纸' },
      { image: '/samples/styles-jpg/aurora.jpg', label: '极光之境', category: '风景壁纸' },
      { image: '/samples/styles-jpg/sunny.jpg', label: '晴空治愈', category: '风景壁纸' },
      { image: '/samples/styles-jpg/snow.jpg', label: '雪山晴光', category: '风景壁纸' }
    ]
  },
  {
    id: 'product',
    label: '商品场景',
    prompt: '一只纯白的陶瓷杯，杯口圆润，釉面透出细腻的光泽。',
    samples: [
      { image: '/samples/styles-jpg/daylight.jpg', label: '自然侧光', category: '商品场景' },
      { image: '/samples/styles-jpg/warm.jpg', label: '暖调木桌', category: '商品场景' },
      { image: '/samples/styles-jpg/splash.jpg', label: '水花定格', category: '商品场景' },
      { image: '/samples/styles-jpg/outdoors.jpg', label: '户外森系', category: '商品场景' }
    ]
  },
  {
    id: 'illustration',
    label: '灵感插画',
    prompt: '红顶小屋坐落在山脚下，四周是高高的松树，远处山峦起伏。',
    samples: [
      { image: '/samples/styles-jpg/watercolor.jpg', label: '透明水彩', category: '灵感插画' },
      { image: '/samples/styles-jpg/gouache.jpg', label: '哑光水粉', category: '灵感插画' },
      { image: '/samples/styles-jpg/collage.jpg', label: '剪纸拼贴', category: '灵感插画' },
      { image: '/samples/styles-jpg/impasto.jpg', label: '厚涂油画', category: '灵感插画' }
    ]
  }
]

const hasPinia = Boolean(getActivePinia())
const authStore = hasPinia ? useAuthStore() : null
const uiStore = hasPinia ? useUiStore() : null

const themeIndex = ref(0)
const lightboxItem = ref<StyleSample | null>(null)
const lightboxRef = ref<HTMLDialogElement | null>(null)

const currentTheme = computed(() => themes[themeIndex.value])

function openLogin(): void {
  uiStore?.openLoginModal('登录后即可开始创作并保存你的作品。')
}

async function openSample(sample: StyleSample): Promise<void> {
  lightboxItem.value = sample
  await nextTick()
  lightboxRef.value?.showModal()
}

function closeLightbox(): void {
  lightboxRef.value?.close()
}
</script>

<template>
  <div class="welcome-page">
    <header class="welcome-header">
      <div class="welcome-wrap header-row">
        <RouterLink to="/" class="welcome-brand">
          <span class="welcome-mark" aria-hidden="true">
            <img :src="'/mark.svg'" alt="" width="18" height="18" />
          </span>
          <strong>灵绘</strong>
          <span class="brand-sub">LingCanvas</span>
        </RouterLink>

        <nav class="welcome-nav" aria-label="介绍导航">
          <a href="#gallery">作品示例</a>
          <a href="#how">创作流程</a>
        </nav>

        <div class="header-actions">
          <button
            v-if="authStore && !authStore.isLoggedIn"
            type="button"
            class="btn btn-secondary header-login"
            @click="openLogin"
          >
            登录
          </button>
          <RouterLink to="/plaza" class="btn btn-primary header-cta">
            <span>进入灵绘</span>
            <PhArrowRight :size="15" weight="bold" aria-hidden="true" />
          </RouterLink>
        </div>
      </div>
    </header>

    <main>
      <!-- Screen 01: Bright Editorial Gallery Hero -->
      <section id="gallery" class="hero-fold" aria-label="产品介绍与画风示例">
        <div class="welcome-wrap hero-stack">
          <span class="hero-kicker">AI 视觉创作工作室</span>
          <h1 class="hero-title">一句话，画出心中所想。</h1>
          <p class="hero-subtitle">
            输入画面描述，一键对比多种画风，按成功交付张数透明结算。
          </p>

          <div class="hero-actions">
            <RouterLink to="/plaza" class="btn btn-primary btn-lg hero-primary-cta">
              <span>进入灵绘</span>
              <PhArrowRight :size="17" weight="bold" aria-hidden="true" />
            </RouterLink>
            <a href="#how" class="btn btn-secondary btn-lg hero-secondary-cta">
              了解创作流程
            </a>
          </div>

          <div class="showcase-grid" aria-live="polite">
            <button
              v-for="(sample, idx) in currentTheme.samples"
              :key="`${currentTheme.id}-${sample.label}`"
              type="button"
              class="gallery-frame"
              @click="openSample(sample)"
            >
              <div class="frame-media">
                <img
                  :src="sample.image"
                  :alt="`${currentTheme.label} · ${sample.label}`"
                  :loading="idx < 4 ? 'eager' : 'lazy'"
                />
                <span class="frame-zoom" aria-hidden="true">
                  <PhArrowsOutSimple :size="14" />
                </span>
              </div>
              <span class="frame-caption">{{ sample.category }} · {{ sample.label }}</span>
            </button>
          </div>

          <div class="theme-bar">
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
          </div>
        </div>
      </section>

      <!-- 3-Step Workflow Section -->
      <section id="how" class="workflow-section" aria-labelledby="how-heading">
        <div class="welcome-wrap">
          <div class="section-head">
            <h2 id="how-heading">三步完成从灵感到成片</h2>
          </div>

          <ol class="steps-grid">
            <li class="step-card">
              <span class="step-index mono">01</span>
              <h3>写下画面想法</h3>
              <p>输入主体与光线描述，或从灵感图库带入构图。</p>
            </li>
            <li class="step-card">
              <span class="step-index mono">02</span>
              <h3>勾选画风与报价</h3>
              <p>自由预览参考画风，提交前清晰核对冻结点数。</p>
            </li>
            <li class="step-card">
              <span class="step-index mono">03</span>
              <h3>双图比稿与结算</h3>
              <p>支持并排、滑杆对比与打包导出，失败项自动返还。</p>
            </li>
          </ol>

          <div class="bottom-cta">
            <strong>准备好创作下一组画面了吗？</strong>
            <RouterLink to="/plaza" class="btn btn-primary btn-lg">
              <span>进入灵绘应用广场</span>
              <PhArrowRight :size="16" weight="bold" aria-hidden="true" />
            </RouterLink>
          </div>
        </div>
      </section>
    </main>

    <!-- Sample Lightbox Modal -->
    <dialog
      ref="lightboxRef"
      class="sample-dialog"
      aria-labelledby="welcome-lightbox-title"
      @click.self="closeLightbox"
      @close="lightboxItem = null"
    >
      <div v-if="lightboxItem" class="sample-dialog-inner">
        <div class="dialog-bar">
          <div>
            <h3 id="welcome-lightbox-title">{{ lightboxItem.category }} · {{ lightboxItem.label }}</h3>
            <p class="dialog-sub">项目内置参考样图 · 仅用于画风示意，不创建生成任务</p>
          </div>
          <button type="button" class="dialog-close" aria-label="关闭大图" @click="closeLightbox">
            <PhX :size="18" />
          </button>
        </div>
        <img :src="lightboxItem.image" :alt="lightboxItem.label" class="dialog-photo" />
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.welcome-page {
  min-height: 100dvh;
  background: #ffffff;
  color: var(--text-primary);
}

.welcome-wrap {
  width: 100%;
  max-width: 1200px;
  margin: 0 auto;
  padding: 0 clamp(20px, 4vw, 48px);
}

.welcome-header {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  height: 70px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--border-subtle);
}

@media (prefers-reduced-transparency: reduce) {
  .welcome-header {
    background: #ffffff;
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}

.header-row {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
}

.welcome-brand {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  font-size: 17px;
  letter-spacing: -0.02em;
}

.welcome-mark {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  background: #18181b;
  display: inline-grid;
  place-items: center;
  padding: 3px;
}

.brand-sub {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-muted);
}

.welcome-nav {
  display: flex;
  align-items: center;
  gap: 28px;
}

.welcome-nav a {
  font-size: 13.5px;
  font-weight: 550;
  color: var(--text-secondary);
  transition: color var(--transition-fast);
}

.welcome-nav a:hover {
  color: var(--text-primary);
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.header-login {
  border-radius: var(--radius-pill);
  min-height: 38px;
  padding: 0 16px;
}

.header-cta {
  border-radius: var(--radius-pill);
  min-height: 38px;
  padding: 0 18px;
}

/* Opening Gallery Hero */
.hero-fold {
  padding: clamp(32px, 5vh, 56px) 0 clamp(44px, 6vh, 68px);
  background: linear-gradient(180deg, #fafafa 0%, #ffffff 42%);
  border-bottom: 1px solid var(--border-subtle);
}

.hero-stack {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
}

.hero-kicker {
  display: inline-flex;
  align-items: center;
  padding: 5px 14px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 600;
}

.hero-title {
  margin: 18px 0 0;
  font-size: clamp(34px, 4.4vw, 54px);
  line-height: 1.15;
  font-weight: 750;
  letter-spacing: -0.032em;
  color: var(--text-primary);
  text-wrap: balance;
}

.hero-subtitle {
  margin: 14px 0 0;
  font-size: clamp(14.5px, 1.3vw, 17px);
  color: var(--text-secondary);
  max-width: 56ch;
  line-height: 1.65;
}

.hero-actions {
  margin-top: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  flex-wrap: wrap;
}

.hero-primary-cta,
.hero-secondary-cta {
  border-radius: var(--radius-pill);
  padding: 0 26px;
}

/* Staggered 4-Card Editorial Gallery */
.showcase-grid {
  width: 100%;
  margin-top: clamp(32px, 4.5vh, 48px);
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 20px;
  align-items: start;
}

.gallery-frame {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 10px 10px 14px;
  border-radius: 18px;
  border: 1px solid var(--border-subtle);
  background: #ffffff;
  box-shadow: 0 10px 28px rgba(24, 24, 27, 0.06);
  text-align: left;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast), transform var(--transition-fast);
}

.gallery-frame.staggered {
  margin-top: 22px;
}

.gallery-frame:hover {
  border-color: var(--border-strong);
  box-shadow: 0 16px 36px rgba(24, 24, 27, 0.1);
  transform: translateY(-2px);
}

.frame-media {
  position: relative;
  width: 100%;
  aspect-ratio: 1 / 0.96;
  border-radius: 12px;
  overflow: hidden;
  background: var(--bg-subtle);
}

.frame-media img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.frame-zoom {
  position: absolute;
  right: 8px;
  top: 8px;
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.92);
  color: var(--text-primary);
  display: grid;
  place-items: center;
  opacity: 0;
  transition: opacity var(--transition-fast);
}

.gallery-frame:hover .frame-zoom,
.gallery-frame:focus-visible .frame-zoom {
  opacity: 1;
}

.frame-caption {
  padding: 0 4px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-secondary);
}

/* Theme Switcher Pills */
.theme-bar {
  margin-top: 30px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.theme-switcher {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px;
  border-radius: var(--radius-pill);
  border: 1px solid var(--border-default);
  background: var(--bg-sidebar);
}

.theme-switcher button {
  min-height: 34px;
  padding: 0 16px;
  border: 0;
  border-radius: var(--radius-pill);
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast), box-shadow var(--transition-fast);
}

.theme-switcher button.active {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.08);
}

.theme-prompt {
  margin: 0;
  font-size: 13px;
  color: var(--text-muted);
}

/* 3-Step Workflow Section */
.workflow-section {
  padding: clamp(48px, 7vh, 80px) 0 clamp(56px, 8vh, 88px);
  background: #ffffff;
}

.section-head {
  text-align: center;
  margin-bottom: 34px;
}

.section-head h2 {
  margin: 0;
  font-size: clamp(22px, 2.4vw, 30px);
  font-weight: 700;
  letter-spacing: -0.02em;
}

.section-head p {
  margin: 8px 0 0;
  font-size: 14px;
  color: var(--text-muted);
}

.steps-grid {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
}

.step-card {
  padding: 24px 22px;
  border-radius: 16px;
  background: var(--bg-sidebar);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.step-index {
  width: 32px;
  height: 32px;
  border-radius: 9px;
  background: #ffffff;
  border: 1px solid var(--border-default);
  display: grid;
  place-items: center;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.step-card h3 {
  margin: 4px 0 0;
  font-size: 16px;
  font-weight: 650;
}

.step-card p {
  margin: 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.65;
}

.bottom-cta {
  margin-top: 36px;
  padding: 26px 30px;
  border-radius: 18px;
  background: var(--bg-sidebar);
  border: 1px solid var(--border-default);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  flex-wrap: wrap;
}

.bottom-cta strong {
  display: block;
  font-size: 17px;
  font-weight: 700;
}

.bottom-cta p {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--text-muted);
}

/* Sample Lightbox */
.sample-dialog {
  width: min(760px, 92vw);
  max-height: 90dvh;
  padding: 0;
  border: 1px solid var(--border-default);
  border-radius: 18px;
  background: #ffffff;
  color: var(--text-primary);
  box-shadow: var(--shadow-modal);
}

.sample-dialog::backdrop {
  background: rgba(24, 24, 27, 0.44);
  backdrop-filter: blur(5px);
}

@media (prefers-reduced-transparency: reduce) {
  .sample-dialog::backdrop {
    backdrop-filter: none;
  }
}

.sample-dialog-inner {
  padding: 20px 22px 22px;
}

.dialog-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
}

.dialog-bar h3 {
  margin: 0;
  font-size: 16.5px;
  font-weight: 650;
}

.dialog-sub {
  margin: 3px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.dialog-close {
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: var(--bg-subtle);
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.dialog-photo {
  width: 100%;
  max-height: 68dvh;
  object-fit: contain;
  border-radius: 12px;
  background: var(--bg-studio-canvas);
}

@media (max-width: 960px) {
  .showcase-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .gallery-frame.staggered {
    margin-top: 0;
  }

  .steps-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .welcome-nav {
    display: none;
  }

  .brand-sub {
    display: none;
  }

  .hero-actions {
    width: 100%;
  }

  .hero-actions .btn {
    flex: 1;
  }

  .showcase-grid {
    gap: 12px;
  }

  .gallery-frame {
    padding: 7px 7px 10px;
  }

  .bottom-cta {
    padding: 20px;
  }
}
</style>
