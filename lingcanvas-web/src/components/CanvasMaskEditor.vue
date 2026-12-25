<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  PhArrowCounterClockwise,
  PhEraser,
  PhPaintBrush,
  PhSelectionInverse,
  PhSparkle,
  PhTrash,
  PhX
} from '@phosphor-icons/vue'

export interface MaskRegionSummary {
  hasMask: boolean
  coveragePct: number
  minX: number
  minY: number
  maxX: number
  maxY: number
  positionLabel: string
  promptFragment: string
}

const CANVAS_SIZE = 768
const MASK_COLOR = '#16735d'

const props = withDefaults(
  defineProps<{
    busy?: boolean
    costLabel?: string
  }>(),
  {
    busy: false,
    costLabel: ''
  }
)

const emit = defineEmits<{
  close: []
  submit: [payload: { instruction: string; region: MaskRegionSummary; maskDataUrl: string }]
}>()

const canvasRef = ref<HTMLCanvasElement | null>(null)
const wrapRef = ref<HTMLElement | null>(null)
const tool = ref<'brush' | 'eraser'>('brush')
const brushSize = ref(56)
const instruction = ref('')
const isDrawing = ref(false)
const pointerPos = ref<{ x: number; y: number; visible: boolean }>({ x: 0, y: 0, visible: false })
const renderedScale = ref(1)
const historyStack = ref<ImageData[]>([])
const region = ref<MaskRegionSummary>({
  hasMask: false,
  coveragePct: 0,
  minX: 0,
  minY: 0,
  maxX: 0,
  maxY: 0,
  positionLabel: '',
  promptFragment: ''
})

let lastPt: { x: number; y: number } | null = null

const quickIntents = [
  { label: '替换主体', text: '把涂抹区域自然替换为' },
  { label: '移除杂物', text: '移除涂抹区域的多余元素，自然无缝补全周围背景' },
  { label: '优化光影', text: '增强涂抹区域的自然光影层次与柔和反光' },
  { label: '细化材质', text: '提升涂抹区域的细腻纹理质感与边缘清晰度' }
]

const cursorDiameterPx = computed(() => Math.max(12, Math.round(brushSize.value * renderedScale.value)))
const canUndo = computed(() => historyStack.value.length > 0)
const canSubmit = computed(() => region.value.hasMask && instruction.value.trim().length > 0 && !props.busy)

function getCtx(): CanvasRenderingContext2D | null {
  return canvasRef.value?.getContext('2d', { willReadFrequently: true }) ?? null
}

function updateScale() {
  const el = canvasRef.value
  if (!el) return
  const rect = el.getBoundingClientRect()
  if (rect.width > 0) {
    renderedScale.value = rect.width / CANVAS_SIZE
  }
}

function pushHistorySnapshot() {
  const ctx = getCtx()
  if (!ctx) return
  try {
    const snap = ctx.getImageData(0, 0, CANVAS_SIZE, CANVAS_SIZE)
    historyStack.value = [...historyStack.value.slice(-15), snap]
  } catch {
    // Ignore in environments without full ImageData support
  }
}

function analyzeMask() {
  const ctx = getCtx()
  if (!ctx) return
  try {
    const { data } = ctx.getImageData(0, 0, CANVAS_SIZE, CANVAS_SIZE)
    const step = 4
    let painted = 0
    let total = 0
    let minX = CANVAS_SIZE
    let minY = CANVAS_SIZE
    let maxX = 0
    let maxY = 0

    for (let y = 0; y < CANVAS_SIZE; y += step) {
      for (let x = 0; x < CANVAS_SIZE; x += step) {
        total += 1
        const alpha = data[(y * CANVAS_SIZE + x) * 4 + 3]
        if (alpha > 20) {
          painted += 1
          if (x < minX) minX = x
          if (y < minY) minY = y
          if (x > maxX) maxX = x
          if (y > maxY) maxY = y
        }
      }
    }

    if (painted === 0) {
      region.value = {
        hasMask: false,
        coveragePct: 0,
        minX: 0,
        minY: 0,
        maxX: 0,
        maxY: 0,
        positionLabel: '',
        promptFragment: ''
      }
      return
    }

    const nMinX = minX / CANVAS_SIZE
    const nMaxX = maxX / CANVAS_SIZE
    const nMinY = minY / CANVAS_SIZE
    const nMaxY = maxY / CANVAS_SIZE
    const cx = (nMinX + nMaxX) / 2
    const cy = (nMinY + nMaxY) / 2
    const coveragePct = Math.max(1, Math.round((painted / total) * 100))

    const hLabel = nMaxX - nMinX > 0.72 ? '横向全幅' : cx < 0.36 ? '左侧' : cx > 0.64 ? '右侧' : '中央'
    const vLabel = nMaxY - nMinY > 0.72 ? '' : cy < 0.36 ? '上方' : cy > 0.64 ? '下方' : '中部'
    const positionLabel = `画面${hLabel}${vLabel === '中部' && hLabel === '中央' ? '' : vLabel}区域`

    const xRange = `${Math.round(nMinX * 100)}%-${Math.round(nMaxX * 100)}%`
    const yRange = `${Math.round(nMinY * 100)}%-${Math.round(nMaxY * 100)}%`
    const promptFragment = `仅重点修改${positionLabel}（横向 ${xRange}、纵向 ${yRange}），其余未涂抹部分尽量保持原有构图与整体风格`

    region.value = {
      hasMask: true,
      coveragePct,
      minX: nMinX,
      minY: nMinY,
      maxX: nMaxX,
      maxY: nMaxY,
      positionLabel,
      promptFragment
    }
  } catch {
    // Ignore in headless test environments
  }
}

function toCanvasCoords(event: PointerEvent): { x: number; y: number } {
  const el = canvasRef.value
  if (!el) return { x: 0, y: 0 }
  const rect = el.getBoundingClientRect()
  return {
    x: ((event.clientX - rect.left) / rect.width) * CANVAS_SIZE,
    y: ((event.clientY - rect.top) / rect.height) * CANVAS_SIZE
  }
}

function drawSegment(from: { x: number; y: number }, to: { x: number; y: number }) {
  const ctx = getCtx()
  if (!ctx) return
  ctx.save()
  ctx.globalCompositeOperation = tool.value === 'eraser' ? 'destination-out' : 'source-over'
  ctx.strokeStyle = MASK_COLOR
  ctx.fillStyle = MASK_COLOR
  ctx.lineWidth = brushSize.value
  ctx.lineCap = 'round'
  ctx.lineJoin = 'round'
  ctx.beginPath()
  ctx.moveTo(from.x, from.y)
  ctx.lineTo(to.x, to.y)
  ctx.stroke()
  ctx.beginPath()
  ctx.arc(to.x, to.y, brushSize.value / 2, 0, Math.PI * 2)
  ctx.fill()
  ctx.restore()
}

function onPointerDown(event: PointerEvent) {
  if (event.button !== 0 && event.pointerType === 'mouse') return
  const el = canvasRef.value
  if (!el) return
  updateScale()
  el.setPointerCapture?.(event.pointerId)
  pushHistorySnapshot()
  isDrawing.value = true
  const pt = toCanvasCoords(event)
  lastPt = pt
  drawSegment(pt, pt)
  updateCursor(event)
}

function updateCursor(event: PointerEvent) {
  const wrap = wrapRef.value
  if (!wrap) return
  const rect = wrap.getBoundingClientRect()
  pointerPos.value = {
    x: event.clientX - rect.left,
    y: event.clientY - rect.top,
    visible: true
  }
}

function onPointerMove(event: PointerEvent) {
  updateScale()
  updateCursor(event)
  if (!isDrawing.value || !lastPt) return
  const pt = toCanvasCoords(event)
  drawSegment(lastPt, pt)
  lastPt = pt
}

function onPointerUp(event: PointerEvent) {
  if (!isDrawing.value) return
  isDrawing.value = false
  lastPt = null
  canvasRef.value?.releasePointerCapture?.(event.pointerId)
  analyzeMask()
}

function onPointerLeave() {
  pointerPos.value.visible = false
}

function handleUndo() {
  const ctx = getCtx()
  const prev = historyStack.value.pop()
  if (!ctx || !prev) return
  ctx.putImageData(prev, 0, 0)
  analyzeMask()
}

function handleClear() {
  const ctx = getCtx()
  if (!ctx || !region.value.hasMask) return
  pushHistorySnapshot()
  ctx.clearRect(0, 0, CANVAS_SIZE, CANVAS_SIZE)
  analyzeMask()
}

function handleInvert() {
  const ctx = getCtx()
  if (!ctx) return
  pushHistorySnapshot()
  try {
    const img = ctx.getImageData(0, 0, CANVAS_SIZE, CANVAS_SIZE)
    const d = img.data
    for (let i = 0; i < d.length; i += 4) {
      const wasPainted = d[i + 3] > 20
      if (wasPainted) {
        d[i + 3] = 0
      } else {
        d[i] = 22
        d[i + 1] = 115
        d[i + 2] = 93
        d[i + 3] = 255
      }
    }
    ctx.putImageData(img, 0, 0)
    analyzeMask()
  } catch {
    // Ignore
  }
}

function applyQuickIntent(text: string) {
  instruction.value = text
}

function handleSubmit() {
  if (!canSubmit.value) return
  const maskDataUrl = canvasRef.value?.toDataURL('image/png') ?? ''
  emit('submit', {
    instruction: instruction.value.trim(),
    region: { ...region.value },
    maskDataUrl
  })
}

function onKeydown(event: KeyboardEvent) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'z') {
    if (canUndo.value) {
      event.preventDefault()
      handleUndo()
    }
  } else if (event.key === 'Escape') {
    event.preventDefault()
    emit('close')
  }
}

onMounted(async () => {
  await nextTick()
  updateScale()
  window.addEventListener('resize', updateScale)
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', updateScale)
  window.removeEventListener('keydown', onKeydown)
})

watch(brushSize, updateScale)
</script>

<template>
  <div ref="wrapRef" class="mask-editor-layer" aria-label="局部重绘涂抹层">
    <!-- Top Floating Brush Toolbar -->
    <div class="mask-toolbar" role="toolbar" aria-label="涂抹画笔工具">
      <div class="tool-seg" role="group" aria-label="画笔模式">
        <button
          type="button"
          class="tool-btn"
          :class="{ active: tool === 'brush' }"
          aria-label="涂抹画笔"
          @click="tool = 'brush'"
        >
          <PhPaintBrush :size="14" weight="bold" />
          <span>涂抹</span>
        </button>
        <button
          type="button"
          class="tool-btn"
          :class="{ active: tool === 'eraser' }"
          aria-label="橡皮擦"
          @click="tool = 'eraser'"
        >
          <PhEraser :size="14" weight="bold" />
          <span>橡皮</span>
        </button>
      </div>

      <label class="size-slider-wrap" title="调整画笔粗细">
        <span>大小</span>
        <input
          v-model.number="brushSize"
          type="range"
          min="20"
          max="120"
          step="4"
          aria-label="画笔大小"
        />
      </label>

      <div class="tool-divider" aria-hidden="true" />

      <button type="button" class="ico-tool-btn" :disabled="!canUndo" title="撤销 (Ctrl+Z)" aria-label="撤销" @click="handleUndo">
        <PhArrowCounterClockwise :size="15" />
      </button>
      <button type="button" class="ico-tool-btn" title="反选区域" aria-label="反选区域" @click="handleInvert">
        <PhSelectionInverse :size="15" />
      </button>
      <button type="button" class="ico-tool-btn" :disabled="!region.hasMask" title="清空选区" aria-label="清空选区" @click="handleClear">
        <PhTrash :size="15" />
      </button>
      <button type="button" class="ico-tool-btn close-btn" title="退出涂抹 (Esc)" aria-label="退出局部重绘" @click="emit('close')">
        <PhX :size="15" weight="bold" />
      </button>
    </div>

    <!-- Interactive Mask Canvas -->
    <canvas
      ref="canvasRef"
      :width="CANVAS_SIZE"
      :height="CANVAS_SIZE"
      class="mask-canvas"
      @pointerdown="onPointerDown"
      @pointermove="onPointerMove"
      @pointerup="onPointerUp"
      @pointercancel="onPointerUp"
      @pointerleave="onPointerLeave"
    />

    <!-- Live Brush Cursor Ring -->
    <span
      v-if="pointerPos.visible"
      class="brush-cursor"
      :class="{ eraser: tool === 'eraser' }"
      :style="{
        left: `${pointerPos.x}px`,
        top: `${pointerPos.y}px`,
        width: `${cursorDiameterPx}px`,
        height: `${cursorDiameterPx}px`
      }"
      aria-hidden="true"
    />

    <!-- Region Status Badge -->
    <div class="region-status-pill" :class="{ ready: region.hasMask }">
      <template v-if="region.hasMask">
        已选：{{ region.positionLabel }} · 约 {{ region.coveragePct }}%
      </template>
      <template v-else>
        按住鼠标在图片上涂抹需要修改的区域
      </template>
    </div>

    <!-- Bottom Floating Instruction & Regenerate Composer -->
    <form class="mask-composer" @submit.prevent="handleSubmit">
      <div class="intent-chips">
        <button
          v-for="item in quickIntents"
          :key="item.label"
          type="button"
          class="intent-chip"
          @click="applyQuickIntent(item.text)"
        >
          {{ item.label }}
        </button>
      </div>
      <div class="mask-input-row">
        <input
          v-model="instruction"
          type="text"
          class="mask-input"
          placeholder="描述涂抹区域的修改，如：换成一束暖黄色向日葵"
          maxlength="300"
          aria-label="局部修改描述"
        />
        <button type="submit" class="btn btn-primary btn-sm mask-submit-btn" :disabled="!canSubmit">
          <PhSparkle :size="14" weight="fill" />
          <span>{{ busy ? '提交中…' : costLabel ? `二次生成 · ${costLabel}` : '按选区二次生成' }}</span>
        </button>
      </div>
      <p class="mask-note">
        基于涂抹区域定位与描述进行关联二次重绘（当前通道非像素级遮罩锁定，整体构图可能微调）。
      </p>
    </form>
  </div>
</template>

<style scoped>
.mask-editor-layer {
  position: absolute;
  inset: 0;
  z-index: 8;
  user-select: none;
  touch-action: none;
}

.mask-canvas {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  opacity: 0.54;
  cursor: none;
}

.brush-cursor {
  position: absolute;
  transform: translate(-50%, -50%);
  border-radius: 50%;
  border: 2px solid #ffffff;
  box-shadow: 0 0 0 1.5px rgba(22, 115, 93, 0.9), inset 0 0 0 1px rgba(22, 115, 93, 0.4);
  background: rgba(22, 115, 93, 0.16);
  pointer-events: none;
  z-index: 10;
}

.brush-cursor.eraser {
  box-shadow: 0 0 0 1.5px rgba(24, 24, 27, 0.78);
  background: rgba(255, 255, 255, 0.28);
}

.mask-toolbar {
  position: absolute;
  top: 10px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 12;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 6px;
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(14px);
  -webkit-backdrop-filter: blur(14px);
  border: 1px solid rgba(24, 24, 27, 0.1);
  box-shadow: 0 8px 24px rgba(15, 23, 42, 0.14);
  max-width: calc(100% - 16px);
}

.tool-seg {
  display: inline-flex;
  padding: 2px;
  border-radius: 9px;
  background: #f1f1ef;
  gap: 2px;
}

.tool-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 27px;
  padding: 0 9px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 560;
  white-space: nowrap;
}

.tool-btn.active {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 620;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.1);
}

.size-slider-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 0 4px;
  font-size: 11.5px;
  font-weight: 550;
  color: var(--text-secondary);
  white-space: nowrap;
}

.size-slider-wrap input[type='range'] {
  width: 64px;
  accent-color: var(--brand-primary);
  cursor: pointer;
}

.tool-divider {
  width: 1px;
  height: 16px;
  background: var(--border-default);
}

.ico-tool-btn {
  width: 28px;
  height: 28px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color 140ms ease, color 140ms ease;
}

.ico-tool-btn:hover:not(:disabled) {
  background: rgba(24, 24, 27, 0.06);
  color: var(--text-primary);
}

.ico-tool-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.region-status-pill {
  position: absolute;
  top: 56px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 11;
  padding: 4px 11px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.78);
  backdrop-filter: blur(10px);
  color: #ffffff;
  font-size: 11.5px;
  font-weight: 550;
  white-space: nowrap;
  pointer-events: none;
}

.region-status-pill.ready {
  background: rgba(22, 115, 93, 0.9);
}

.mask-composer {
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: 10px;
  z-index: 12;
  padding: 9px 10px;
  border-radius: 13px;
  background: rgba(255, 255, 255, 0.95);
  backdrop-filter: blur(16px);
  -webkit-backdrop-filter: blur(16px);
  border: 1px solid rgba(24, 24, 27, 0.11);
  box-shadow: 0 12px 30px rgba(15, 23, 42, 0.18);
  display: grid;
  gap: 7px;
}

.intent-chips {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.intent-chip {
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--btn-surface-border);
  background: var(--btn-surface-bg);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 550;
  transition: background-color 140ms ease, color 140ms ease, border-color 140ms ease;
}

.intent-chip:hover {
  background: #f4f4f2;
  border-color: var(--btn-surface-border-hover);
  color: var(--text-primary);
}

.mask-input-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.mask-input {
  flex: 1;
  min-width: 0;
  height: 34px;
  padding: 0 10px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: #ffffff;
  color: var(--text-primary);
  font-size: 12.5px;
}

.mask-input:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.mask-submit-btn {
  flex-shrink: 0;
}

.mask-note {
  margin: 0;
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.4;
}
</style>
