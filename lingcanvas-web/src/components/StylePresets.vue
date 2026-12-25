<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { PhBookmarkSimple, PhFloppyDisk, PhX } from '@phosphor-icons/vue'
import ConfirmModal from '@/components/ConfirmModal.vue'
import type { CreationTemplate } from '@/types/templates'

type Preset = { keys: string[]; name?: string; fields?: Record<string, string> }
const props = defineProps<{ template: CreationTemplate; owner?: string; limit: number }>()
const styles = defineModel<string[]>({ required: true })
const fields = defineModel<Record<string, string>>('fields', { required: true })
const storageKey = computed(() => ['lingcanvas.styles', props.owner || 'guest', props.template.templateId, props.template.version].join('.'))
const presets = ref<Preset[]>([])
const naming = ref(false)
const name = ref('')
const pending = ref<Preset>()
const error = ref('')
const labels = computed(() => new Map(props.template.styles.map(s => [s.key, s.label])))
const title = (p: Preset) => p.name || p.keys.map(key => labels.value.get(key)).join(' + ')
const exists = computed(() => presets.value.some(p => !p.name && p.keys.join(',') === styles.value.join(',')))
const duplicate = computed(() => presets.value.some(p => p.name === name.value.trim()))
const canSave = computed(() => styles.value.length > 0 && styles.value.length <= props.limit)

function valid(p: Preset) {
  if (!Array.isArray(p?.keys) || !p.keys.length || new Set(p.keys).size !== p.keys.length ||
      !p.keys.every(key => labels.value.has(key))) return false
  if (p.name === undefined) return p.fields === undefined
  return typeof p.name === 'string' && p.name.trim() && p.name.length <= 24 && p.fields &&
    Object.entries(p.fields).every(([key, value]) => typeof value === 'string' &&
      props.template.fields.some(f => f.key === key && value.length <= f.maxLength))
}

watch(storageKey, key => {
  presets.value = []
  naming.value = false
  name.value = ''
  pending.value = undefined
  error.value = ''
  try {
    const raw = JSON.parse(localStorage.getItem(key) || '[]')
    if (Array.isArray(raw)) presets.value = raw.map(p => Array.isArray(p) ? { keys: p } : p).filter(valid)
  } catch { error.value = '暂时无法读取本机收藏。' }
}, { immediate: true })

function save(next: Preset[]) {
  try {
    localStorage.setItem(storageKey.value, JSON.stringify(next))
    presets.value = next
    error.value = ''
    return true
  } catch {
    error.value = '无法保存，请检查浏览器存储权限。'
    return false
  }
}

function saveNamed() {
  if (!canSave.value || !name.value.trim() || duplicate.value) return
  if (save([...presets.value, { name: name.value.trim(), keys: [...styles.value], fields: { ...fields.value } }])) {
    naming.value = false
    name.value = ''
  }
}

function apply(p: Preset, confirmed = false) {
  pending.value = undefined
  if (p.keys.length > props.limit) return
  if (p.fields) {
    if (!confirmed && Object.entries(fields.value).some(([key, value]) => value && value !== p.fields?.[key])) {
      pending.value = p
      return
    }
    fields.value = { ...p.fields }
  }
  styles.value = [...p.keys]
}
</script>

<template>
  <div class="presets">
    <button type="button" class="save" :disabled="!canSave || exists" @click="save([...presets, { keys: [...styles] }])">
      <PhBookmarkSimple :size="16" :weight="exists ? 'fill' : 'regular'" />
      {{ exists ? '已收藏到本机' : styles.length > 1 ? '收藏风格组合到本机' : '收藏风格到本机' }}
    </button>
    <button type="button" :disabled="!canSave && !naming" :aria-expanded="naming" @click="naming = !naming">
      <PhFloppyDisk :size="16" />保存为模板
    </button>
    <div v-if="naming" class="editor">
      <small>将画面参数和所选风格保存在本机浏览器，仅在当前创作主题下可用。</small>
      <input v-model="name" maxlength="24" placeholder="输入模板名称" aria-label="模板名称"
        @keydown.enter.prevent="saveNamed" @keydown.esc.prevent="naming = false" />
      <button type="button" :disabled="!canSave || !name.trim() || duplicate" @click="saveNamed">保存</button>
      <button type="button" @click="naming = false">取消</button>
      <small v-if="duplicate" role="alert">这个名称已使用，请换一个。</small>
    </div>
    <span v-for="(p, i) in presets" :key="p.name ? 'named-' + p.name : p.keys.join(',')" class="preset">
      <button type="button" :disabled="p.keys.length > limit" @click="apply(p)">
        <PhFloppyDisk v-if="p.name" :size="16" />
        {{ title(p) }}{{ p.keys.length > limit ? '（超出上限）' : '' }}
      </button>
      <button type="button" :aria-label="(p.name ? '移除模板，' : '移除收藏，') + title(p)"
        @click="save(presets.filter((_, j) => j !== i))"><PhX :size="14" /></button>
    </span>
    <small v-if="error" role="alert">{{ error }}</small>
    <ConfirmModal :open="!!pending" title="应用保存的模板" :message="'使用「' + pending?.name + '」会替换当前画面参数和风格。'"
      confirm-label="替换并应用" @confirm="pending && apply(pending, true)" @cancel="pending = undefined" />
  </div>
</template>

<style scoped>
.presets,
.preset,
.editor,
button {
  display: flex;
  align-items: center;
  gap: 5px;
}

.presets,
.editor {
  flex-wrap: wrap;
  gap: 7px;
}

.presets {
  margin-top: 8px;
}

.editor {
  width: 100%;
  padding: 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: 12px;
}

.editor small {
  width: 100%;
  color: var(--text-secondary);
  font-size: 12px;
}

.editor input {
  flex: 1;
  min-width: 0;
  background: var(--bg-surface);
  color: var(--text-primary);
  border: 1px solid var(--border-default);
  border-radius: 8px;
  padding: 7px 10px;
  font-size: 13px;
}

.preset {
  max-width: 100%;
  background: var(--btn-surface-bg);
  border: 1px solid var(--btn-surface-border);
  box-shadow: var(--btn-surface-shadow);
  padding: 0 7px;
  border-radius: 8px;
}

button {
  overflow-wrap: anywhere;
  color: var(--text-secondary);
  background: transparent;
  border: 1px solid transparent;
  border-radius: 8px;
  padding: 0 8px;
  font-size: 12px;
  font-weight: 550;
  min-height: 28px;
  transition: background-color 140ms var(--ease-out), border-color 140ms var(--ease-out), color 140ms var(--ease-out);
}

button:disabled {
  color: var(--text-muted);
  opacity: 0.48;
  cursor: default;
}

button:hover:not(:disabled) {
  background: rgba(24, 24, 27, 0.05);
  border-color: rgba(24, 24, 27, 0.08);
  color: var(--text-primary);
  text-decoration: none;
}
</style>
