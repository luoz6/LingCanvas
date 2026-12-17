<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowLeft,
  PhArrowSquareOut,
  PhArrowsClockwise,
  PhCheckCircle,
  PhCopy,
  PhDownloadSimple,
  PhGlobe,
  PhLock,
  PhPaperPlaneTilt,
  PhSpinnerGap
} from '@phosphor-icons/vue'
import {
  appealAssetReview,
  fetchAssetSharing,
  publishAsset,
  submitAssetForReview,
  withdrawAsset
} from '@/api/assets'
import { fetchAssetRecipe } from '@/api/creation'
import { ApiError } from '@/api/http'
import ConfirmModal from '@/components/ConfirmModal.vue'
import PrivateImage from '@/components/PrivateImage.vue'
import CommunityConsent from '@/components/CommunityConsent.vue'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'
import { useMediaStore } from '@/stores/media'
import { useUiStore } from '@/stores/ui'
import type { ApiAssetSharing } from '@/types/api'
import type { TaskRecipe } from '@/types/templates'
import { fallbackModelQuote } from '@/utils/catalogMeta'
import { formatApiErrorMessage } from '@/utils/errorMap'
import {
  createShareUrl,
  extractShareToken,
  formatLocalDateTime,
  formatWorkDisplayName,
  triggerBlobDownload
} from '@/utils/format'

const authStore = useAuthStore()
const creationStore = useCreationStore()
const mediaStore = useMediaStore()
const uiStore = useUiStore()
const route = useRoute()
const router = useRouter()

const assetId = computed(() => String(route.params.assetId || ''))
const sharing = ref<ApiAssetSharing | null>(null)
const loadingSharing = ref(false)
const notFound = ref(false)
const loadError = ref('')
const conflictNotice = ref('')
const actionLoading = ref(false)
const downloading = ref(false)
const withdrawModalOpen = ref(false)
const appealText = ref('')
const appealOpen = ref(false)
const withdrawnLocally = ref(false)
const recipe = ref<{ taskId: string; recipe: TaskRecipe }>()
const recipeError = ref('')
let recipeRequest: AbortController | undefined
let sharingSequence = 0

const relatedTask = computed(() => {
  const qTask = route.query.fromTask as string | undefined
  if (qTask) {
    const byId = creationStore.tasks.find((t) => t.taskId === qTask)
    if (byId) return byId
  }
  return (
    creationStore.tasks.find((t) => t.assets.some((a) => a.assetId === assetId.value)) ?? null
  )
})

const displayTitle = computed(() => {
  if (relatedTask.value) {
    return formatWorkDisplayName(relatedTask.value.createdAt)
  }
  return `作品 ${assetId.value}`
})

const shareToken = computed(() => extractShareToken(sharing.value?.sharePath))
const sharePageUrl = computed(() => (shareToken.value ? createShareUrl(shareToken.value) : ''))

const looksWithdrawnBefore = computed(() => {
  if (!sharing.value) return false
  if (sharing.value.visibility !== 'PRIVATE' || sharing.value.auditStatus !== 'APPROVED') {
    return false
  }
  // Version progression: 0 (init) -> 1 (submit) -> 2 (approve) -> 3 (publish) -> 4 (withdraw)
  return withdrawnLocally.value || sharing.value.version >= 4
})

const sharingStateLabel = computed(() => {
  if (!sharing.value) return { label: '', tone: 'neutral' as const }
  const s = sharing.value
  if (s.visibility === 'PUBLIC') {
    return { label: '已公开', tone: 'success' as const }
  }
  if (s.auditStatus === 'UNREVIEWED') {
    return { label: '私有 · 未提交审核', tone: 'neutral' as const }
  }
  if (s.auditStatus === 'PENDING') {
    return { label: '私有 · 审核中', tone: 'warning' as const }
  }
  if (s.auditStatus === 'REJECTED') {
    return { label: '私有 · 审核未通过', tone: 'danger' as const }
  }
  if (s.auditStatus === 'BLOCKED') return { label: '私有 · 已封禁分享', tone: 'danger' as const }
  if (looksWithdrawnBefore.value) {
    return { label: '撤回后 · 私有且已通过', tone: 'info' as const }
  }
  return { label: '私有 · 审核已通过', tone: 'info' as const }
})

async function loadSharing(showToastOnSuccess = false): Promise<void> {
  if (!authStore.isLoggedIn || !assetId.value) return
  const sequence = ++sharingSequence
  loadingSharing.value = true
  loadError.value = ''
  notFound.value = false
  try {
    const result = await fetchAssetSharing(assetId.value)
    if (sequence !== sharingSequence) return
    sharing.value = result
    conflictNotice.value = ''
    if (showToastOnSuccess) {
      uiStore.pushToast('已刷新当前作品的审核与可见性状态', 'neutral')
    }
  } catch (err) {
    if (sequence !== sharingSequence) return
    if (err instanceof ApiError && err.status === 404) {
      notFound.value = true
      sharing.value = null
    } else {
      loadError.value = formatApiErrorMessage(err, '暂时无法读取作品状态，请稍后重试。')
    }
  } finally {
    if (sequence === sharingSequence) loadingSharing.value = false
  }
}

onMounted(() => {
  if (authStore.isLoggedIn) {
    void loadSharing()
    if (creationStore.tasks.length === 0) {
      void creationStore.refreshTasks()
    }
  }
})

watch(
  [assetId, () => authStore.session],
  () => {
    sharingSequence++
    recipeRequest?.abort()
    recipe.value = undefined
    recipeError.value = ''
    sharing.value = null
    notFound.value = false
    loadError.value = ''
    conflictNotice.value = ''
    withdrawnLocally.value = false
    appealText.value = ''
    appealOpen.value = false
    actionLoading.value = false
    if (authStore.isLoggedIn) {
      void loadSharing()
    }
  },
  { flush: 'sync' }
)

async function loadRecipe(): Promise<void> {
  recipeRequest?.abort()
  if (!authStore.isLoggedIn || sharing.value?.assetId !== assetId.value) return
  const current = new AbortController()
  recipeRequest = current
  recipeError.value = ''
  try {
    const result = await fetchAssetRecipe(assetId.value, current.signal)
    if (!current.signal.aborted) recipe.value = result
  } catch (error) {
    if (!current.signal.aborted) recipeError.value = formatApiErrorMessage(error, '暂时无法读取创作参数。')
  }
}

watch(() => sharing.value?.assetId, () => void loadRecipe())
onScopeDispose(() => {
  sharingSequence++
  recipeRequest?.abort()
})

async function handleDownload(): Promise<void> {
  if (!assetId.value) return
  downloading.value = true
  try {
    const blob = await mediaStore.ensureLoaded(assetId.value)
    if (!blob) {
      uiStore.pushToast('图片暂时加载失败，请先点击重新加载图片。', 'danger')
      return
    }
    triggerBlobDownload(blob, `lingcanvas-${assetId.value}.png`)
    uiStore.pushToast('已开始下载 PNG 原图', 'success')
  } finally {
    downloading.value = false
  }
}

async function handleConflictOrError(err: unknown): Promise<void> {
  if (err instanceof ApiError && err.status === 409) {
    conflictNotice.value = formatApiErrorMessage(err, '作品状态已更新，请确认最新状态。')
    await loadSharing(false)
    return
  }
  uiStore.pushToast(formatApiErrorMessage(err), 'danger')
}

async function handleSubmitReview(): Promise<void> {
  if (!sharing.value) return
  conflictNotice.value = ''
  actionLoading.value = true
  try {
    sharing.value = await submitAssetForReview(sharing.value.assetId, sharing.value.version)
    uiStore.pushToast('已提交审核，审核完成前作品仍仅对你自己可见。', 'success')
  } catch (err) {
    await handleConflictOrError(err)
  } finally {
    actionLoading.value = false
  }
}

async function handleAppeal(): Promise<void> {
  const current = sharing.value
  const session = authStore.session
  if (!current?.canAppeal || !session || actionLoading.value || appealText.value.trim().length < 2) return
  actionLoading.value = true
  conflictNotice.value = ''
  try {
    const saved = await appealAssetReview(current.assetId, current.version, appealText.value.trim())
    if (authStore.session !== session || assetId.value !== current.assetId) return
    sharing.value = saved
    appealText.value = ''
    appealOpen.value = false
    uiStore.pushToast('已提交复核申请，作品保持私有。', 'success')
  } catch (err) {
    if (authStore.session === session && assetId.value === current.assetId) await handleConflictOrError(err)
  } finally {
    if (authStore.session === session && assetId.value === current.assetId) actionLoading.value = false
  }
}

async function handlePublish(): Promise<void> {
  if (!sharing.value) return
  conflictNotice.value = ''
  actionLoading.value = true
  try {
    sharing.value = await publishAsset(sharing.value.assetId, sharing.value.version)
    withdrawnLocally.value = false
    uiStore.pushToast('作品已发布，已生成新的公开分享链接。', 'success')
  } catch (err) {
    await handleConflictOrError(err)
  } finally {
    actionLoading.value = false
  }
}

async function confirmWithdraw(): Promise<void> {
  if (!sharing.value) return
  conflictNotice.value = ''
  actionLoading.value = true
  try {
    sharing.value = await withdrawAsset(sharing.value.assetId, sharing.value.version)
    withdrawnLocally.value = true
    withdrawModalOpen.value = false
    uiStore.pushToast('已撤回分享，旧链接已失效并恢复为私有。', 'warning')
  } catch (err) {
    withdrawModalOpen.value = false
    await handleConflictOrError(err)
  } finally {
    actionLoading.value = false
  }
}

async function handleCopyShareLink(): Promise<void> {
  if (!sharePageUrl.value) return
  try {
    await navigator.clipboard.writeText(sharePageUrl.value)
    uiStore.pushToast('已复制分享页链接', 'success')
  } catch {
    uiStore.pushToast(`分享链接：${sharePageUrl.value}`, 'neutral')
  }
}
</script>

<template>
  <main class="page-container">
    <div class="back-row">
      <button type="button" class="back-btn" @click="router.push('/library')">
        <PhArrowLeft :size="16" />
        <span>返回任务与作品</span>
      </button>
    </div>

    <div v-if="!authStore.isLoggedIn" class="missing-panel panel">
      <h2>登录后查看私有作品详情</h2>
      <p>私有作品仅对作者本人开放下载和分享管理。</p>
      <button
        type="button"
        class="btn btn-primary"
        @click="uiStore.openLoginModal('登录后查看你的作品详情。')"
      >
        立即登录
      </button>
    </div>

    <div v-else-if="notFound" class="missing-panel panel">
      <h2>未找到该作品</h2>
      <p>该作品不存在，或不属于当前登录账号。你可以返回任务与作品列表查看。</p>
      <RouterLink to="/library" class="btn btn-primary">返回任务与作品</RouterLink>
    </div>

    <div v-else-if="loadingSharing && !sharing" class="missing-panel panel">
      <PhSpinnerGap :size="30" class="icon-spin" />
      <p>正在读取作品与分享状态…</p>
    </div>

    <div v-else-if="loadError && !sharing" class="missing-panel panel">
      <h2>暂时无法读取作品状态</h2>
      <p>{{ loadError }}</p>
      <button type="button" class="btn btn-secondary" @click="loadSharing()">
        <PhArrowsClockwise :size="16" />
        <span>重新加载</span>
      </button>
    </div>

    <div v-else-if="sharing" class="detail-grid">
      <!-- Left: Uncropped Full Artwork Viewer -->
      <section class="viewer-panel panel" aria-label="作品大图预览">
        <div class="viewer-stage">
          <div class="viewer-img-box">
            <PrivateImage :asset-id="sharing.assetId" :alt="displayTitle" fit="contain" />
          </div>
        </div>
      </section>

      <!-- Right: Download & Sharing Management Panel (360px) -->
      <aside class="sidebar-panel panel" aria-label="作品操作与分享管理">
        <div class="side-block">
          <div class="side-head">
            <h1 class="work-title">{{ displayTitle }}</h1>
            <span class="status-badge" :class="sharingStateLabel.tone">
              <PhGlobe v-if="sharing.visibility === 'PUBLIC'" :size="13" weight="fill" />
              <PhLock v-else :size="13" weight="fill" />
              <span>{{ sharingStateLabel.label }}</span>
            </span>
          </div>

          <dl class="meta-dl">
            <div class="meta-row">
              <dt>作品编号</dt>
              <dd class="mono">{{ sharing.assetId }}</dd>
            </div>
            <div class="meta-row">
              <dt>规格</dt>
              <dd class="tabular-nums">768 × 768 · PNG</dd>
            </div>
            <div v-if="relatedTask" class="meta-row">
              <dt>生成时间</dt>
              <dd class="tabular-nums">{{ formatLocalDateTime(relatedTask.createdAt) }}</dd>
            </div>
            <div v-if="relatedTask" class="meta-row">
              <dt>消耗算力</dt>
              <dd class="tabular-nums">{{ relatedTask.costCredits }} 点</dd>
            </div>
            <div class="meta-row">
              <dt>状态版本</dt>
              <dd class="mono">v{{ sharing.version }}</dd>
            </div>
          </dl>

          <button
            type="button"
            class="btn btn-primary btn-lg btn-block"
            :disabled="downloading"
            @click="handleDownload"
          >
            <PhDownloadSimple :size="18" weight="bold" />
            <span>{{ downloading ? '准备下载…' : '下载 PNG' }}</span>
          </button>
        </div>

        <div class="side-divider" />
        <section v-if="recipe" class="side-block recipe-summary" aria-label="创作参数">
            <h2 class="section-title">创作参数</h2>
            <p>{{ recipe.recipe.prompt }}</p>
            <p>{{ fallbackModelQuote(recipe.recipe.modelId).modelName }} · {{ recipe.recipe.width }} × {{ recipe.recipe.height }}</p>
            <p>任务 {{ recipe.taskId }}<template v-if="recipe.recipe.sourceTaskId"> · 复用自 {{ recipe.recipe.sourceTaskId }}</template></p>
            <RouterLink class="btn btn-secondary btn-sm"
              :to="{ path: '/create', query: { sourceTaskId: recipe.taskId } }">使用这组参数</RouterLink>
        </section>
        <div v-else-if="recipeError" class="notice-banner warning">
          <span>{{ recipeError }}</span>
          <button type="button" class="btn btn-secondary btn-sm" @click="loadRecipe">重试</button>
        </div>
        <div v-if="recipe || recipeError" class="side-divider" />

        <!-- Sharing State Machine -->
        <div class="side-block">
          <h2 class="section-title">可见性与分享</h2>

          <div v-if="conflictNotice" class="notice-banner warning conflict-box" role="alert">
            <span>{{ conflictNotice }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="loadSharing(true)">
              重查状态
            </button>
          </div>

          <!-- 1. Private · Unreviewed -->
          <template v-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'UNREVIEWED'">
            <p class="share-desc">
              当前仅自己可见。若希望生成公开链接分享给朋友，请先提交内容审核；审核通过后仍由你决定是否发布。
            </p>
            <button
              type="button"
              class="btn btn-secondary btn-block"
              :disabled="actionLoading"
              @click="handleSubmitReview"
            >
              <PhPaperPlaneTilt :size="16" />
              <span>{{ actionLoading ? '提交中…' : '提交审核' }}</span>
            </button>
          </template>

          <!-- 2. Private · Pending -->
          <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'PENDING'">
            <p class="share-desc">
              作品正在等待运营审核，目前仍为仅自己可见状态。审核不承诺处理时长，你可以随时刷新查看结果。
            </p>
            <button
              type="button"
              class="btn btn-secondary btn-block"
              :disabled="loadingSharing"
              @click="loadSharing(true)"
            >
              <PhArrowsClockwise :size="16" :class="{ 'icon-spin': loadingSharing }" />
              <span>{{ loadingSharing ? '刷新中…' : '刷新状态' }}</span>
            </button>
          </template>

          <!-- 3. Private · Rejected -->
          <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'REJECTED'">
            <div class="notice-banner danger">
              <span>{{ sharing.publicReason || '该作品审核未通过，暂无法公开分享。' }}</span>
            </div>
            <button v-if="sharing.canAppeal && !appealOpen" type="button" class="btn btn-secondary btn-block"
              :disabled="actionLoading" @click="appealOpen = true">申请一次复核</button>
            <form v-if="sharing.canAppeal && appealOpen" class="appeal-form" @submit.prevent="handleAppeal">
              <label for="asset-appeal">复核说明</label>
              <textarea id="asset-appeal" v-model="appealText" rows="3" minlength="2" maxlength="500" required />
              <button type="submit" class="btn btn-primary btn-block" :disabled="actionLoading || appealText.trim().length < 2">
                {{ actionLoading ? '提交中…' : '提交复核申请' }}
              </button>
            </form>
          </template>
          <template v-else-if="sharing.auditStatus === 'BLOCKED'">
            <div class="notice-banner danger">
              <span>{{ sharing.publicReason || '该作品已封禁分享，仍保存在你的私有作品中。' }}</span>
            </div>
          </template>

          <!-- 4. Private · Approved -->
          <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'APPROVED'">
            <div class="notice-banner success">
              <div class="approved-row">
                <PhCheckCircle :size="18" weight="fill" />
                <span>
                  <template v-if="looksWithdrawnBefore">
                    审核结论仍有效。此前撤回的旧链接已永久失效，重新发布将生成新的分享链接。
                  </template>
                  <template v-else>
                    审核已通过！作品目前仍为私有，点击下方按钮确认发布后，持有链接的人即可查看这张图。
                  </template>
                </span>
              </div>
            </div>
            <button
              type="button"
              class="btn btn-primary btn-block"
              :disabled="actionLoading"
              @click="handlePublish"
            >
              <PhGlobe :size="16" weight="bold" />
              <span>{{ actionLoading ? '发布中…' : looksWithdrawnBefore ? '重新发布' : '发布作品' }}</span>
            </button>
          </template>

          <!-- 5. Public -->
          <template v-else>
            <p class="share-desc">
              作品已公开。复制的是完整分享页地址，朋友在聊天窗口打开时可以直接看图并登录收藏。
            </p>
            <div class="share-link-box">
              <div class="share-link-text mono">{{ sharePageUrl }}</div>
            </div>
            <div class="share-actions">
              <button type="button" class="btn btn-primary btn-block" @click="handleCopyShareLink">
                <PhCopy :size="16" weight="bold" />
                <span>复制分享链接</span>
              </button>
              <RouterLink
                v-if="shareToken"
                :to="`/s/${shareToken}`"
                class="btn btn-secondary btn-block"
              >
                <PhArrowSquareOut :size="16" />
                <span>打开公开分享页预览</span>
              </RouterLink>
              <button
                type="button"
                class="btn btn-danger-outline btn-block"
                :disabled="actionLoading"
                @click="withdrawModalOpen = true"
              >
                撤回分享
              </button>
            </div>
          </template>
          <CommunityConsent :asset-id="sharing.assetId" :share-version="sharing.version"
            :published="sharing.visibility === 'PUBLIC'" :recipe="recipe?.recipe" />
        </div>
      </aside>
    </div>

    <ConfirmModal
      :open="withdrawModalOpen"
      title="确认撤回公开分享？"
      message="撤回后作品将立刻恢复为私有，原分享链接即刻失效，其他用户收藏列表也会隐藏该作品。请注意：此前已被他人下载或保存的本地副本无法收回。"
      confirm-label="确认撤回"
      cancel-label="保持公开"
      danger
      :loading="actionLoading"
      @confirm="confirmWithdraw"
      @cancel="withdrawModalOpen = false"
    />
  </main>
</template>

<style scoped>
.appeal-form { display: grid; gap: 0.5rem; margin-top: 0.75rem; }
.appeal-form textarea { font: inherit; border: 1px solid var(--border-strong); border-radius: var(--radius-sm); padding: 0.5rem; resize: vertical; }
.recipe-summary { padding-block: 12px; overflow-wrap: anywhere; }
.recipe-summary p { white-space: pre-wrap; }
.back-row {
  margin-bottom: var(--space-4);
}

.back-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 2px;
  border: none;
  background: transparent;
  font-size: 14px;
  color: var(--text-secondary);
}

.back-btn:hover {
  color: var(--text-primary);
}

.missing-panel {
  padding: 56px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.missing-panel h2 {
  margin: 0;
  font-size: 18px;
}

.missing-panel p {
  margin: 0 0 8px;
  font-size: 14px;
  color: var(--text-secondary);
}

.detail-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 360px;
  gap: var(--space-6);
  align-items: start;
}

.viewer-panel {
  padding: var(--space-5);
}

.viewer-stage {
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  padding: var(--space-4);
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 400px;
}

.viewer-img-box {
  width: 100%;
  max-width: min(560px, 60vh);
  aspect-ratio: 1 / 1;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  overflow: hidden;
  background: var(--bg-surface);
}

.sidebar-panel {
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.side-block {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.side-head {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
}

.work-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  word-break: break-all;
}

.meta-dl {
  margin: 0;
  border-top: 1px solid var(--border-subtle);
}

.meta-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 13px;
}

.meta-row dt {
  color: var(--text-muted);
  flex-shrink: 0;
}

.meta-row dd {
  margin: 0;
  color: var(--text-primary);
  text-align: right;
  word-break: break-all;
}

.side-divider {
  height: 1px;
  background: var(--border-subtle);
}

.share-desc {
  margin: 0;
  font-size: 14px;
  color: var(--text-secondary);
  line-height: 1.6;
}

.approved-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.conflict-box {
  align-items: center;
}

.share-link-box {
  padding: 10px 12px;
  border-radius: var(--radius-md);
  background: var(--bg-subtle);
  border: 1px solid var(--border-subtle);
}

.share-link-text {
  font-size: 12px;
  color: var(--text-primary);
  word-break: break-all;
}

.share-actions {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

@media (max-width: 768px) {
  .detail-grid {
    grid-template-columns: 1fr;
  }

  .viewer-panel,
  .sidebar-panel {
    padding: var(--space-4);
  }

  .viewer-stage {
    min-height: 300px;
    padding: var(--space-3);
  }
}
</style>
