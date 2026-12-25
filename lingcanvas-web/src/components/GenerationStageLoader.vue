<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  PhArrowsClockwise,
  PhClockCountdown,
  PhInfo,
  PhSparkle
} from '@phosphor-icons/vue'
import type { ApiTaskView } from '@/types/api'

const props = defineProps<{
  task: ApiTaskView
  promptPreview?: string
  cancelling?: boolean
}>()

const emit = defineEmits<{
  cancel: []
  refresh: []
}>()

const elapsedSec = ref(0)
const phraseIdx = ref(0)
let tickTimer: number | undefined
let phraseTimer: number | undefined

const stagePhrases: Record<string, string[]> = {
  QUEUED: ['正在分配算力调度通道…', '任务已锁定配额，即将进入绘制队列…'],
  SUBMITTING: ['正在校验画面描述与安全参数…', '正在连接生成引擎准备起稿…'],
  RUNNING: [
    '正在解析画面构图与空间层次…',
    '正在推演自然光影与氛围色调…',
    '正在精雕材质肌理与边缘细节…',
    '正在进行最终画面质感平衡…'
  ],
  DELIVERING: ['画面已绘成，正在校验摘要并加密写入…', '正在准备高清 PNG 原图交付…'],
  UNKNOWN: ['正在向生成通道核对最终回执…', '请勿重复提交，算力安全锁定中…']
}

function syncElapsed() {
  const created = Date.parse(props.task.createdAt)
  if (Number.isFinite(created)) {
    elapsedSec.value = Math.max(0, (Date.now() - created) / 1000)
  } else {
    elapsedSec.value += 0.2
  }
}

const estimatedProgress = computed(() => {
  const t = elapsedSec.value
  switch (props.task.status) {
    case 'QUEUED':
      return Math.min(18, Math.round(8 + (1 - Math.exp(-t / 12)) * 10))
    case 'SUBMITTING':
      return Math.min(32, Math.round(20 + (1 - Math.exp(-t / 6)) * 12))
    case 'RUNNING':
      return Math.min(86, Math.round(36 + (1 - Math.exp(-t / 14)) * 50))
    case 'DELIVERING':
      return Math.min(96, Math.round(88 + (1 - Math.exp(-t / 4)) * 8))
    case 'UNKNOWN':
      return 62
    default:
      return 0
  }
})

const ringCircumference = 2 * Math.PI * 34
const ringOffset = computed(() => ringCircumference * (1 - estimatedProgress.value / 100))

const activePhrase = computed(() => {
  const list = stagePhrases[props.task.status] ?? stagePhrases.RUNNING
  return list[phraseIdx.value % list.length]
})

const stageHeading = computed(() => {
  switch (props.task.status) {
    case 'QUEUED':
      return `排队中，已冻结 ${props.task.costCredits} 点算力`
    case 'SUBMITTING':
      return '正在提交生成通道'
    case 'RUNNING':
      return '正在生成作品'
    case 'DELIVERING':
      return '图片已生成，正在保存'
    case 'UNKNOWN':
      return '正在核对生成结果，算力暂时冻结'
    default:
      return '正在处理任务'
  }
})

const stageSubcopy = computed(() => {
  switch (props.task.status) {
    case 'QUEUED':
      return '任务已受理，正在等待调度通道开始绘制。开始生成前可以取消并立即解冻算力。'
    case 'SUBMITTING':
    case 'RUNNING':
      return '已进入生成阶段，无法取消。你可以离开此页，稍后在「任务中心」中查看结果。'
    case 'DELIVERING':
      return '正在校验文件摘要并写入私有存储，完成后即可下载 PNG 原图或继续局部重绘。'
    case 'UNKNOWN':
      return '系统正在确认通道回执，请勿重复提交以免再次冻结算力。你可以稍后手动刷新状态。'
    default:
      return ''
  }
})

const formattedElapsed = computed(() => {
  const sec = elapsedSec.value
  if (sec < 60) return `${sec.toFixed(1)}s`
  const mins = Math.floor(sec / 60)
  const rem = Math.floor(sec % 60)
  return `${mins}m ${String(rem).padStart(2, '0')}s`
})

const trimmedPrompt = computed(() => {
  const raw = (props.promptPreview || props.task.subjectSummary || '').trim()
  if (!raw) return ''
  return raw.length > 46 ? `${raw.slice(0, 46)}…` : raw
})

watch(
  () => props.task.status,
  () => {
    phraseIdx.value = 0
  }
)

onMounted(() => {
  syncElapsed()
  if (typeof window !== 'undefined') {
    tickTimer = window.setInterval(syncElapsed, 200)
    phraseTimer = window.setInterval(() => {
      phraseIdx.value += 1
    }, 3200)
  }
})

onBeforeUnmount(() => {
  if (tickTimer !== undefined) window.clearInterval(tickTimer)
  if (phraseTimer !== undefined) window.clearInterval(phraseTimer)
})
</script>

<template>
  <div class="gen-stage" :class="`phase-${task.status.toLowerCase()}`" role="status" aria-live="polite">
    <!-- Generative Ambient Diffusion Backdrop -->
    <div class="diffusion-backdrop" aria-hidden="true">
      <span class="aura-orb orb-a" />
      <span class="aura-orb orb-b" />
      <span class="aura-orb orb-c" />
      <span class="latent-grid" />
      <span v-if="task.status === 'RUNNING' || task.status === 'DELIVERING'" class="scan-beam" />
    </div>

    <!-- Centered Editorial Content Card -->
    <div class="gen-card">
      <div class="ring-wrap">
        <svg class="progress-ring" viewBox="0 0 80 80" aria-hidden="true">
          <circle class="ring-track" cx="40" cy="40" r="34" />
          <circle
            class="ring-fill"
            cx="40"
            cy="40"
            r="34"
            :stroke-dasharray="ringCircumference"
            :stroke-dashoffset="ringOffset"
          />
          <circle
            v-if="task.status !== 'UNKNOWN'"
            class="ring-orbit"
            cx="40"
            cy="40"
            r="34"
          />
        </svg>
        <div class="ring-center">
          <PhClockCountdown
            v-if="task.status === 'QUEUED'"
            :size="22"
            weight="duotone"
            class="ring-icon warning"
          />
          <PhInfo
            v-else-if="task.status === 'UNKNOWN'"
            :size="22"
            weight="duotone"
            class="ring-icon warning"
          />
          <span v-else class="ring-pct tabular-nums">{{ estimatedProgress }}%</span>
        </div>
      </div>

      <div class="gen-live-pill">
        <span class="live-dot" aria-hidden="true" />
        <Transition name="phrase-swap" mode="out-in">
          <span :key="activePhrase" class="live-phrase">{{ activePhrase }}</span>
        </Transition>
      </div>

      <h3 class="gen-title">{{ stageHeading }}</h3>
      <p class="gen-desc">{{ stageSubcopy }}</p>

      <div v-if="trimmedPrompt" class="gen-prompt-chip">
        <PhSparkle :size="13" weight="fill" aria-hidden="true" />
        <span>{{ trimmedPrompt }}</span>
      </div>

      <div class="gen-meta-row tabular-nums">
        <span class="meta-pill mono">任务号 {{ task.taskId }}</span>
        <span class="meta-pill">已用时 {{ formattedElapsed }}</span>
      </div>

      <div class="gen-actions">
        <template v-if="task.status === 'QUEUED'">
          <button
            type="button"
            class="btn btn-secondary btn-sm"
            :disabled="cancelling"
            @click="emit('cancel')"
          >
            {{ cancelling ? '正在取消…' : '取消排队' }}
          </button>
          <RouterLink to="/library" class="btn btn-ghost btn-sm">去看其他作品</RouterLink>
        </template>
        <template v-else-if="task.status === 'SUBMITTING' || task.status === 'RUNNING'">
          <RouterLink to="/library" class="btn btn-secondary btn-sm">前往任务中心</RouterLink>
        </template>
        <template v-else-if="task.status === 'UNKNOWN'">
          <button type="button" class="btn btn-secondary btn-sm" @click="emit('refresh')">
            <PhArrowsClockwise :size="15" />
            <span>刷新核对进度</span>
          </button>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.gen-stage {
  position: relative;
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
  padding: 20px;
  overflow: hidden;
  background: #f9f8f5;
}

.diffusion-backdrop {
  position: absolute;
  inset: 0;
  overflow: hidden;
  pointer-events: none;
}

.aura-orb {
  position: absolute;
  border-radius: 50%;
  filter: blur(44px);
  opacity: 0.62;
  will-change: transform, opacity;
}

.orb-a {
  width: 68%;
  height: 68%;
  top: -16%;
  left: -12%;
  background: radial-gradient(circle, rgba(232, 213, 185, 0.78) 0%, rgba(232, 213, 185, 0) 70%);
  animation: orb-drift-a 7.5s ease-in-out infinite alternate;
}

.orb-b {
  width: 64%;
  height: 64%;
  right: -14%;
  bottom: -14%;
  background: radial-gradient(circle, rgba(181, 222, 206, 0.72) 0%, rgba(181, 222, 206, 0) 70%);
  animation: orb-drift-b 8.5s ease-in-out infinite alternate;
}

.orb-c {
  width: 52%;
  height: 52%;
  left: 26%;
  top: 26%;
  background: radial-gradient(circle, rgba(196, 216, 240, 0.66) 0%, rgba(196, 216, 240, 0) 70%);
  animation: orb-pulse 5.5s ease-in-out infinite;
}

.phase-running .orb-a {
  animation-duration: 5.2s;
}

.phase-running .orb-b {
  animation-duration: 5.8s;
}

.phase-delivering .orb-b {
  background: radial-gradient(circle, rgba(134, 212, 182, 0.85) 0%, rgba(134, 212, 182, 0) 70%);
  opacity: 0.8;
}

.latent-grid {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(24, 24, 27, 0.032) 1px, transparent 1px),
    linear-gradient(90deg, rgba(24, 24, 27, 0.032) 1px, transparent 1px);
  background-size: 28px 28px;
  mask-image: radial-gradient(circle at 50% 50%, rgba(0, 0, 0, 0.75) 20%, transparent 78%);
  -webkit-mask-image: radial-gradient(circle at 50% 50%, rgba(0, 0, 0, 0.75) 20%, transparent 78%);
}

.scan-beam {
  position: absolute;
  left: -10%;
  right: -10%;
  height: 36%;
  top: -36%;
  background: linear-gradient(
    180deg,
    rgba(255, 255, 255, 0) 0%,
    rgba(255, 255, 255, 0.56) 52%,
    rgba(22, 115, 93, 0.1) 54%,
    rgba(255, 255, 255, 0) 100%
  );
  animation: scan-sweep 3.2s cubic-bezier(0.4, 0, 0.2, 1) infinite;
}

.gen-card {
  position: relative;
  z-index: 1;
  width: min(100%, 372px);
  padding: 22px 20px;
  border-radius: 16px;
  background: rgba(255, 255, 255, 0.84);
  backdrop-filter: blur(18px);
  -webkit-backdrop-filter: blur(18px);
  border: 1px solid rgba(255, 255, 255, 0.88);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    0 12px 32px -8px rgba(15, 23, 42, 0.12),
    0 2px 6px rgba(15, 23, 42, 0.04);
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 9px;
}

.ring-wrap {
  position: relative;
  width: 72px;
  height: 72px;
  display: grid;
  place-items: center;
  margin-bottom: 2px;
}

.progress-ring {
  width: 72px;
  height: 72px;
  transform: rotate(-90deg);
}

.ring-track {
  fill: none;
  stroke: rgba(24, 24, 27, 0.08);
  stroke-width: 4;
}

.ring-fill {
  fill: none;
  stroke: var(--brand-primary);
  stroke-width: 4;
  stroke-linecap: round;
  transition: stroke-dashoffset 450ms var(--ease-out);
}

.phase-delivering .ring-fill {
  stroke: var(--tone-good);
}

.phase-queued .ring-fill,
.phase-unknown .ring-fill {
  stroke: #b45309;
}

.ring-orbit {
  fill: none;
  stroke: rgba(24, 24, 27, 0.28);
  stroke-width: 4;
  stroke-linecap: round;
  stroke-dasharray: 28 190;
  transform-origin: 40px 40px;
  animation: ring-spin 1.8s linear infinite;
}

.ring-center {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
}

.ring-pct {
  font-size: 14px;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.ring-icon.warning {
  color: #b45309;
}

.gen-live-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 4px 11px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.05);
  border: 1px solid rgba(24, 24, 27, 0.06);
  font-size: 11.5px;
  font-weight: 560;
  color: var(--text-secondary);
  max-width: 100%;
}

.live-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--tone-good);
  flex-shrink: 0;
  animation: live-blink 1.4s ease-in-out infinite;
}

.phase-queued .live-dot,
.phase-unknown .live-dot {
  background: #d97706;
}

.live-phrase {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gen-title {
  margin: 2px 0 0;
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.015em;
  color: var(--text-primary);
}

.gen-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text-secondary);
}

.gen-prompt-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  padding: 5px 10px;
  border-radius: 9px;
  background: rgba(255, 255, 255, 0.85);
  border: 1px solid rgba(24, 24, 27, 0.08);
  color: var(--text-secondary);
  font-size: 11.5px;
}

.gen-prompt-chip span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.gen-meta-row {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 6px;
  margin-top: 2px;
}

.meta-pill {
  padding: 3px 9px;
  border-radius: 7px;
  background: rgba(24, 24, 27, 0.045);
  color: var(--text-muted);
  font-size: 11.5px;
}

.gen-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-top: 4px;
}

.phrase-swap-enter-active,
.phrase-swap-leave-active {
  transition: opacity 220ms ease, transform 220ms var(--ease-out);
}

.phrase-swap-enter-from {
  opacity: 0;
  transform: translateY(4px);
}

.phrase-swap-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

@keyframes orb-drift-a {
  from { transform: translate(0, 0) scale(1); }
  to { transform: translate(18%, 14%) scale(1.12); }
}

@keyframes orb-drift-b {
  from { transform: translate(0, 0) scale(1.04); }
  to { transform: translate(-16%, -12%) scale(0.94); }
}

@keyframes orb-pulse {
  0%, 100% { transform: scale(0.92); opacity: 0.48; }
  50% { transform: scale(1.14); opacity: 0.78; }
}

@keyframes scan-sweep {
  0% { top: -38%; opacity: 0; }
  12% { opacity: 1; }
  88% { opacity: 1; }
  100% { top: 108%; opacity: 0; }
}

@keyframes ring-spin {
  to { transform: rotate(360deg); }
}

@keyframes live-blink {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.35; transform: scale(0.75); }
}

@media (prefers-reduced-motion: reduce) {
  .aura-orb,
  .scan-beam,
  .ring-orbit,
  .live-dot {
    animation: none !important;
  }
}
</style>
