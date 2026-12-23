<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { PhArrowsClockwise, PhCheck } from '@phosphor-icons/vue'
import ShareOption from '@/components/ShareOption.vue'
import { configurePost, fetchOwnedPost, communityTags, type OwnedPost, type PostInput } from '@/api/community'
import { ApiError } from '@/api/http'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { useAuthStore } from '@/stores/auth'
import type { TaskRecipe } from '@/types/templates'
import { fallbackModelQuote } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{
  assetId: string; shareVersion: number; startEditing?: boolean; recipe?: TaskRecipe
  direct?: boolean; busy?: boolean
}>()
const emit = defineEmits<{ 'refresh-sharing': []; editing: [boolean] }>()
const auth = useAuthStore()
const current = ref<OwnedPost>()
const loading = ref(false)
const saving = ref(false)
const editing = ref(false)
const message = ref('')
const error = ref('')
const allowRemix = ref(false)
const title = ref('')
const category = ref('PRODUCT')
const tags = ref<string[]>([])
const confirmation = ref<PostInput>()
let request: AbortController | undefined

const canApply = computed(() => current.value?.enabled && current.value.status !== 'BLOCKED')
const ready = computed(() => current.value?.status === 'LIVE' && current.value.thumbnailStatus === 'READY')
const failed = computed(() => current.value?.thumbnailStatus === 'FAILED')
const canSave = computed(() => !loading.value && !saving.value && canApply.value
  && !!title.value.trim() && title.value.trim().length <= 40 && (!allowRemix.value || !!props.recipe))
const withdrawal = computed(() => current.value?.status === 'LIVE' ? '从社区撤下' : '撤回投稿')
const status = computed(() => {
  const post = current.value
  if (!post?.enabled) return '社区暂未开放，仍可单独分享链接。'
  if (post.status === 'BLOCKED') return '作品已被下架，暂时无法重新投稿。'
  if (post.status === 'REJECTED') return '投稿未通过，请修改后重新提交。'
  if (post.listed && failed.value) return '封面生成失败，请重新保存投稿以重试。'
  if (post.status === 'PENDING') return props.direct ? '这篇旧投稿还未公开。编辑并确认发布后即可展示。' : '等待文案审核。通过后，作品会出现在社区的「最新」里。'
  return '正在生成封面，完成后会自动出现在社区。'
})
const previewMessage = computed(() => {
  if (!confirmation.value?.listed) return '将停止社区展示和做同款，原分享链接仍可使用。'
  return props.direct
    ? '确认后，所有人都能在社区和分享页查看原图。已下载的图片和已读的文字无法收回。'
    : '以下内容将在审核通过后公开。已下载的图片和已读的文字无法收回。'
})

function edit(): void {
  const post = current.value
  if (!post || !canApply.value) return
  allowRemix.value = post.listed && post.allowRemix
  title.value = post.title
  category.value = post.category
  tags.value = [...post.tags]
  editing.value = true
  message.value = error.value = ''
}

async function load(contextChanged = false): Promise<void> {
  request?.abort()
  const operation = new AbortController()
  request = operation
  loading.value = saving.value = editing.value = false
  confirmation.value = current.value = undefined
  message.value = error.value = ''
  if (!auth.isLoggedIn) return
  loading.value = true
  try {
    const value = await fetchOwnedPost(props.assetId, operation.signal)
    if (operation.signal.aborted) return
    if (value.shareVersion !== props.shareVersion) {
      error.value = '链接分享状态已变化，请刷新后重试。'
      emit('refresh-sharing')
      return
    }
    current.value = value
    if (contextChanged && props.startEditing && !value.listed) edit()
  } catch (failure) {
    if (!operation.signal.aborted) error.value = formatApiErrorMessage(failure, '无法读取投稿状态，请重试。')
  } finally {
    if (!operation.signal.aborted) loading.value = false
  }
}

function preview(listed: boolean): void {
  if (!current.value || saving.value || (listed ? !canSave.value : !current.value.listed)) return
  const { shareVersion, revision } = current.value
  confirmation.value = listed ? {
    shareVersion, revision, listed, allowRemix: allowRemix.value, title: title.value.trim(),
    category: category.value, tags: [...tags.value], publishNow: props.direct || undefined
  } : { shareVersion, revision, listed }
}

async function save(): Promise<void> {
  const input = confirmation.value
  const operation = request
  if (!input || !operation || saving.value) return
  confirmation.value = undefined
  saving.value = true
  message.value = error.value = ''
  try {
    const value = await configurePost(props.assetId, input, operation.signal)
    if (operation.signal.aborted) return
    current.value = value
    editing.value = false
    if (value.shareVersion !== props.shareVersion) emit('refresh-sharing')
    if (!value.listed) message.value = '已撤回，原分享链接仍可使用。'
    else if (value.status === 'LIVE') message.value = '投稿设置已保存。'
  } catch (failure) {
    if (operation.signal.aborted) return
    if (failure instanceof ApiError && failure.status === 409) {
      await load()
      if (current.value) message.value = '状态已更新，请检查后重新确认。'
    } else {
      error.value = formatApiErrorMessage(failure, '保存结果暂时无法确认，请刷新投稿状态后核对。')
    }
  } finally {
    if (!operation.signal.aborted) saving.value = false
  }
}

watch(editing, value => emit('editing', value))
watch([() => props.assetId, () => props.shareVersion, () => props.direct, () => auth.session],
  () => void load(true), { immediate: true, flush: 'sync' })
// A newly published post becomes discoverable once the thumbnail worker finishes.
watch([current, editing, saving, loading], ([post, isEditing, isSaving, isLoading], _, cleanup) => {
  if (!post?.enabled || post.status !== 'LIVE' || ready.value || failed.value || isEditing || isSaving || isLoading) return
  const operation = new AbortController()
  let timer: ReturnType<typeof setTimeout>
  let attempts = 0
  async function checkCover() {
    try {
      const latest = await fetchOwnedPost(props.assetId, operation.signal)
      if (operation.signal.aborted) return
      if (latest.shareVersion !== props.shareVersion) return emit('refresh-sharing')
      if (latest.thumbnailStatus !== post?.thumbnailStatus || latest.revision !== post?.revision || !latest.enabled) {
        current.value = latest
        return
      }
      if (++attempts < 6) timer = setTimeout(checkCover, 2500)
    } catch { /* Manual refresh remains available. */ }
  }
  timer = setTimeout(checkCover, 2000)
  cleanup(() => { clearTimeout(timer); operation.abort() })
})
onScopeDispose(() => request?.abort())
</script>

<template>
  <div class="community-consent">
    <p v-if="loading" role="status">正在读取投稿状态…</p>
    <p v-if="message" class="notice-banner info" role="status">{{ message }}</p>
    <p v-if="error" class="notice-banner danger" role="alert">{{ error }}</p>
    <button v-if="error" class="btn btn-secondary btn-sm" type="button" @click="load()">重新读取投稿状态</button>
    <template v-if="current">
      <p v-if="current.publicReason" class="notice-banner warning">{{ current.publicReason }}</p>
      <template v-if="!editing">
        <ShareOption v-if="canApply && !current.listed" community>
          <template #title>灵感社区</template>
          <template #description>{{ direct ? '发布后，所有人都能看到' : '审核通过后，所有人可见' }}</template>
          <button class="btn btn-primary btn-sm" type="button" :disabled="saving || busy" @click="edit">
            {{ direct ? '发布作品' : '社区投稿' }}
          </button>
        </ShareOption>
        <ShareOption v-else-if="ready && current.enabled" community>
          <template #title>{{ current.title }}</template>
          <template #description>
            <span class="live">已发布</span> · {{ current.allowRemix ? '允许做同款' : '提示词不公开' }}
          </template>
          <RouterLink :to="'/explore/' + current.postId" class="btn btn-primary btn-sm" aria-label="查看社区作品">
            查看作品
          </RouterLink>
        </ShareOption>
        <template v-else>
          <div v-if="current.listed" class="post-summary">
            <strong>{{ current.title }}</strong>
            <p>{{ current.alias }} · {{ current.allowRemix ? '已允许做同款' : '提示词不公开' }}</p>
          </div>
          <p role="status">{{ status }}</p>
        </template>
        <div v-if="current.listed || !canApply" class="post-actions">
          <button v-if="current.listed && canApply" type="button" class="btn btn-ghost btn-sm" :disabled="saving" @click="edit">
            {{ current.status === 'REJECTED' ? '修改并重提' : direct ? '编辑作品' : '编辑投稿' }}
          </button>
          <button v-if="!ready || !current.enabled" type="button" class="btn btn-ghost btn-sm" :disabled="saving" @click="load()">
            <PhArrowsClockwise :size="16" />刷新状态
          </button>
          <button v-if="current.listed" type="button" class="btn btn-ghost btn-sm remove-post" :disabled="saving" @click="preview(false)">
            {{ saving ? '撤回中…' : withdrawal }}
          </button>
        </div>
      </template>
      <form v-else @submit.prevent="preview(true)">
        <div class="field">
          <label :for="'post-title-' + assetId">作品标题 <small>{{ title.length }}/40</small></label>
          <input :id="'post-title-' + assetId" v-model="title" type="text" maxlength="40" required
            placeholder="给这张图起个名字" :disabled="saving" />
        </div>
        <fieldset :disabled="saving">
          <legend>分类</legend>
          <div class="categories">
            <label v-for="(name, key) in { PRODUCT: '商品', ILLUSTRATION: '插画' }" :key="key" class="choice">
              <input v-model="category" type="radio" name="category" :value="key" />
              <PhCheck v-if="category === key" :size="14" weight="bold" />{{ name }}
            </label>
          </div>
        </fieldset>
        <fieldset :disabled="saving">
          <legend>风格标签 <small>选填，最多 3 个</small></legend>
          <div class="tags">
            <label v-for="tag in communityTags" :key="tag.key" class="choice">
              <input v-model="tags" type="checkbox" :value="tag.key" :disabled="tags.length >= 3 && !tags.includes(tag.key)" />
              {{ tag.label }}
            </label>
          </div>
        </fieldset>
        <div class="remix">
          <label><input v-model="allowRemix" type="checkbox" :disabled="saving || (!recipe && !allowRemix)" />允许他人查看提示词并做同款</label>
          <p v-if="!recipe">创作参数暂不可用，可关闭同款后投稿。</p>
          <p v-else>{{ allowRemix ? '登录用户可查看提示词、模型和尺寸。' : '关闭时，提示词和创作参数仅自己可见。' }}</p>
        </div>
        <p v-if="!direct && current.status === 'LIVE'">修改标题、分类、标签或开启同款后，作品会暂时下架，等待重新审核。单独关闭同款立即生效。</p>
        <div class="edit-actions">
          <button type="button" class="btn btn-ghost" :disabled="saving" @click="editing = false">取消</button>
          <button type="submit" class="btn btn-primary" :disabled="!canSave">{{ saving ? '保存中…' : direct ? '预览并发布' : '预览投稿' }}</button>
        </div>
      </form>
    </template>
    <ConfirmModal :open="!!confirmation" :title="confirmation?.listed ? (direct ? '发布到灵感社区' : '确认社区投稿') : withdrawal + '？'"
      :message="previewMessage"
      :confirm-label="confirmation?.listed ? (direct ? '确认发布' : '确认提交') : '确认撤回'" :danger="!confirmation?.listed"
      @confirm="save" @cancel="confirmation = undefined">
      <div v-if="confirmation?.listed" class="preview">
        <div class="preview-art"><PrivateImage :asset-id="assetId" :alt="confirmation.title" compact /></div>
        <div>
          <strong>{{ confirmation.title }}</strong>
          <p>{{ current?.alias }} · {{ confirmation.category === 'PRODUCT' ? '商品' : '插画' }}</p>
          <p v-if="confirmation.tags?.length">{{ confirmation.tags.map(key => communityTags.find(tag => tag.key === key)?.label).join('、') }}</p>
        </div>
        <template v-if="confirmation.allowRemix && recipe">
          <strong>允许查看提示词并做同款</strong>
          <p class="prompt-preview">{{ recipe.prompt }}</p>
          <p>{{ fallbackModelQuote(recipe.modelId).modelName }} · {{ recipe.width }} × {{ recipe.height }}</p>
        </template>
        <p v-else>不公开提示词，不允许做同款</p>
      </div>
    </ConfirmModal>
  </div>
</template>

<style scoped>
.community-consent, form, .field, .preview { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; }
.community-consent, .preview { font-size: 13.5px; overflow-wrap: anywhere; }
p { margin: 0; color: var(--text-secondary); line-height: 1.6; }
.post-summary, .remix {
  padding: 12px 13px;
  border-radius: 10px;
  background: var(--bg-canvas);
  border: 1px solid var(--border-subtle);
}
.post-summary p, .remix p { margin-top: 4px; font-size: 12.5px; color: var(--text-muted); }
.live { color: var(--tone-success-text); font-weight: 650; }
.post-actions, .edit-actions, .tags, .categories { display: flex; gap: 8px; flex-wrap: wrap; }
.post-actions { align-items: center; gap: 4px; margin-inline: -6px; }
.post-actions button { padding-inline: 6px; font-weight: 550; }
.post-actions .remove-post { margin-left: auto; }
.remove-post:hover:not(:disabled) { color: var(--tone-danger-text); background: var(--tone-danger-bg); }
.edit-actions { justify-content: flex-end; }
.community-consent > .btn { justify-self: start; }
form { gap: 15px; }
.field { gap: 6px; }
.field label, legend, .remix label { font-size: 13px; font-weight: 650; color: var(--text-primary); }
small { font-weight: 450; color: var(--text-muted); font-size: 12px; }
.field label { display: flex; justify-content: space-between; align-items: center; }
.field input {
  width: 100%;
  min-height: 40px;
  padding: 8px 12px;
  border: 1px solid var(--border-default);
  border-radius: 10px;
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 13.5px;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}
.field input:focus {
  outline: none;
  border-color: var(--brand-primary);
  box-shadow: 0 0 0 3px rgba(24, 24, 27, 0.08);
}
fieldset { padding: 0; margin: 0; border: 0; min-width: 0; }
legend { padding: 0; margin-bottom: 6px; }
.choice {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  border: 1px solid var(--border-default);
  border-radius: 9px;
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
  min-height: 32px;
  padding: 0 10px;
  transition: background-color var(--transition-fast), border-color var(--transition-fast), color var(--transition-fast);
}
.categories .choice { flex: 1; min-height: 38px; font-size: 13.5px; }
.categories .choice:has(:checked) {
  background: var(--bg-surface);
  color: var(--text-primary);
  border: 1.5px solid var(--brand-primary);
  font-weight: 650;
}
.tags { display: flex; flex-wrap: wrap; gap: 6px; }
.tags .choice { border-radius: 8px; background: var(--bg-subtle); border-color: transparent; }
.tags .choice:has(:checked) {
  background: var(--brand-primary);
  color: var(--brand-on-primary);
  border-color: var(--brand-primary);
  font-weight: 600;
}
.choice input { position: absolute; inset: 0; width: 100%; height: 100%; margin: 0; opacity: 0; cursor: pointer; }
.choice:has(:focus-visible) { outline: 2px solid var(--brand-primary); outline-offset: 2px; }
.choice:hover:has(:enabled) { border-color: var(--border-strong); }
.choice:has(:disabled) { opacity: 0.5; }
.choice input:disabled { cursor: not-allowed; }
.remix label { display: flex; align-items: center; gap: 8px; cursor: pointer; }
.remix input { margin: 0; width: 16px; height: 16px; accent-color: var(--brand-primary); flex-shrink: 0; }
.remix p { margin-left: 24px; }
.preview { margin-top: 14px; max-height: min(48dvh, 390px); overflow: auto; gap: 8px; }
.preview-art { height: min(19dvh, 160px); }
.prompt-preview { white-space: pre-wrap; }
</style>
