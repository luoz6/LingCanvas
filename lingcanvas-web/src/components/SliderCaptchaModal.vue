<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { PhArrowRight, PhArrowsClockwise, PhCheck, PhSpinnerGap, PhX } from '@phosphor-icons/vue'
import { fetchCaptchaChallengeViaBff, verifyCaptchaViaBff, type CaptchaChallenge } from '@/api/auth'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{
  close: []
  success: [captchaVerification: string]
}>()

const DEFAULT_ORIGINAL_W = 310
const DEFAULT_JIGSAW_W = 47
const THUMB_W = 44
const AJ_BLOCK_PUZZLE_Y = 5

type CaptchaStatus = 'loading' | 'ready' | 'dragging' | 'verifying' | 'success' | 'fail' | 'error'

const status = ref<CaptchaStatus>('loading')
const challenge = ref<CaptchaChallenge | null>(null)
const feedbackText = ref('')
const progress = ref(0) // 0..1 normalized slider ratio
const stageWidth = ref(DEFAULT_ORIGINAL_W)
const trackWidth = ref(DEFAULT_ORIGINAL_W)
const originalNaturalW = ref(DEFAULT_ORIGINAL_W)
const jigsawNaturalW = ref(DEFAULT_JIGSAW_W)

const stageRef = ref<HTMLElement | null>(null)
const trackRef = ref<HTMLElement | null>(null)
const thumbRef = ref<HTMLButtonElement | null>(null)

let loadSeq = 0
let dragStartX = 0
let dragStartOffset = 0
let activePointerId: number | null = null
let pendingTimer: number | null = null

const clientUid = (() => {
  const key = 'lingcanvas.captcha.uid'
  try {
    const saved = sessionStorage.getItem(key)
    if (saved) return saved
    const created = `lc-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
    sessionStorage.setItem(key, created)
    return created
  } catch {
    return `lc-${Date.now().toString(36)}`
  }
})()

const maxThumbTravel = computed(() => Math.max(1, trackWidth.value - THUMB_W - 2))
const thumbOffsetPx = computed(() => progress.value * maxThumbTravel.value)
const jigsawWidthPct = computed(() => (jigsawNaturalW.value / originalNaturalW.value) * 100)
const jigsawDisplayW = computed(() => (stageWidth.value * jigsawNaturalW.value) / originalNaturalW.value)
const maxJigsawTravel = computed(() => Math.max(0, stageWidth.value - jigsawDisplayW.value))
const jigsawOffsetPx = computed(() => progress.value * maxJigsawTravel.value)
const fillWidthPx = computed(() => Math.min(trackWidth.value, thumbOffsetPx.value + THUMB_W / 2))

const originalSrc = computed(() =>
  challenge.value ? `data:image/png;base64,${challenge.value.originalImageBase64}` : ''
)
const jigsawSrc = computed(() =>
  challenge.value ? `data:image/png;base64,${challenge.value.jigsawImageBase64}` : ''
)
const isInteractive = computed(() => status.value === 'ready' || status.value === 'dragging')

function clearPendingTimer() {
  if (pendingTimer !== null) {
    window.clearTimeout(pendingTimer)
    pendingTimer = null
  }
}

function measureLayout() {
  const sWidth = stageRef.value?.clientWidth ?? 0
  const tWidth = trackRef.value?.clientWidth ?? 0
  if (sWidth > 0) stageWidth.value = sWidth
  if (tWidth > 0) trackWidth.value = tWidth
}

function onWindowKeydown(event: KeyboardEvent) {
  if (!props.open || event.key !== 'Escape') return
  event.preventDefault()
  event.stopPropagation()
  handleClose()
}

function onOriginalLoad(event: Event) {
  const img = event.target as HTMLImageElement | null
  if (img && img.naturalWidth > 0) originalNaturalW.value = img.naturalWidth
  measureLayout()
}

function onJigsawLoad(event: Event) {
  const img = event.target as HTMLImageElement | null
  if (img && img.naturalWidth > 0) jigsawNaturalW.value = img.naturalWidth
  measureLayout()
}

async function loadChallenge() {
  clearPendingTimer()
  const seq = ++loadSeq
  status.value = 'loading'
  feedbackText.value = ''
  progress.value = 0
  activePointerId = null
  try {
    const data = await fetchCaptchaChallengeViaBff(clientUid)
    if (seq !== loadSeq || !props.open) return
    challenge.value = data
    originalNaturalW.value = DEFAULT_ORIGINAL_W
    jigsawNaturalW.value = DEFAULT_JIGSAW_W
    status.value = 'ready'
    await nextTick()
    measureLayout()
    thumbRef.value?.focus()
  } catch (err) {
    if (seq !== loadSeq || !props.open) return
    challenge.value = null
    status.value = 'error'
    feedbackText.value = formatApiErrorMessage(err, '滑块验证码加载失败，请重试。')
  }
}

function handleClose() {
  if (status.value === 'verifying') return
  clearPendingTimer()
  loadSeq += 1
  emit('close')
}

function onPointerDown(event: PointerEvent) {
  if (!isInteractive.value || !challenge.value) return
  if (event.button !== 0 && event.pointerType === 'mouse') return
  measureLayout()
  activePointerId = event.pointerId
  dragStartX = event.clientX
  dragStartOffset = thumbOffsetPx.value
  status.value = 'dragging'
  feedbackText.value = ''
  thumbRef.value?.setPointerCapture?.(event.pointerId)
}

function onPointerMove(event: PointerEvent) {
  if (status.value !== 'dragging' || activePointerId !== event.pointerId) return
  const nextOffset = Math.min(maxThumbTravel.value, Math.max(0, dragStartOffset + (event.clientX - dragStartX)))
  progress.value = nextOffset / maxThumbTravel.value
}

function onPointerUp(event: PointerEvent) {
  if (status.value !== 'dragging' || activePointerId !== event.pointerId) return
  activePointerId = null
  thumbRef.value?.releasePointerCapture?.(event.pointerId)
  if (progress.value <= 0.02) {
    progress.value = 0
    status.value = 'ready'
    return
  }
  void submitVerification()
}

function onPointerCancel(event: PointerEvent) {
  if (activePointerId !== event.pointerId) return
  activePointerId = null
  progress.value = 0
  if (status.value === 'dragging') status.value = 'ready'
}

function onThumbKeydown(event: KeyboardEvent) {
  if (!isInteractive.value || !challenge.value) return
  if (event.key === 'ArrowRight') {
    event.preventDefault()
    progress.value = Math.min(1, progress.value + (event.shiftKey ? 0.05 : 0.015))
  } else if (event.key === 'ArrowLeft') {
    event.preventDefault()
    progress.value = Math.max(0, progress.value - (event.shiftKey ? 0.05 : 0.015))
  } else if (event.key === 'Enter' || event.key === ' ') {
    event.preventDefault()
    if (progress.value > 0.02) void submitVerification()
  }
}

async function submitVerification() {
  if (!challenge.value || status.value === 'verifying') return
  measureLayout()
  const seq = loadSeq
  const current = challenge.value
  const scaledX = Math.round((jigsawOffsetPx.value / Math.max(1, stageWidth.value)) * originalNaturalW.value)
  status.value = 'verifying'
  feedbackText.value = ''
  try {
    const res = await verifyCaptchaViaBff({
      token: current.token,
      secretKey: current.secretKey,
      x: scaledX,
      y: AJ_BLOCK_PUZZLE_Y,
      clientUid
    })
    if (seq !== loadSeq || !props.open) return
    status.value = 'success'
    feedbackText.value = '验证通过'
    pendingTimer = window.setTimeout(() => {
      pendingTimer = null
      if (props.open) emit('success', res.captchaVerification)
    }, 360)
  } catch (err) {
    if (seq !== loadSeq || !props.open) return
    status.value = 'fail'
    feedbackText.value = formatApiErrorMessage(err, '拼图未对齐，请重试。')
    pendingTimer = window.setTimeout(() => {
      pendingTimer = null
      if (props.open) void loadChallenge()
    }, 750)
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      window.addEventListener('keydown', onWindowKeydown, true)
      window.addEventListener('resize', measureLayout)
      void loadChallenge()
    } else {
      window.removeEventListener('keydown', onWindowKeydown, true)
      window.removeEventListener('resize', measureLayout)
      clearPendingTimer()
      loadSeq += 1
      challenge.value = null
      progress.value = 0
      feedbackText.value = ''
      activePointerId = null
    }
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown, true)
  window.removeEventListener('resize', measureLayout)
  clearPendingTimer()
  loadSeq += 1
})
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="captcha-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="captcha-modal-title"
      @click.self="handleClose"
      @keydown.esc.stop="handleClose"
    >
      <div class="captcha-card" :class="{ shake: status === 'fail' }">
        <div class="captcha-head">
          <h3 id="captcha-modal-title" class="captcha-title">安全验证</h3>
          <div class="captcha-head-actions">
            <button
              type="button"
              class="captcha-icon-btn"
              :disabled="status === 'loading' || status === 'verifying' || status === 'success'"
              aria-label="刷新拼图"
              title="刷新拼图"
              @click="loadChallenge"
            >
              <PhArrowsClockwise :size="16" :class="{ spin: status === 'loading' }" />
            </button>
            <button
              type="button"
              class="captcha-icon-btn"
              :disabled="status === 'verifying'"
              aria-label="关闭安全验证"
              @click="handleClose"
            >
              <PhX :size="16" />
            </button>
          </div>
        </div>

        <div ref="stageRef" class="captcha-stage">
          <template v-if="challenge">
            <img
              :src="originalSrc"
              alt="滑动拼图验证底图"
              class="captcha-bg"
              draggable="false"
              @load="onOriginalLoad"
            />
            <img
              :src="jigsawSrc"
              alt=""
              aria-hidden="true"
              class="captcha-piece"
              draggable="false"
              :style="{
                width: `${jigsawWidthPct}%`,
                transform: `translate3d(${jigsawOffsetPx}px, 0, 0)`
              }"
              @load="onJigsawLoad"
            />
          </template>

          <div v-else-if="status === 'loading'" class="captcha-placeholder" role="status">
            <PhSpinnerGap :size="24" class="spin" />
            <span>正在加载验证拼图…</span>
          </div>

          <div v-else class="captcha-placeholder error" role="alert">
            <span>{{ feedbackText || '验证拼图加载失败' }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="loadChallenge">重新加载</button>
          </div>

          <div
            v-if="status === 'success' || status === 'fail'"
            class="captcha-banner"
            :class="status"
            role="status"
          >
            {{ feedbackText }}
          </div>
        </div>

        <div
          ref="trackRef"
          class="captcha-track"
          :class="{
            dragging: status === 'dragging',
            verifying: status === 'verifying',
            success: status === 'success',
            fail: status === 'fail'
          }"
        >
          <div class="captcha-fill" :style="{ width: `${fillWidthPx}px` }" />
          <span v-if="progress < 0.08 && status !== 'success' && status !== 'fail'" class="captcha-hint">
            向右拖动滑块完成拼图
          </span>
          <button
            ref="thumbRef"
            type="button"
            role="slider"
            class="captcha-thumb"
            aria-label="向右拖动滑块完成拼图"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-valuenow="Math.round(progress * 100)"
            :disabled="!isInteractive"
            :style="{ transform: `translate3d(${thumbOffsetPx}px, 0, 0)` }"
            @pointerdown="onPointerDown"
            @pointermove="onPointerMove"
            @pointerup="onPointerUp"
            @pointercancel="onPointerCancel"
            @keydown="onThumbKeydown"
          >
            <PhCheck v-if="status === 'success'" :size="17" weight="bold" />
            <PhX v-else-if="status === 'fail'" :size="17" weight="bold" />
            <PhSpinnerGap v-else-if="status === 'verifying'" :size="17" class="spin" />
            <PhArrowRight v-else :size="17" weight="bold" />
          </button>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.captcha-backdrop {
  position: fixed;
  inset: 0;
  z-index: calc(var(--z-modal) + 20);
  background: rgba(24, 24, 27, 0.36);
  backdrop-filter: blur(4px);
  -webkit-backdrop-filter: blur(4px);
  display: grid;
  place-items: center;
  padding: 16px;
}

.captcha-card {
  width: min(358px, 100%);
  padding: 18px 20px 20px;
  border-radius: 16px;
  background: #ffffff;
  border: 1px solid var(--border-subtle);
  box-shadow: 0 20px 48px rgba(24, 24, 27, 0.16);
  display: grid;
  gap: 14px;
}

.captcha-card.shake {
  animation: captcha-shake 360ms ease-in-out;
}

.captcha-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.captcha-title {
  margin: 0;
  font-size: 15.5px;
  font-weight: 700;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.captcha-head-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.captcha-icon-btn {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-grid;
  place-items: center;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.captcha-icon-btn:hover:not(:disabled) {
  background: var(--bg-muted);
  color: var(--text-primary);
}

.captcha-icon-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.captcha-stage {
  position: relative;
  width: 100%;
  aspect-ratio: 2 / 1;
  border-radius: 11px;
  overflow: hidden;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  user-select: none;
  -webkit-user-select: none;
}

.captcha-bg {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: fill;
  pointer-events: none;
}

.captcha-piece {
  position: absolute;
  top: 0;
  left: 0;
  height: 100%;
  object-fit: fill;
  pointer-events: none;
  will-change: transform;
  filter: drop-shadow(0 2px 6px rgba(0, 0, 0, 0.35));
}

.captcha-placeholder {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 16px;
  text-align: center;
  font-size: 13px;
  color: var(--text-secondary);
}

.captcha-placeholder.error {
  color: var(--tone-danger-text);
}

.captcha-banner {
  position: absolute;
  inset: auto 0 0 0;
  padding: 6px 12px;
  font-size: 12.5px;
  font-weight: 600;
  color: #ffffff;
  text-align: center;
}

.captcha-banner.success {
  background: rgba(16, 185, 129, 0.92);
}

.captcha-banner.fail {
  background: rgba(239, 68, 68, 0.92);
}

.captcha-track {
  position: relative;
  height: 44px;
  border-radius: 11px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-default);
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  user-select: none;
  -webkit-user-select: none;
  touch-action: none;
  transition: border-color var(--transition-fast);
}

.captcha-track.dragging {
  border-color: var(--brand-primary);
}

.captcha-track.success {
  border-color: #10b981;
}

.captcha-track.fail {
  border-color: #ef4444;
}

.captcha-fill {
  position: absolute;
  inset: 0 auto 0 0;
  background: rgba(24, 24, 27, 0.08);
  pointer-events: none;
}

.captcha-track.success .captcha-fill {
  background: rgba(16, 185, 129, 0.16);
}

.captcha-track.fail .captcha-fill {
  background: rgba(239, 68, 68, 0.14);
}

.captcha-hint {
  position: relative;
  z-index: 1;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-muted);
  pointer-events: none;
}

.captcha-thumb {
  position: absolute;
  top: 1px;
  left: 1px;
  z-index: 2;
  width: 44px;
  height: 40px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-primary);
  display: inline-grid;
  place-items: center;
  cursor: grab;
  touch-action: none;
  box-shadow: 0 2px 6px rgba(24, 24, 27, 0.08);
  will-change: transform;
  transition: background-color var(--transition-fast), border-color var(--transition-fast), color var(--transition-fast);
}

.captcha-thumb:active {
  cursor: grabbing;
}

.captcha-track.dragging .captcha-thumb {
  background: #18181b;
  border-color: #18181b;
  color: #ffffff;
}

.captcha-track.success .captcha-thumb {
  background: #10b981;
  border-color: #10b981;
  color: #ffffff;
  cursor: default;
}

.captcha-track.fail .captcha-thumb {
  background: #ef4444;
  border-color: #ef4444;
  color: #ffffff;
  cursor: default;
}

.captcha-thumb:disabled {
  cursor: default;
}

.spin {
  animation: captcha-spin 0.85s linear infinite;
}

@keyframes captcha-spin {
  to {
    transform: rotate(360deg);
  }
}

@keyframes captcha-shake {
  0%,
  100% {
    transform: translateX(0);
  }
  20%,
  60% {
    transform: translateX(-6px);
  }
  40%,
  80% {
    transform: translateX(6px);
  }
}
</style>
