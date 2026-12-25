<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PhCaretDown, PhCheck } from '@phosphor-icons/vue'

export interface StudioSelectOption {
  value: string
  label: string
  description?: string
  badge?: string
  thumb?: string
  disabled?: boolean
}

const OPEN_EVENT = 'lingcanvas:studio-select-open'

const props = withDefaults(
  defineProps<{
    modelValue: string
    options: StudioSelectOption[]
    id?: string
    placeholder?: string
    disabled?: boolean
    required?: boolean
    ariaLabel?: string
    ariaDescribedby?: string
    size?: 'sm' | 'md' | 'pill'
    align?: 'left' | 'right'
    menuMinWidth?: number
    prefix?: string
    nativeSelect?: boolean
    block?: boolean
  }>(),
  {
    id: undefined,
    placeholder: '请选择',
    disabled: false,
    required: false,
    ariaLabel: undefined,
    ariaDescribedby: undefined,
    size: 'md',
    align: 'left',
    menuMinWidth: 0,
    prefix: undefined,
    nativeSelect: true,
    block: true
  }
)

const emit = defineEmits<{
  'update:modelValue': [value: string]
  change: [value: string]
}>()

const instanceId = `studio-select-${Math.random().toString(36).slice(2, 9)}`
const listboxId = `${instanceId}-listbox`

const rootRef = ref<HTMLElement | null>(null)
const triggerRef = ref<HTMLButtonElement | null>(null)
const menuRef = ref<HTMLElement | null>(null)
const isOpen = ref(false)
const activeIndex = ref(-1)
const placedAbove = ref(false)
const menuStyle = ref<Record<string, string>>({})

const selectedOption = computed(() =>
  props.options.find((opt) => opt.value === props.modelValue)
)

const displayLabel = computed(() => {
  if (selectedOption.value) return selectedOption.value.label
  return props.placeholder || '请选择'
})

const isPlaceholder = computed(() => !selectedOption.value || props.modelValue === '')

function findNextEnabled(start: number, step: 1 | -1): number {
  const len = props.options.length
  if (!len) return -1
  let idx = start
  for (let i = 0; i < len; i++) {
    idx = (idx + step + len) % len
    if (!props.options[idx]?.disabled) return idx
  }
  return -1
}

function findFirstEnabled(): number {
  return props.options.findIndex((o) => !o.disabled)
}

function findLastEnabled(): number {
  for (let i = props.options.length - 1; i >= 0; i--) {
    if (!props.options[i]?.disabled) return i
  }
  return -1
}

function updateMenuPosition() {
  const trigger = triggerRef.value
  if (!trigger || typeof window === 'undefined') return
  const rect = trigger.getBoundingClientRect()
  const viewportW = window.innerWidth
  const viewportH = window.innerHeight
  const gap = 6
  const margin = 12

  const minWidth = Math.max(rect.width, props.menuMinWidth || 0)
  const measuredHeight = menuRef.value?.offsetHeight || Math.min(props.options.length * 42 + 12, 384)
  const spaceBelow = viewportH - rect.bottom - margin
  const spaceAbove = rect.top - margin

  const shouldFlip = spaceBelow < Math.min(measuredHeight, 220) && spaceAbove > spaceBelow
  placedAbove.value = shouldFlip

  let left = props.align === 'right' ? rect.right - minWidth : rect.left
  if (left + minWidth > viewportW - margin) {
    left = viewportW - margin - minWidth
  }
  if (left < margin) {
    left = margin
  }

  const maxWidth = viewportW - margin * 2
  const width = Math.min(minWidth, maxWidth)

  const style: Record<string, string> = {
    position: 'fixed',
    left: `${Math.round(left)}px`,
    minWidth: `${Math.round(width)}px`,
    maxWidth: `${Math.round(Math.max(width, Math.min(340, maxWidth)))}px`
  }

  if (shouldFlip) {
    style.bottom = `${Math.round(viewportH - rect.top + gap)}px`
    style.maxHeight = `${Math.max(120, Math.min(384, Math.floor(spaceAbove - gap)))}px`
  } else {
    style.top = `${Math.round(rect.bottom + gap)}px`
    style.maxHeight = `${Math.max(120, Math.min(384, Math.floor(spaceBelow - gap)))}px`
  }

  menuStyle.value = style
}

function scrollActiveIntoView() {
  if (activeIndex.value < 0 || !menuRef.value) return
  const el = menuRef.value.querySelector<HTMLElement>(`[data-opt-index="${activeIndex.value}"]`)
  el?.scrollIntoView({ block: 'nearest' })
}

async function openMenu() {
  if (props.disabled || isOpen.value) return
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent(OPEN_EVENT, { detail: instanceId }))
  }
  isOpen.value = true
  const currentIdx = props.options.findIndex((o) => o.value === props.modelValue && !o.disabled)
  activeIndex.value = currentIdx >= 0 ? currentIdx : findFirstEnabled()
  await nextTick()
  updateMenuPosition()
  await nextTick()
  updateMenuPosition()
  scrollActiveIntoView()
}

function closeMenu(returnFocus = false) {
  if (!isOpen.value) return
  isOpen.value = false
  activeIndex.value = -1
  if (returnFocus) {
    triggerRef.value?.focus()
  }
}

function toggleMenu() {
  if (isOpen.value) {
    closeMenu(false)
  } else {
    void openMenu()
  }
}

function selectOption(opt: StudioSelectOption) {
  if (opt.disabled) return
  const changed = opt.value !== props.modelValue
  emit('update:modelValue', opt.value)
  if (changed) {
    emit('change', opt.value)
  }
  closeMenu(true)
}

function onNativeChange(event: Event) {
  const value = (event.target as HTMLSelectElement).value
  emit('update:modelValue', value)
  emit('change', value)
}

function onNativeFocus() {
  if (props.disabled) return
  triggerRef.value?.focus()
}

function onTriggerKeydown(event: KeyboardEvent) {
  if (props.disabled) return
  switch (event.key) {
    case 'ArrowDown':
      event.preventDefault()
      if (!isOpen.value) {
        void openMenu()
      } else {
        activeIndex.value = findNextEnabled(activeIndex.value, 1)
        scrollActiveIntoView()
      }
      break
    case 'ArrowUp':
      event.preventDefault()
      if (!isOpen.value) {
        void openMenu()
      } else {
        activeIndex.value = findNextEnabled(activeIndex.value < 0 ? 0 : activeIndex.value, -1)
        scrollActiveIntoView()
      }
      break
    case 'Home':
      if (isOpen.value) {
        event.preventDefault()
        activeIndex.value = findFirstEnabled()
        scrollActiveIntoView()
      }
      break
    case 'End':
      if (isOpen.value) {
        event.preventDefault()
        activeIndex.value = findLastEnabled()
        scrollActiveIntoView()
      }
      break
    case 'Enter':
    case ' ':
      event.preventDefault()
      if (!isOpen.value) {
        void openMenu()
      } else if (activeIndex.value >= 0) {
        const opt = props.options[activeIndex.value]
        if (opt) selectOption(opt)
      }
      break
    case 'Escape':
      if (isOpen.value) {
        event.preventDefault()
        event.stopPropagation()
        closeMenu(true)
      }
      break
    case 'Tab':
      if (isOpen.value) {
        closeMenu(false)
      }
      break
  }
}

function onDocumentPointerDown(event: PointerEvent) {
  if (!isOpen.value) return
  const target = event.target as Node | null
  if (!target) return
  if (rootRef.value?.contains(target) || menuRef.value?.contains(target)) return
  closeMenu(false)
}

function onOtherSelectOpen(event: Event) {
  const custom = event as CustomEvent<string>
  if (custom.detail !== instanceId && isOpen.value) {
    closeMenu(false)
  }
}

function onWindowReposition() {
  if (isOpen.value) {
    updateMenuPosition()
  }
}

watch(
  () => props.disabled,
  (disabled) => {
    if (disabled && isOpen.value) closeMenu(false)
  }
)

onMounted(() => {
  if (typeof window === 'undefined') return
  document.addEventListener('pointerdown', onDocumentPointerDown, true)
  window.addEventListener(OPEN_EVENT, onOtherSelectOpen)
  window.addEventListener('resize', onWindowReposition)
  window.addEventListener('scroll', onWindowReposition, true)
})

onBeforeUnmount(() => {
  if (typeof window === 'undefined') return
  document.removeEventListener('pointerdown', onDocumentPointerDown, true)
  window.removeEventListener(OPEN_EVENT, onOtherSelectOpen)
  window.removeEventListener('resize', onWindowReposition)
  window.removeEventListener('scroll', onWindowReposition, true)
})
</script>

<template>
  <div
    ref="rootRef"
    class="studio-select"
    :class="[`size-${size}`, { open: isOpen, disabled, block }]"
  >
    <button
      ref="triggerRef"
      type="button"
      class="studio-select-trigger"
      role="combobox"
      aria-haspopup="listbox"
      :aria-expanded="isOpen"
      :aria-controls="listboxId"
      :aria-activedescendant="isOpen && activeIndex >= 0 ? `${instanceId}-opt-${activeIndex}` : undefined"
      :aria-label="ariaLabel"
      :aria-describedby="ariaDescribedby"
      :disabled="disabled"
      @click="toggleMenu"
      @keydown="onTriggerKeydown"
    >
      <span class="studio-select-value">
        <img
          v-if="selectedOption?.thumb"
          :src="selectedOption.thumb"
          alt=""
          class="trigger-thumb"
        />
        <span v-if="prefix" class="trigger-prefix">{{ prefix }}</span>
        <span class="trigger-label" :class="{ placeholder: isPlaceholder && !selectedOption }">
          {{ displayLabel }}
        </span>
      </span>
      <PhCaretDown
        class="trigger-caret"
        :class="{ rotated: isOpen }"
        :size="size === 'pill' ? 13 : 14"
        weight="bold"
        aria-hidden="true"
      />
    </button>

    <!-- Hidden native select preserves form semantics and automated test compatibility -->
    <select
      v-if="nativeSelect"
      :id="id"
      class="studio-select-native"
      tabindex="-1"
      aria-hidden="true"
      :value="modelValue"
      :disabled="disabled"
      :required="required"
      :aria-describedby="ariaDescribedby"
      @change="onNativeChange"
      @focus="onNativeFocus"
    >
      <option
        v-if="placeholder && !options.some((o) => o.value === '')"
        value=""
        disabled
      >
        {{ placeholder }}
      </option>
      <option
        v-for="opt in options"
        :key="opt.value"
        :value="opt.value"
        :disabled="opt.disabled"
      >
        {{ opt.label }}
      </option>
    </select>

    <Teleport to="body">
      <Transition :name="placedAbove ? 'studio-pop-up' : 'studio-pop-down'">
        <div
          v-if="isOpen"
          :id="listboxId"
          ref="menuRef"
          class="studio-select-menu"
          role="listbox"
          :aria-label="ariaLabel || prefix || placeholder"
          :style="menuStyle"
        >
          <button
            v-for="(opt, idx) in options"
            :id="`${instanceId}-opt-${idx}`"
            :key="opt.value"
            type="button"
            role="option"
            class="studio-select-option"
            :class="{
              selected: opt.value === modelValue,
              active: idx === activeIndex,
              disabled: opt.disabled
            }"
            :data-opt-index="idx"
            :aria-selected="opt.value === modelValue"
            :aria-disabled="opt.disabled || undefined"
            :disabled="opt.disabled"
            @mouseenter="!opt.disabled && (activeIndex = idx)"
            @click="selectOption(opt)"
          >
            <img v-if="opt.thumb" :src="opt.thumb" alt="" class="option-thumb" />
            <span class="option-body">
              <span class="option-top">
                <span class="option-label">{{ opt.label }}</span>
                <span v-if="opt.badge" class="option-badge tabular-nums">{{ opt.badge }}</span>
              </span>
              <span v-if="opt.description" class="option-desc">{{ opt.description }}</span>
            </span>
            <span class="option-check" aria-hidden="true">
              <PhCheck v-if="opt.value === modelValue" :size="14" weight="bold" />
            </span>
          </button>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

<style scoped>
.studio-select {
  position: relative;
  display: inline-flex;
  min-width: 0;
}

.studio-select.block {
  width: 100%;
}

.studio-select-trigger {
  width: 100%;
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  color: var(--text-primary);
  background: var(--btn-surface-bg);
  border: 1px solid var(--btn-surface-border);
  box-shadow: var(--btn-surface-shadow);
  font-family: inherit;
  font-weight: 560;
  letter-spacing: 0.004em;
  text-align: left;
  cursor: pointer;
  user-select: none;
  transition:
    border-color 150ms var(--ease-out),
    background 150ms var(--ease-out),
    box-shadow 150ms var(--ease-out),
    color 150ms var(--ease-out),
    transform 130ms var(--ease-out);
}

.studio-select.size-md .studio-select-trigger {
  min-height: 40px;
  padding: 0 11px 0 12px;
  border-radius: 10px;
  font-size: 13.5px;
}

.studio-select.size-sm .studio-select-trigger {
  min-height: 34px;
  padding: 0 10px 0 11px;
  border-radius: 9px;
  font-size: 12.5px;
}

.studio-select.size-pill .studio-select-trigger {
  min-height: 33px;
  padding: 0 11px 0 12px;
  border-radius: 999px;
  border-color: var(--btn-surface-border);
  background: var(--btn-surface-bg);
  box-shadow: var(--btn-surface-shadow);
  font-size: 12.5px;
  font-weight: 580;
}

.studio-select-trigger:hover:not(:disabled) {
  border-color: var(--btn-surface-border-hover);
  background: var(--btn-surface-bg-hover);
  box-shadow: var(--btn-surface-shadow-hover);
}

.studio-select.size-pill .studio-select-trigger:hover:not(:disabled) {
  background: var(--btn-surface-bg-hover);
  border-color: var(--btn-surface-border-hover);
  box-shadow: var(--btn-surface-shadow-hover);
}

.studio-select.open .studio-select-trigger,
.studio-select-trigger:focus-visible {
  outline: none;
  border-color: var(--brand-primary);
  background: #ffffff;
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}

.studio-select-trigger:disabled {
  opacity: 0.56;
  cursor: not-allowed;
  background: var(--bg-subtle);
}

.studio-select-value {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  flex: 1 1 auto;
}

.trigger-thumb {
  width: 20px;
  height: 20px;
  border-radius: 5px;
  object-fit: cover;
  flex-shrink: 0;
  border: 1px solid rgba(0, 0, 0, 0.08);
}

.trigger-prefix {
  color: var(--text-muted);
  font-size: 12px;
  font-weight: 500;
  flex-shrink: 0;
}

.trigger-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trigger-label.placeholder {
  color: var(--text-muted);
  font-weight: 450;
}

.trigger-caret {
  flex-shrink: 0;
  color: var(--text-muted);
  transition: transform 200ms cubic-bezier(0.22, 1, 0.36, 1), color 150ms ease;
}

.studio-select-trigger:hover .trigger-caret,
.studio-select.open .trigger-caret {
  color: var(--text-primary);
}

.trigger-caret.rotated {
  transform: rotate(180deg);
}

.studio-select-native {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
  opacity: 0;
  visibility: hidden;
  pointer-events: none;
}
</style>

<style>
.studio-select-menu {
  z-index: 1200;
  padding: 5px;
  border-radius: 13px;
  background: rgba(255, 255, 255, 0.98);
  backdrop-filter: blur(16px);
  -webkit-backdrop-filter: blur(16px);
  border: 1px solid rgba(24, 24, 27, 0.09);
  box-shadow:
    0 14px 34px -8px rgba(15, 23, 42, 0.16),
    0 4px 12px -2px rgba(15, 23, 42, 0.06);
  display: grid;
  gap: 2px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  scrollbar-color: rgba(24, 24, 27, 0.16) transparent;
}

.studio-select-menu::-webkit-scrollbar {
  width: 5px;
}

.studio-select-menu::-webkit-scrollbar-track {
  background: transparent;
}

.studio-select-menu::-webkit-scrollbar-thumb {
  background: rgba(24, 24, 27, 0.16);
  border-radius: 999px;
}

.studio-select-option {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 10px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: var(--text-secondary, #52525b);
  font-family: inherit;
  font-size: 13px;
  line-height: 1.35;
  text-align: left;
  cursor: pointer;
  transition: background-color 120ms ease, color 120ms ease;
}

.studio-select-option:hover:not(:disabled),
.studio-select-option.active:not(:disabled) {
  background: #f4f4f2;
  color: var(--text-primary, #18181b);
}

.studio-select-option.selected {
  background: #f1f1ef;
  color: var(--text-primary, #18181b);
}

.studio-select-option.selected .option-label {
  font-weight: 650;
}

.studio-select-option.disabled,
.studio-select-option:disabled {
  opacity: 0.48;
  cursor: not-allowed;
}

.option-thumb {
  width: 26px;
  height: 26px;
  border-radius: 6px;
  object-fit: cover;
  flex-shrink: 0;
  border: 1px solid rgba(0, 0, 0, 0.07);
}

.option-body {
  display: grid;
  gap: 2px;
  min-width: 0;
  flex: 1 1 auto;
}

.option-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}

.option-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.option-badge {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 999px;
  background: rgba(24, 24, 27, 0.06);
  color: var(--text-secondary, #52525b);
  font-size: 11px;
  font-weight: 600;
}

.studio-select-option.selected .option-badge {
  background: rgba(24, 24, 27, 0.1);
  color: var(--text-primary, #18181b);
}

.option-desc {
  font-size: 11.5px;
  color: var(--text-muted, #71717a);
  line-height: 1.35;
}

.option-check {
  width: 16px;
  height: 16px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  color: var(--text-primary, #18181b);
}

.studio-pop-down-enter-active,
.studio-pop-down-leave-active,
.studio-pop-up-enter-active,
.studio-pop-up-leave-active {
  transition:
    opacity 150ms cubic-bezier(0.22, 1, 0.36, 1),
    transform 160ms cubic-bezier(0.22, 1, 0.36, 1);
}

.studio-pop-down-enter-from,
.studio-pop-down-leave-to {
  opacity: 0;
  transform: translateY(-5px) scale(0.985);
}

.studio-pop-up-enter-from,
.studio-pop-up-leave-to {
  opacity: 0;
  transform: translateY(5px) scale(0.985);
}

@media (prefers-reduced-motion: reduce) {
  .studio-pop-down-enter-active,
  .studio-pop-down-leave-active,
  .studio-pop-up-enter-active,
  .studio-pop-up-leave-active,
  .trigger-caret {
    transition: none;
  }
}
</style>
