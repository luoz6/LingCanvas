<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowLeft,
  PhArrowSquareOut,
  PhArrowsClockwise,
  PhCheck,
  PhCaretDown,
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
import ShareOption from '@/components/ShareOption.vue'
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
const picking = computed(() => route.query.publish === '1')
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

const published = computed(() => sharing.value?.visibility === 'PUBLIC')
const direct = computed(() => sharing.value?.directPublish === true)
const editingPost = ref(false)
const publishSteps = ['图片审核', '开启分享', '社区投稿']
const stepIndex = computed(() => published.value ? 2 : sharing.value?.auditStatus === 'APPROVED' ? 1 : 0)
const reviewLabels = {
  UNREVIEWED: '仅自己可见', PENDING: '图片审核中', APPROVED: '图片已通过',
  REJECTED: '图片未通过', BLOCKED: '已限制分享'
}

async function loadSharing(): Promise<void> {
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
    withdrawModalOpen.value = false
    appealText.value = ''
    appealOpen.value = false
    actionLoading.value = false
    editingPost.value = false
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

async function updateSharing(action: 'review' | 'appeal' | 'publish' | 'withdraw'): Promise<void> {
  const current = sharing.value
  if (!current || !authStore.isLoggedIn || actionLoading.value || loadingSharing.value) return
  if (action === 'appeal' && (!current.canAppeal || appealText.value.trim().length < 2)) return
  const sequence = ++sharingSequence
  actionLoading.value = true
  conflictNotice.value = ''
  loadError.value = ''
  try {
    const update = {
      review: submitAssetForReview,
      appeal: (id: string, version: number) => appealAssetReview(id, version, appealText.value.trim()),
      publish: publishAsset,
      withdraw: withdrawAsset
    }[action]
    const result = await update(current.assetId, current.version)
    if (sequence !== sharingSequence) return
    sharing.value = result
    withdrawnLocally.value = action === 'withdraw'
    appealText.value = ''
    appealOpen.value = false
  } catch (err) {
    if (sequence !== sharingSequence) return
    if (err instanceof ApiError && err.status === 409) {
      actionLoading.value = false
      withdrawModalOpen.value = false
      const notice = formatApiErrorMessage(err, '作品状态已更新，请确认最新状态。')
      await loadSharing()
      if (sharingSequence === sequence + 1) conflictNotice.value = notice
    } else {
      loadError.value = formatApiErrorMessage(err)
    }
  } finally {
    if (sequence === sharingSequence) {
      withdrawModalOpen.value = false
      actionLoading.value = false
    }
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
  <main class="work-detail-page">
    <div v-if="!authStore.isLoggedIn || notFound || (loadingSharing && !sharing) || (loadError && !sharing)" class="page-container">
      <div class="back-row">
        <button type="button" class="back-btn" @click="router.push(picking ? '/space?publish=1' : '/library')">
          <PhArrowLeft :size="16" />
          <span>{{ picking ? '重新选择作品' : '返回任务中心' }}</span>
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
        <p>该作品不存在，或不属于当前登录账号。你可以返回任务中心列表查看。</p>
        <RouterLink to="/library" class="btn btn-primary">返回任务中心</RouterLink>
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
    </div>

    <div v-else-if="sharing" class="work-shell">
      <!-- Pure White Top Action Bar (Proposal 1 Screen 07) -->
      <header class="work-topbar">
        <div class="topbar-left">
          <button type="button" class="back-btn" @click="router.push(picking ? '/space?publish=1' : '/library')">
            <PhArrowLeft :size="15" />
            <span>{{ picking ? '重新选择作品' : '返回任务中心' }}</span>
          </button>
          <span class="crumb-sep" aria-hidden="true">/</span>
          <span class="topbar-title">作品详情 · {{ displayTitle }}</span>
        </div>

        <div class="topbar-actions">
          <RouterLink
            v-if="recipe"
            class="btn btn-secondary btn-sm"
            :to="{ path: '/create', query: { sourceTaskId: recipe.taskId } }"
          >
            复用同款参数
          </RouterLink>
          <button
            type="button"
            class="btn btn-primary btn-sm download"
            :aria-label="downloading ? '准备中…' : '下载原图'"
            :disabled="downloading"
            @click="handleDownload"
          >
            <PhDownloadSimple :size="15" weight="bold" />
            <span>{{ downloading ? '准备中…' : '下载原图 PNG' }}</span>
          </button>
        </div>
      </header>

      <div class="detail-grid">
        <!-- Left: Light Micro-Dot Full Artwork Viewer -->
        <section class="viewer-panel studio-dot-canvas" aria-label="作品大图预览">
          <div class="viewer-stage">
            <div class="viewer-img-box">
              <PrivateImage :asset-id="sharing.assetId" :alt="displayTitle" fit="contain" />
            </div>
            <div class="viewer-spec-pill tabular-nums">
              <span class="spec-tag-active">100% 原图</span>
              <span class="spec-tag-dim">
                <template v-if="recipe">{{ recipe.recipe.width }} × {{ recipe.recipe.height }} PNG</template>
                <template v-else>PNG 原图</template>
              </span>
            </div>
          </div>
        </section>

        <!-- Right: Pure White Publishing, Sharing & Metadata Rail -->
        <aside class="sidebar-panel" aria-label="作品操作与分享管理">
          <div class="side-head">
            <div class="side-title-group">
              <h1 class="work-title">{{ displayTitle }}</h1>
              <p v-if="relatedTask" class="work-sub tabular-nums">
                生成于 {{ formatLocalDateTime(relatedTask.createdAt) }} · 消耗 {{ relatedTask.costCredits }} 点
              </p>
            </div>
            <span
              v-if="!published"
              class="status-badge"
              :class="direct ? 'neutral' : sharing.auditStatus === 'PENDING' ? 'warning' : sharing.auditStatus === 'APPROVED' ? 'success' : 'neutral'"
            >
              <PhLock :size="12" />{{ direct ? '仅自己可见' : reviewLabels[sharing.auditStatus] }}
            </span>
          </div>

          <section class="side-block publish-panel" aria-label="分享与社区发布" aria-live="polite">
            <ol v-if="!direct && !['REJECTED','BLOCKED'].includes(sharing.auditStatus)" class="steps" aria-label="发布流程">
              <li
                v-for="(label, i) in publishSteps"
                :key="label"
                :class="{ done: i < stepIndex }"
                :aria-current="i === stepIndex ? 'step' : undefined"
              >
                <span>
                  <PhCheck v-if="i < stepIndex" weight="bold" :size="12" />
                  <template v-else>{{ i + 1 }}</template>
                </span>
                {{ label }}
              </li>
            </ol>

            <h2 class="section-title">{{ editingPost ? '发布到灵感社区' : '分享与发布' }}</h2>

            <p v-if="loadError" class="notice-banner danger" role="alert">{{ loadError }}</p>
            <div v-if="conflictNotice" class="notice-banner warning conflict-box" role="alert">
              <span>{{ conflictNotice }}</span>
              <button type="button" class="btn btn-secondary btn-sm" @click="loadSharing()">
                重查状态
              </button>
            </div>

            <CommunityConsent
              v-if="direct || published"
              :asset-id="sharing.assetId"
              :share-version="sharing.version"
              :direct="direct"
              :busy="actionLoading || loadingSharing"
              :start-editing="picking && !withdrawnLocally"
              :recipe="recipe?.recipe"
              @refresh-sharing="loadSharing()"
              @editing="editingPost = $event"
            />

            <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'UNREVIEWED'">
              <p class="share-desc">
                先提交图片审核。通过后，你可以只分享链接，也可以继续投稿，让大家在社区看到这张图。
              </p>
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="actionLoading"
                @click="updateSharing('review')"
              >
                <PhPaperPlaneTilt :size="16" />
                <span>{{ actionLoading ? '提交中…' : '提交图片审核' }}</span>
              </button>
            </template>

            <!-- 2. Private · Pending -->
            <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'PENDING'">
              <p class="share-desc">
                图片仍仅自己可见。审核结果会发到消息中心，通过后请回到这里开启分享。
              </p>
              <button
                type="button"
                class="btn btn-secondary btn-block"
                :disabled="loadingSharing"
                @click="loadSharing()"
              >
                <PhArrowsClockwise :size="16" :class="{ 'icon-spin': loadingSharing }" />
                <span>{{ loadingSharing ? '刷新中…' : '刷新审核进度' }}</span>
              </button>
            </template>

            <!-- 3. Private · Rejected -->
            <template v-else-if="sharing.visibility === 'PRIVATE' && sharing.auditStatus === 'REJECTED'">
              <div class="notice-banner danger">
                <span>{{ sharing.publicReason || '该作品审核未通过，暂无法公开分享。' }}</span>
              </div>
              <button
                v-if="sharing.canAppeal && !appealOpen"
                type="button"
                class="btn btn-secondary btn-block"
                :disabled="actionLoading"
                @click="appealOpen = true"
              >
                申请一次复核
              </button>
              <form v-if="sharing.canAppeal && appealOpen" class="appeal-form" @submit.prevent="updateSharing('appeal')">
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
              <p class="share-desc">
                <template v-if="looksWithdrawnBefore">之前的链接已失效。重新开启后会生成新链接。</template>
                目前仅自己可见。开启后，任何拿到链接的人都能查看原图。投稿到社区还需你单独确认。
              </p>
              <button
                type="button"
                class="btn btn-primary btn-block"
                :disabled="actionLoading"
                @click="updateSharing('publish')"
              >
                <PhGlobe :size="16" weight="bold" />
                <span>{{ actionLoading ? '开启中…' : looksWithdrawnBefore ? '重新开启链接分享' : '开启链接分享' }}</span>
              </button>
            </template>

            <ShareOption v-if="!editingPost && (direct || published)">
              <template #title>链接分享{{ published ? '已开启' : '' }}</template>
              <template #description>{{ published ? '持有链接的人可查看无水印原图' : '仅获得链接的人可查看' }}</template>
              <button
                v-if="published"
                type="button"
                class="btn btn-secondary btn-sm"
                aria-label="复制分享链接"
                :disabled="!shareToken || actionLoading"
                @click="handleCopyShareLink"
              >
                复制链接
              </button>
              <button
                v-else
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="actionLoading || loadingSharing"
                @click="updateSharing('publish')"
              >
                {{ actionLoading ? '生成中…' : '生成链接' }}
              </button>
            </ShareOption>

            <div v-if="published && !editingPost" class="share-actions">
              <RouterLink v-if="shareToken" :to="'/s/' + shareToken" class="btn btn-ghost btn-sm">
                预览分享页 <PhArrowSquareOut :size="14" />
              </RouterLink>
              <button
                type="button"
                class="btn btn-ghost btn-sm withdraw"
                :disabled="actionLoading"
                @click="withdrawModalOpen = true"
              >
                撤回全部分享
              </button>
            </div>
          </section>

          <details class="work-info">
            <summary>作品信息与创作参数<PhCaretDown :size="16" /></summary>
            <dl class="meta-dl">
              <div class="meta-row">
                <dt>作品编号</dt>
                <dd class="mono">{{ sharing.assetId }}</dd>
              </div>
              <div class="meta-row">
                <dt>规格</dt>
                <dd class="tabular-nums">
                  <template v-if="recipe">{{ recipe.recipe.width }} × {{ recipe.recipe.height }} · </template>PNG
                </dd>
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
            <section v-if="recipe" class="side-block recipe-summary" aria-label="创作参数">
              <p class="recipe-prompt">{{ recipe.recipe.prompt }}</p>
              <p class="recipe-meta">{{ fallbackModelQuote(recipe.recipe.modelId).modelName }} · {{ recipe.recipe.width }} × {{ recipe.recipe.height }}</p>
              <p class="recipe-meta">
                任务 {{ recipe.taskId }}<template v-if="recipe.recipe.sourceTaskId"> · 复用自 {{ recipe.recipe.sourceTaskId }}</template>
              </p>
              <RouterLink
                class="btn btn-secondary btn-sm"
                :to="{ path: '/create', query: { sourceTaskId: recipe.taskId } }"
              >
                使用这组参数
              </RouterLink>
            </section>
            <div v-else-if="recipeError" class="notice-banner warning">
              <span>{{ recipeError }}</span>
              <button type="button" class="btn btn-secondary btn-sm" @click="loadRecipe">重试</button>
            </div>
          </details>
        </aside>
      </div>
    </div>

    <ConfirmModal
      :open="withdrawModalOpen"
      title="确认撤回公开分享？"
      message="作品将恢复为仅自己可见，链接立即失效。社区投稿和同款授权将一并撤回，其他人的收藏中也会隐藏这张图。已下载的副本无法收回。"
      confirm-label="确认撤回"
      cancel-label="保持公开"
      danger
      :loading="actionLoading"
      @confirm="updateSharing('withdraw')"
      @cancel="withdrawModalOpen = false"
    />
  </main>
</template>

<style scoped>
.work-detail-page {
  min-width: 0;
  overflow-x: clip;
}

.back-row {
  margin-bottom: var(--space-4);
}

.back-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 2px;
  border: none;
  background: transparent;
  font-size: 13.5px;
  font-weight: 550;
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

/* Proposal 1 Screen 07 Split Shell */
.work-shell {
  display: flex;
  flex-direction: column;
  min-height: calc(100dvh - var(--nav-height) - var(--preview-banner-h, 0px));
}

.work-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 12px 24px;
  background: var(--bg-surface);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}

.topbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.crumb-sep {
  color: var(--border-strong);
}

.topbar-title {
  font-size: 14.5px;
  font-weight: 650;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.detail-grid {
  flex: 1;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 392px;
  align-items: stretch;
}

/* Left Light Dot Canvas */
.viewer-panel {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px 28px;
  min-width: 0;
}

.viewer-stage {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 20px;
  width: 100%;
  max-width: 520px;
}

.viewer-img-box {
  width: 100%;
  aspect-ratio: 1 / 1;
  border-radius: 16px;
  border: 1px solid rgba(24, 24, 27, 0.08);
  box-shadow: 0 22px 48px rgba(24, 24, 27, 0.13), 0 2px 6px rgba(24, 24, 27, 0.05);
  overflow: hidden;
  background: var(--bg-surface);
}

.viewer-spec-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 5px;
  border-radius: 11px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: 0 4px 12px rgba(24, 24, 27, 0.06);
  font-size: 12px;
}

.spec-tag-active {
  padding: 4px 10px;
  border-radius: 7px;
  background: var(--bg-subtle);
  color: var(--text-primary);
  font-weight: 650;
}

.spec-tag-dim {
  padding: 4px 10px;
  color: var(--text-secondary);
  font-weight: 550;
}

/* Right White Publishing Rail */
.sidebar-panel {
  container-type: inline-size;
  background: var(--bg-surface);
  box-shadow: inset 1px 0 0 var(--border-default);
  min-width: 0;
  padding: 22px 24px 28px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.side-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.side-title-group {
  min-width: 0;
  display: grid;
  gap: 4px;
}

.work-title {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--text-primary);
  word-break: break-word;
}

.work-sub {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
}

.side-block {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.publish-panel {
  padding-top: 2px;
  gap: 16px;
}

.section-title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--text-primary);
}

/* Light 3-Step Flow Pill Bar */
.steps {
  margin: 0;
  padding: 10px 12px;
  border-radius: 11px;
  background: var(--bg-sidebar);
  border: 1px solid var(--border-subtle);
  list-style: none;
  display: flex;
  align-items: center;
  color: var(--text-muted);
  font-size: 12px;
}

.steps li {
  display: flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}

.steps li + li {
  flex: 1;
}

.steps li + li::before {
  content: '';
  height: 1px;
  flex: 1;
  margin-left: 5px;
  background: var(--border-default);
}

.steps span {
  display: grid;
  place-items: center;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--bg-subtle);
  font-weight: 650;
  font-size: 11px;
}

.steps [aria-current] {
  color: var(--text-primary);
  font-weight: 650;
}

.steps [aria-current] span {
  background: var(--brand-primary);
  color: var(--brand-on-primary);
}

.steps .done {
  color: var(--tone-success-text);
  font-weight: 600;
}

.steps .done span {
  background: var(--tone-success-bg);
  color: var(--tone-success-text);
}

.share-desc {
  margin: 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.6;
}

.conflict-box {
  align-items: center;
}

.appeal-form {
  display: grid;
  gap: 8px;
  margin-top: 8px;
}

.appeal-form label {
  font-size: 13px;
  font-weight: 600;
}

.appeal-form textarea {
  font: inherit;
  font-size: 13.5px;
  background: var(--bg-surface);
  color: var(--text-primary);
  border: 1px solid var(--border-default);
  border-radius: 10px;
  padding: 9px 11px;
  resize: vertical;
}

.share-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.share-actions .btn {
  padding-inline: 8px;
  font-weight: 550;
}

.withdraw {
  margin-left: auto;
}

.withdraw:hover:not(:disabled) {
  color: var(--tone-danger-text);
  background: var(--tone-danger-bg);
}

.work-info {
  margin-top: auto;
  padding-top: 16px;
  border-top: 1px solid var(--border-subtle);
}

.work-info summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  cursor: pointer;
  font-weight: 600;
  font-size: 13.5px;
  color: var(--text-secondary);
}

.work-info summary::-webkit-details-marker {
  display: none;
}

.work-info[open] summary svg {
  transform: rotate(180deg);
}

.work-info[open] summary {
  margin-bottom: 12px;
}

.work-info summary:hover {
  color: var(--text-primary);
}

.meta-dl {
  margin: 0;
  border-top: 1px solid var(--border-subtle);
}

.meta-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 9px 0;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 12.5px;
}

.meta-row dt {
  color: var(--text-muted);
  flex-shrink: 0;
}

.meta-row dd {
  margin: 0;
  color: var(--text-primary);
  font-weight: 550;
  text-align: right;
  word-break: break-all;
}

.recipe-summary {
  padding-block: 12px;
  overflow-wrap: anywhere;
  gap: 8px;
}

.recipe-prompt {
  margin: 0;
  font-size: 13px;
  color: var(--text-primary);
  line-height: 1.6;
  white-space: pre-wrap;
}

.recipe-meta {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
}

@media (max-width: 960px) {
  .detail-grid {
    grid-template-columns: 1fr;
  }

  .viewer-panel {
    padding: 20px 16px;
  }

  .viewer-stage {
    max-width: 360px;
  }

  .sidebar-panel {
    box-shadow: none;
    border-top: 1px solid var(--border-default);
    padding: 20px 16px calc(var(--mobile-tab-height) + 24px);
  }
}

@media (max-width: 640px) {
  .work-topbar {
    padding: 10px 14px;
  }
}
</style>
