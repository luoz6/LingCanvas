<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhClockCountdown,
  PhImageSquare,
  PhSpinnerGap,
  PhWarningCircle,
  PhXCircle
} from '@phosphor-icons/vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { listOwnedAssets } from '@/api/creation'
import { ApiError } from '@/api/http'
import { listBatches } from '@/api/templates'
import { useAuthStore } from '@/stores/auth'
import { useCreationStore } from '@/stores/creation'
import { useUiStore } from '@/stores/ui'
import type { ApiTaskView } from '@/types/api'
import type { BatchSummary, CreationAsset } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'
import { formatLocalDateTime, formatWorkDisplayName } from '@/utils/format'

const authStore = useAuthStore()
const creationStore = useCreationStore()
const uiStore = useUiStore()
const router = useRouter()
const route = useRoute()

const props = defineProps<{ worksOnly?: boolean; picking?: boolean }>()
type LibraryTab = 'tasks' | 'works' | 'batches'
const activeTab = computed<LibraryTab>(() =>
  props.worksOnly ? 'works' : route.query.tab === 'works' || route.query.tab === 'batches' ? route.query.tab : 'tasks'
)
const cancellingId = ref<string | null>(null)

const visibleTasks = computed(() => creationStore.tasks)
const assets = ref<CreationAsset[]>([])
const batches = ref<BatchSummary[]>([])
const cursor = ref<string | null>(null)
const pageLoading = ref(false)
const pageError = ref('')
const invalidCursor = ref(false)
let pageRequest: AbortController | undefined
const batchLabels: Record<string, string> = {
  QUEUED: '排队中', RUNNING: '生成中', VERIFYING: '核对中', SUCCEEDED: '已完成',
  PARTIAL: '部分成功', FAILED: '失败', CANCELLED: '已取消'
}

function chooseTab(tab: LibraryTab): void {
  void router.replace({ query: { ...route.query, tab: tab === 'tasks' ? undefined : tab } })
}

async function loadPage(reset = false): Promise<void> {
  const tab = activeTab.value
  if (!authStore.isLoggedIn || tab === 'tasks' || (pageLoading.value && !reset)) return
  if (reset) {
    pageRequest?.abort()
    cursor.value = null
    assets.value = []
    batches.value = []
  }
  const current = new AbortController()
  pageRequest = current
  pageLoading.value = true
  pageError.value = ''
  invalidCursor.value = false
  try {
    if (tab === 'works') {
      const page = await listOwnedAssets(cursor.value, current.signal)
      if (current.signal.aborted) return
      assets.value.push(...page.items)
      cursor.value = page.nextCursor
    } else {
      const page = await listBatches(cursor.value, current.signal)
      if (current.signal.aborted) return
      batches.value.push(...page.items)
      cursor.value = page.nextCursor
    }
  } catch (error) {
    if (!current.signal.aborted) {
      invalidCursor.value = error instanceof ApiError && error.code === 'INVALID_CURSOR'
      pageError.value = invalidCursor.value
        ? '分页已失效，请刷新列表。'
        : formatApiErrorMessage(error, '暂时无法加载列表，请重试。')
    }
  } finally {
    if (!current.signal.aborted) pageLoading.value = false
  }
}

watch([activeTab, () => authStore.session], () => {
  pageRequest?.abort()
  pageLoading.value = false
  pageError.value = ''
  cursor.value = null
  assets.value = []
  batches.value = []
  void loadPage()
}, { immediate: true, flush: 'sync' })
onScopeDispose(() => pageRequest?.abort())

onMounted(() => {
  if (!props.worksOnly && authStore.isLoggedIn) {
    void creationStore.refreshTasks()
  }
})

watch(
  () => authStore.isLoggedIn,
  (loggedIn) => {
    if (!props.worksOnly && loggedIn) {
      void creationStore.refreshTasks()
    }
  }
)

function statusMeta(status: ApiTaskView['status']): {
  label: string
  tone: 'neutral' | 'info' | 'success' | 'warning' | 'danger'
} {
  switch (status) {
    case 'QUEUED':
      return { label: '排队中', tone: 'warning' }
    case 'SUBMITTING':
      return { label: '提交中', tone: 'info' }
    case 'RUNNING':
      return { label: '生成中', tone: 'info' }
    case 'DELIVERING':
      return { label: '保存中', tone: 'info' }
    case 'UNKNOWN':
      return { label: '核对中', tone: 'warning' }
    case 'SUCCEEDED':
      return { label: '已完成', tone: 'success' }
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral' }
    case 'FAILED':
      return { label: '已失败', tone: 'danger' }
  }
}

async function handleCancel(task: ApiTaskView): Promise<void> {
  cancellingId.value = task.taskId
  try {
    const res = await creationStore.cancelQueuedTask(task.taskId)
    uiStore.pushToast(res.message, res.ok ? 'success' : 'warning')
  } finally {
    cancellingId.value = null
  }
}

function openTaskProgress(task: ApiTaskView): void {
  creationStore.activeTaskId = task.taskId
  router.push({ path: '/create', query: { task: task.taskId } })
}

function openWorkDetail(task: ApiTaskView): void {
  const assetId = task.assets[0]?.assetId
  if (!assetId) return
  router.push({
    path: `/works/${assetId}`,
    query: { fromTask: task.taskId }
  })
}
</script>

<template>
  <component :is="worksOnly ? 'section' : 'main'" :class="{ 'page-container': !worksOnly }">
    <div v-if="!worksOnly" class="page-header library-header">
      <div>
        <h1 class="page-title">任务中心</h1>
        <p class="page-subtitle">
          跟踪单图与批量任务，查看结算和交付结果。
        </p>
      </div>
      <div class="header-actions">
        <button
          v-if="authStore.isLoggedIn"
          type="button"
          class="btn btn-secondary"
          :disabled="activeTab === 'tasks' ? creationStore.tasksLoading : pageLoading"
          @click="activeTab === 'tasks' ? creationStore.refreshTasks() : loadPage(true)"
        >
          <PhArrowsClockwise :size="15" :class="{ 'icon-spin': creationStore.tasksLoading }" />
          <span>刷新</span>
        </button>
        <RouterLink to="/create" class="btn btn-primary">
          新建创作
          <PhArrowRight :size="15" />
        </RouterLink>
      </div>
    </div>

    <div v-if="!authStore.isLoggedIn" class="empty-panel panel">
      <PhImageSquare :size="40" weight="duotone" class="empty-icon" />
      <h2>{{ picking ? '登录后选择作品' : worksOnly ? '登录后查看你的作品' : '登录后查看你的任务与作品' }}</h2>
      <p>{{ worksOnly ? '生成的图片会自动保存在这里，默认仅自己可见。' : '你的私有作品和最近 50 条创作任务仅对你本人可见。' }}</p>
      <button
        type="button"
        class="btn btn-primary"
        @click="uiStore.openLoginModal('登录后查看你的任务记录与私有作品。')"
      >
        立即登录
      </button>
    </div>

    <template v-else>
      <div v-if="activeTab === 'tasks' && creationStore.tasksError" class="notice-banner danger error-bar" role="alert">
        <span>{{ creationStore.tasksError }}</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="creationStore.refreshTasks()">
          重试
        </button>
      </div>

      <div v-if="!worksOnly" class="tabs-bar" role="tablist">
        <button
          type="button"
          role="tab"
          :aria-selected="activeTab === 'tasks'"
          class="tab-btn"
          :class="{ active: activeTab === 'tasks' }"
          @click="chooseTab('tasks')"
        >
          <span>最近任务</span>
          <span class="tab-count tabular-nums">{{ visibleTasks.length }}</span>
        </button>
        <button
          type="button"
          role="tab"
          :aria-selected="activeTab === 'works'"
          class="tab-btn"
          :class="{ active: activeTab === 'works' }"
          @click="chooseTab('works')"
        >
          <span>已出图</span>
        </button>
        <button type="button" role="tab" class="tab-btn" :aria-selected="activeTab === 'batches'"
          :class="{ active: activeTab === 'batches' }" @click="chooseTab('batches')">创作批次</button>
      </div>

      <!-- Tab 1: Recent Tasks -->
      <section v-if="activeTab === 'tasks'" aria-label="最近任务列表">
        <div v-if="creationStore.tasksLoading && visibleTasks.length === 0" class="empty-panel panel">
          <PhSpinnerGap :size="32" class="empty-icon icon-spin" />
          <p>正在加载最近创作任务…</p>
        </div>

        <div v-else-if="visibleTasks.length === 0" class="empty-panel panel">
          <PhClockCountdown :size="38" weight="duotone" class="empty-icon" />
          <h2>还没有创作任务</h2>
          <p>前往创作工作台写下画面描述，提交后任务会实时记录在这里。</p>
          <RouterLink to="/create" class="btn btn-primary">去创作工作台</RouterLink>
        </div>

        <div v-else class="task-list panel">
          <article v-for="task in visibleTasks" :key="task.taskId" class="task-row">
            <div class="task-thumb-box">
              <PrivateImage
                v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                :asset-id="task.assets[0].assetId"
                :alt="formatWorkDisplayName(task.createdAt)"
                fit="cover"
                compact
              />
              <div v-else class="task-thumb-placeholder">
                <PhSpinnerGap
                  v-if="
                    task.status === 'SUBMITTING' ||
                    task.status === 'RUNNING' ||
                    task.status === 'DELIVERING'
                  "
                  :size="24"
                  class="icon-spin"
                />
                <PhClockCountdown v-else-if="task.status === 'QUEUED'" :size="24" />
                <PhWarningCircle v-else-if="task.status === 'UNKNOWN'" :size="24" />
                <PhXCircle v-else :size="24" />
              </div>
            </div>

            <div class="task-info">
              <div class="task-title-line">
                <strong class="task-name">{{ formatWorkDisplayName(task.createdAt) }}</strong>
                <span class="status-badge" :class="statusMeta(task.status).tone">
                  {{ statusMeta(task.status).label }}
                </span>
              </div>
              <div class="task-meta-line">
                <span class="tabular-nums">{{ formatLocalDateTime(task.createdAt) }}</span>
                <span aria-hidden="true">·</span>
                <span class="tabular-nums">
                  <template v-if="task.status === 'SUCCEEDED'">消费 {{ task.costCredits }} 点</template>
                  <template v-else-if="task.status === 'FAILED' || task.status === 'CANCELLED'">
                    已返还 {{ task.costCredits }} 点
                  </template>
                  <template v-else>已冻结 {{ task.costCredits }} 点</template>
                </span>
                <span aria-hidden="true">·</span>
                <span class="mono">{{ task.taskId }}</span>
              </div>
            </div>

            <div class="task-actions">
              <button
                v-if="task.status === 'QUEUED'"
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="cancellingId === task.taskId"
                @click="handleCancel(task)"
              >
                {{ cancellingId === task.taskId ? '取消中…' : '取消排队' }}
              </button>

              <button
                v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                type="button"
                class="btn btn-primary btn-sm"
                @click="openWorkDetail(task)"
              >
                查看作品
              </button>

              <button
                v-else-if="task.status !== 'FAILED' && task.status !== 'CANCELLED'"
                type="button"
                class="btn btn-secondary btn-sm"
                @click="openTaskProgress(task)"
              >
                查看进度
              </button>

              <button
                v-else
                type="button"
                class="btn btn-ghost btn-sm"
                @click="router.push('/create')"
              >
                返回创作
              </button>
            </div>
          </article>
        </div>
      </section>

      <section v-else-if="activeTab === 'works'" aria-label="已出图作品">
        <div v-if="assets.length === 0 && !pageLoading && !pageError" class="empty-panel panel">
          <PhImageSquare :size="38" weight="duotone" class="empty-icon" />
          <h2>{{ picking ? '还没有可以发布的作品' : '暂无已出图作品' }}</h2>
          <p v-if="picking">先在创作工作台生成一张图片，再回到这里发布。</p>
          <RouterLink to="/create" class="btn btn-primary">开始第一张创作</RouterLink>
        </div>

        <div v-if="assets.length" class="works-grid">
          <RouterLink
            v-for="asset in assets"
            :key="asset.assetId"
            class="work-card panel"
            :to="{ name: 'work-detail', params: { assetId: asset.assetId }, query: { fromTask: asset.taskId, publish: picking ? '1' : undefined } }"
          >
            <div class="work-square">
              <PrivateImage
                :asset-id="asset.assetId"
                :alt="formatWorkDisplayName(asset.createdAt)"
                fit="cover"
                compact
              />
            </div>
            <div class="work-card-foot">
              <div class="work-card-name">{{ formatWorkDisplayName(asset.createdAt) }}</div>
            </div>
          </RouterLink>
        </div>
      </section>
      <section v-else aria-label="创作批次">
        <div v-if="!batches.length && !pageLoading && !pageError" class="empty-panel panel">
          <h2>暂无创作批次</h2>
          <RouterLink to="/templates" class="btn btn-primary">选择创作模板</RouterLink>
        </div>
        <div v-if="batches.length" class="task-list panel">
          <RouterLink v-for="batch in batches" :key="batch.batchId"
            :to="{ name: 'batch-detail', params: { batchId: batch.batchId } }" class="task-row">
            <div class="task-info">
              <strong>批次 {{ batch.batchId }}</strong>
              <div class="task-meta-line">
                <span>{{ formatLocalDateTime(batch.createdAt) }}</span>
                <span>{{ batch.total - batch.pending }} / {{ batch.total }} 张处理完成</span>
              </div>
            </div>
            <span class="status-badge neutral">{{ batchLabels[batch.status] }}</span>
          </RouterLink>
        </div>
      </section>
      <template v-if="activeTab !== 'tasks'">
        <p v-if="pageError" class="notice-banner danger" role="alert">{{ pageError }}</p>
        <p v-if="pageLoading" role="status">正在加载…</p>
        <button v-else-if="cursor || pageError" type="button" class="btn btn-secondary page-more"
          @click="loadPage(invalidCursor)">{{ invalidCursor ? '重新加载列表' : pageError ? '重试' : '加载更多' }}</button>
      </template>
    </template>
  </component>
</template>

<style scoped>
.library-header {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.error-bar {
  margin-bottom: var(--space-4);
  align-items: center;
}

.empty-panel {
  padding: 56px 24px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.empty-icon {
  color: var(--text-muted);
}

.empty-panel h2 {
  margin: 4px 0 0;
  font-size: 18px;
  font-weight: 600;
}

.empty-panel p {
  margin: 0 0 8px;
  font-size: 14px;
  color: var(--text-secondary);
}

.tabs-bar {
  display: flex;
  gap: 8px;
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: var(--space-5);
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 12px 16px;
  border: none;
  border-bottom: 2px solid transparent;
  background: transparent;
  font-size: 14px;
  font-weight: 500;
  color: var(--text-secondary);
  margin-bottom: -1px;
}

.tab-btn.active {
  color: var(--brand-primary);
  border-bottom-color: var(--brand-primary);
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--bg-muted);
  font-size: 11px;
  color: var(--text-secondary);
}

.task-list {
  overflow: hidden;
}

.task-row {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  padding: 16px 20px;
  border-bottom: 1px solid var(--border-subtle);
}

.task-row:last-child {
  border-bottom: none;
}

.task-thumb-box {
  width: 68px;
  height: 68px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  overflow: hidden;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
}

.task-thumb-placeholder {
  color: var(--text-muted);
}

.task-info {
  flex: 1;
  min-width: 0;
}

.task-title-line {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.task-name {
  font-size: 15px;
  font-weight: 600;
}

.task-meta-line {
  margin-top: 6px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 13px;
  color: var(--text-muted);
}

.task-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.works-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--space-5);
}

.work-card {
  overflow: hidden;
  cursor: pointer;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.work-card:hover {
  border-color: var(--border-strong);
  box-shadow: var(--shadow-card-hover);
}

.work-square {
  aspect-ratio: 1 / 1;
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-subtle);
  overflow: hidden;
}

.work-card-foot {
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.work-card-name {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

.page-more { margin-top: var(--space-4); }

@media (max-width: 1024px) {
  .works-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 768px) {
  .task-row {
    flex-wrap: wrap;
    padding: 14px 16px;
  }

  .task-actions {
    width: 100%;
    justify-content: flex-end;
  }

  .works-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--space-3);
  }
}
</style>
