<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { configurePost, fetchOwnedPost, communityTags, type OwnedPost, type PostInput } from '@/api/community'
import { ApiError } from '@/api/http'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import type { TaskRecipe } from '@/types/templates'
import { fallbackModelQuote } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'

const props = defineProps<{ assetId: string; shareVersion: number; published: boolean; recipe?: TaskRecipe }>()
const auth = useAuthStore()
const current = ref<OwnedPost>()
const loading = ref(false)
const saving = ref(false)
const message = ref('')
const listed = ref(false)
const allowRemix = ref(false)
const title = ref('')
const category = ref('PRODUCT')
const tags = ref<string[]>([])
const confirmation = ref<PostInput>()
let request: AbortController | undefined
const statuses: Record<string, string> = {
  NONE: '尚未申请', PENDING: '等待文案审核', LIVE: '审核通过', REJECTED: '审核未通过', HIDDEN: '已撤展', BLOCKED: '运营已下架'
}
const canApply = computed(() => props.published && current.value?.enabled && current.value.status !== 'BLOCKED')
const visible = computed(() => current.value?.enabled || current.value?.postId || message.value || loading.value)
const canSave = computed(() => !loading.value && !saving.value && !!current.value
  && (!listed.value || canApply.value && !!title.value.trim() && title.value.trim().length <= 40 && (!allowRemix.value || !!props.recipe)))

function apply(value: OwnedPost): void {
  current.value = value
  listed.value = value.listed
  allowRemix.value = value.allowRemix
  title.value = value.title
  category.value = value.category
  tags.value = [...value.tags]
}

async function load(notice = ''): Promise<void> {
  request?.abort()
  const operation = new AbortController()
  request = operation
  loading.value = true
  message.value = notice
  if (!auth.isLoggedIn) { loading.value = false; return }
  try {
    const value = await fetchOwnedPost(props.assetId, operation.signal)
    if (!operation.signal.aborted) apply(value)
  } catch (error) {
    if (!operation.signal.aborted) message.value = formatApiErrorMessage(error, '无法读取广场授权，请刷新。')
  } finally {
    if (!operation.signal.aborted) loading.value = false
  }
}

function preview(): void {
  if (!canSave.value || !current.value) return
  confirmation.value = listed.value ? {
    shareVersion: current.value.shareVersion, revision: current.value.revision, listed: true,
    allowRemix: allowRemix.value, title: title.value.trim(), category: category.value, tags: [...tags.value]
  } : { shareVersion: current.value.shareVersion, revision: current.value.revision, listed: false }
}

async function save(): Promise<void> {
  const input = confirmation.value
  const operation = request
  if (!input || !operation || saving.value) return
  confirmation.value = undefined
  saving.value = true
  message.value = ''
  try {
    const value = await configurePost(props.assetId,input,operation.signal)
    if (!operation.signal.aborted) {
      apply(value)
      message.value = value.status === 'PENDING' ? '已提交文案审核。' : value.listed ? '授权已更新。' : '已撤下广场，原分享链接仍可使用。'
    }
  } catch (error) {
    if (operation.signal.aborted) return
    if (error instanceof ApiError && error.status === 409) {
      saving.value = false
      await load('状态已更新，请检查当前配置后重新确认。')
    } else {
      message.value = formatApiErrorMessage(error, '暂时无法确认保存结果，请刷新配置后核对。')
    }
  } finally {
    if (!operation.signal.aborted) saving.value = false
  }
}

watch([() => props.assetId, () => props.shareVersion, () => auth.session], () => {
  request?.abort()
  current.value = undefined
  confirmation.value = undefined
  saving.value = false
  listed.value = allowRemix.value = false
  title.value = ''
  tags.value = []
  void load()
}, { immediate: true, flush: 'sync' })
onScopeDispose(() => request?.abort())
</script>

<template>
  <section v-if="visible" class="community-consent" aria-label="广场展示授权">
    <h2 class="section-title">广场展示</h2>
    <p v-if="loading" role="status">正在读取授权…</p>
    <p v-if="message" class="notice-banner warning" role="status">{{ message }}</p>
    <button v-if="!loading" type="button" class="btn btn-ghost btn-sm" :disabled="saving" @click="load()">刷新授权</button>
    <template v-if="current">
      <p>{{ statuses[current.status] }}<template v-if="current.thumbnailStatus === 'FAILED' && current.listed"> · 缩略图生成失败，请重新保存当前授权以重试</template>
        <template v-else-if="current.status === 'LIVE' && current.thumbnailStatus !== 'READY'"> · 缩略图处理中</template></p>
      <p v-if="current.publicReason" class="notice-banner warning">{{ current.publicReason }}</p>
      <p v-if="!published">发布审核通过的原图后，可以单独申请广场展示。</p>
      <form @submit.prevent="preview">
        <label class="consent-choice"><input v-model="listed" type="checkbox" :disabled="!canApply && !current.listed || saving" />加入广场</label>
        <template v-if="listed">
          <label :for="'post-title-' + assetId">标题</label>
          <input :id="'post-title-' + assetId" v-model="title" type="text" maxlength="40" required :disabled="!canApply || saving" />
          <label :for="'post-category-' + assetId">分类</label>
          <select :id="'post-category-' + assetId" v-model="category" :disabled="!canApply || saving">
            <option value="PRODUCT">商品</option><option value="ILLUSTRATION">插画</option>
          </select>
          <fieldset :disabled="!canApply || saving">
            <legend>标签（最多三个）</legend>
            <label v-for="tag in communityTags" :key="tag.key" class="tag-choice">
              <input v-model="tags" type="checkbox" :value="tag.key" :disabled="tags.length >= 3 && !tags.includes(tag.key)" />{{ tag.label }}
            </label>
          </fieldset>
          <label class="consent-choice"><input v-model="allowRemix" type="checkbox" :disabled="!canApply || saving" />允许他人查看提示词并做同款</label>
          <p>他人已读取的文字和已下载的图片无法远程收回。修改文案或开启同款需要重新审核。</p>
        </template>
        <button type="submit" class="btn btn-secondary" :disabled="!canSave || !listed && !current.listed">
          {{ saving ? '保存中…' : listed ? '预览并确认授权' : '撤下广场' }}
        </button>
      </form>
    </template>
    <ConfirmModal :open="!!confirmation" :title="confirmation?.listed ? '确认公开内容' : '撤下广场？'"
      :message="confirmation?.listed ? '审核通过后将公开以下内容。' : '将停止广场展示和做同款。原分享链接仍可使用。'"
      confirm-label="确认保存" @confirm="save" @cancel="confirmation = undefined">
      <template v-if="confirmation?.listed">
        <p>{{ confirmation.title }} · {{ confirmation.category === 'PRODUCT' ? '商品' : '插画' }}</p>
        <p>创作者化名 {{ current?.alias }}</p>
        <p>标签 {{ confirmation.tags?.map(key => communityTags.find(tag => tag.key === key)?.label).join('、') || '无' }}</p>
        <template v-if="confirmation.allowRemix && recipe">
          <p>允许查看提示词并做同款</p>
          <p class="prompt-preview">{{ recipe.prompt }}</p>
          <p>{{ fallbackModelQuote(recipe.modelId).modelName }} · {{ recipe.width }} × {{ recipe.height }}</p>
        </template>
      </template>
    </ConfirmModal>
  </section>
</template>

<style scoped>
.community-consent { padding-top: 20px; border-top: 1px solid var(--border-subtle); margin-top: 20px; }
form { display: grid; gap: 12px; }
form > input, select { width: 100%; padding: 9px; font: inherit; border: 1px solid var(--border-subtle); border-radius: var(--radius-sm); background: var(--bg-surface); color: var(--text-primary); }
fieldset { padding: 10px; border: 1px solid var(--border-subtle); border-radius: var(--radius-sm); }
.tag-choice { display: inline-flex; gap: 4px; align-items: center; margin: 5px 8px 5px 0; }
.consent-choice { display: flex; gap: 8px; align-items: start; font-weight: 600; }
p { color: var(--text-secondary); font-size: 13px; overflow-wrap: anywhere; }
.prompt-preview { white-space: pre-wrap; }
</style>
