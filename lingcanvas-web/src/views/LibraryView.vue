<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhClockCountdown,
  PhImageSquare,
  PhKanban,
  PhListBullets,
  PhPlus,
  PhRows,
  PhSpinnerGap,
  PhWarningCircle,
  PhX,
  PhXCircle
} from '@phosphor-icons/vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { listOwnedAssets } from '@/api/creation'
import { ApiError } from '@/api/http'
import { listBatches } from '@/api/templates'
import { useAuthStore } from '@/stores/auth'
import { isTerminalTaskStatus, useCreationStore } from '@/stores/creation'
import { useUiStore } from '@/stores/ui'
import type { ApiTaskView } from '@/types/api'
import type { BatchSummary, CreationAsset } from '@/types/templates'
import { formatApiErrorMessage } from '@/utils/errorMap'
import {
  formatBatchDisplayTitle,
  formatLocalDateTime,
  formatTaskDisplayTitle,
  formatTaskFailureReason,
  formatWorkDisplayName
} from '@/utils/format'

const authStore = useAuthStore()
const creationStore = useCreationStore()
const uiStore = useUiStore()
const router = useRouter()
const route = useRoute()

const props = defineProps<{ worksOnly?: boolean; picking?: boolean }>()
type LibraryTab = 'tasks' | 'works' | 'batches'
type TaskFilter = 'all' | 'active' | 'attention' | 'delivered' | 'cancelled'
type TaskViewMode = 'list' | 'compact' | 'board'

const activeTab = computed<LibraryTab>(() =>
  props.worksOnly ? 'works' : route.query.tab === 'works' || route.query.tab === 'batches' ? route.query.tab : 'tasks'
)
const viewMode = ref<TaskViewMode>('list')
const statusFilter = ref<TaskFilter>('all')
const quickPreviewAsset = ref<{ assetId: string; title: string; taskId: string } | null>(null)
const cancellingId = ref<string | null>(null)

// P0 #5 Fix: Separate CANCELLED from FAILED ("需关注" only shows actionable FAILED items)
const visibleTasks = computed(() => creationStore.tasks)
const activeTasks = computed(() => visibleTasks.value.filter((t) => !isTerminalTaskStatus(t.status)))
const attentionTasks = computed(() => visibleTasks.value.filter((t) => t.status === 'FAILED'))
const deliveredTasks = computed(() => visibleTasks.value.filter((t) => t.status === 'SUCCEEDED'))
const cancelledTasks = computed(() => visibleTasks.value.filter((t) => t.status === 'CANCELLED'))

watch(
  () => cancelledTasks.value.length,
  (count) => {
    if (count === 0 && statusFilter.value === 'cancelled') {
      statusFilter.value = 'all'
    }
  }
)

// Failure-first ordering: FAILED -> active -> SUCCEEDED -> CANCELLED
function statusRank(status: ApiTaskView['status']): number {
  if (status === 'FAILED') return 0
  if (!isTerminalTaskStatus(status)) return 1
  if (status === 'SUCCEEDED') return 2
  return 3
}

const sortedAllTasks = computed(() =>
  [...visibleTasks.value].sort((a, b) => statusRank(a.status) - statusRank(b.status))
)

const filteredFlatTasks = computed(() => {
  if (statusFilter.value === 'active') return activeTasks.value
  if (statusFilter.value === 'attention') return attentionTasks.value
  if (statusFilter.value === 'delivered') return deliveredTasks.value
  if (statusFilter.value === 'cancelled') return cancelledTasks.value
  return sortedAllTasks.value
})

const lanes = computed(() => {
  const all = [
    { key: 'active' as const, label: '进行中', tone: 'info', items: activeTasks.value },
    { key: 'attention' as const, label: '需关注', tone: 'danger', items: attentionTasks.value },
    { key: 'delivered' as const, label: '已交付', tone: 'success', items: deliveredTasks.value }
  ]
  if (statusFilter.value === 'cancelled') {
    return [{ key: 'cancelled' as const, label: '已取消', tone: 'neutral', items: cancelledTasks.value }]
  }
  if (statusFilter.value === 'all') return all
  return all.filter((lane) => lane.key === statusFilter.value)
})

const assets = ref<CreationAsset[]>([])
const batches = ref<BatchSummary[]>([])
const sidebarBatches = ref<BatchSummary[]>([])
const cursor = ref<string | null>(null)
const pageLoading = ref(false)
const pageError = ref('')
const invalidCursor = ref(false)
let pageRequest: AbortController | undefined
let sidebarRequest: AbortController | undefined

const batchLabels: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '生成中',
  VERIFYING: '核对中',
  SUCCEEDED: '已完成',
  PARTIAL: '部分成功',
  FAILED: '失败',
  CANCELLED: '已取消'
}

function chooseTab(tab: LibraryTab): void {
  void router.replace({ query: { ...route.query, tab: tab === 'tasks' ? undefined : tab } })
}

async function loadSidebarBatches(): Promise<void> {
  if (props.worksOnly || !authStore.isLoggedIn) {
    sidebarBatches.value = []
    return
  }
  sidebarRequest?.abort()
  const current = new AbortController()
  sidebarRequest = current
  try {
    const page = await listBatches(null, current.signal)
    if (!current.signal.aborted) {
      sidebarBatches.value = page.items.slice(0, 6)
    }
  } catch {
    // Non-blocking sidebar enhancement.
  }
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

watch(
  [activeTab, () => authStore.session],
  () => {
    pageRequest?.abort()
    pageLoading.value = false
    pageError.value = ''
    cursor.value = null
    assets.value = []
    batches.value = []
    void loadPage()
    void loadSidebarBatches()
  },
  { immediate: true, flush: 'sync' }
)
onScopeDispose(() => {
  pageRequest?.abort()
  sidebarRequest?.abort()
})

function onWindowKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape' && quickPreviewAsset.value) {
    quickPreviewAsset.value = null
  }
}

onMounted(() => {
  window.addEventListener('keydown', onWindowKeydown)
  if (!props.worksOnly && authStore.isLoggedIn) {
    void creationStore.refreshTasks()
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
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
      return { label: '已交付', tone: 'success' }
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral' }
    case 'FAILED':
      return { label: '已返还', tone: 'danger' }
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
  if (task.batchId) {
    void router.push(`/batches/${encodeURIComponent(task.batchId)}`)
    return
  }
  creationStore.activeTaskId = task.taskId
  void router.push({ path: '/create', query: { task: task.taskId } })
}

function openWorkDetail(task: ApiTaskView): void {
  const assetId = task.assets[0]?.assetId
  if (!assetId) return
  void router.push({
    path: `/works/${assetId}`,
    query: { fromTask: task.taskId }
  })
}

function openQuickPreview(task: ApiTaskView): void {
  const assetId = task.assets[0]?.assetId
  if (!assetId) return
  quickPreviewAsset.value = {
    assetId,
    title: formatTaskDisplayTitle(task),
    taskId: task.taskId
  }
}

function requoteFailedTask(task: ApiTaskView): void {
  void router.push({ path: '/create', query: { sourceTaskId: task.taskId } })
}
</script>

<template>
  <component :is="worksOnly ? 'section' : 'main'" :class="worksOnly ? '' : 'page-container library-page'">
    <div v-if="!worksOnly" class="page-header library-header">
      <div class="head-title-block">
        <h1 class="page-title">任务中心</h1>
        <p v-if="authStore.isLoggedIn && visibleTasks.length" class="page-subtitle tabular-nums">
          最近 {{ visibleTasks.length }} 条创作任务 · {{ deliveredTasks.length }} 张已交付 · {{ activeTasks.length }} 项进行中
        </p>
      </div>

      <div class="header-actions">
        <button
          v-if="authStore.isLoggedIn"
          type="button"
          class="btn btn-secondary btn-sm"
          :disabled="activeTab === 'tasks' ? creationStore.tasksLoading : pageLoading"
          @click="activeTab === 'tasks' ? creationStore.refreshTasks() : loadPage(true)"
        >
          <PhArrowsClockwise :size="14" :class="{ 'icon-spin': creationStore.tasksLoading || pageLoading }" />
          <span>刷新进度</span>
        </button>
        <RouterLink to="/create" class="btn btn-primary btn-sm">
          <PhPlus :size="14" weight="bold" />
          <span>新建创作</span>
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
          <span>全部任务</span>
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
          <span>已出图作品</span>
        </button>
        <button
          type="button"
          role="tab"
          class="tab-btn"
          :aria-selected="activeTab === 'batches'"
          :class="{ active: activeTab === 'batches' }"
          @click="chooseTab('batches')"
        >
          <span>历史批次</span>
        </button>
      </div>

      <!-- Tab 1: V2 2-Column Task Dashboard (1fr List/Board + 286px Batch Sidebar) -->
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

        <div v-else class="taskdash" :class="{ 'board-wide': viewMode === 'board' }">
          <div class="library-main">
            <!-- Filter Pills + View Mode Toggle -->
            <div class="filter-bar">
              <div class="filter-pills" role="group" aria-label="按任务状态筛选">
                <button type="button" :aria-pressed="statusFilter === 'all'" @click="statusFilter = 'all'">
                  全部 <span class="tabular-nums">{{ visibleTasks.length }}</span>
                </button>
                <button type="button" :aria-pressed="statusFilter === 'active'" @click="statusFilter = 'active'">
                  进行中 <span class="tabular-nums">{{ activeTasks.length }}</span>
                </button>
                <button type="button" :aria-pressed="statusFilter === 'attention'" @click="statusFilter = 'attention'">
                  需关注 <span class="tabular-nums">{{ attentionTasks.length }}</span>
                </button>
                <button type="button" :aria-pressed="statusFilter === 'delivered'" @click="statusFilter = 'delivered'">
                  已交付 <span class="tabular-nums">{{ deliveredTasks.length }}</span>
                </button>
                <button
                  v-if="cancelledTasks.length > 0"
                  type="button"
                  :aria-pressed="statusFilter === 'cancelled'"
                  @click="statusFilter = 'cancelled'"
                >
                  已取消 <span class="tabular-nums">{{ cancelledTasks.length }}</span>
                </button>
              </div>

              <div class="view-switcher" role="group" aria-label="视图密度切换">
                <button type="button" :aria-pressed="viewMode === 'list'" @click="viewMode = 'list'">
                  <PhRows :size="14" />
                  <span>展开缩略图</span>
                </button>
                <button type="button" :aria-pressed="viewMode === 'compact'" @click="viewMode = 'compact'">
                  <PhListBullets :size="14" />
                  <span>紧凑列表</span>
                </button>
                <button type="button" :aria-pressed="viewMode === 'board'" @click="viewMode = 'board'">
                  <PhKanban :size="14" />
                  <span>看板</span>
                </button>
              </div>
            </div>

            <!-- V2 Default Failure-First Task List (Expanded or Compact) -->
            <div v-if="viewMode !== 'board'" class="task-list">
              <div v-if="!filteredFlatTasks.length" class="empty-inline">
                当前筛选条件下暂无任务。
              </div>

              <article
                v-for="task in filteredFlatTasks"
                :key="task.taskId"
                class="taskline"
                :class="{ condensed: viewMode === 'compact' }"
              >
                <button
                  v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                  type="button"
                  class="task-media-btn"
                  :aria-label="`放大查看 ${formatTaskDisplayTitle(task)}`"
                  @click="openQuickPreview(task)"
                >
                  <PrivateImage
                    :asset-id="task.assets[0].assetId"
                    :alt="formatTaskDisplayTitle(task)"
                    fit="cover"
                    compact
                  />
                </button>
                <div
                  v-else
                  class="previewblock"
                  :class="{
                    warn: task.status === 'FAILED',
                    active: !isTerminalTaskStatus(task.status),
                    muted: task.status === 'CANCELLED'
                  }"
                >
                  <PhSpinnerGap
                    v-if="task.status === 'SUBMITTING' || task.status === 'RUNNING' || task.status === 'DELIVERING'"
                    :size="22"
                    class="icon-spin"
                  />
                  <PhClockCountdown v-else-if="task.status === 'QUEUED'" :size="22" />
                  <PhWarningCircle v-else-if="task.status === 'FAILED' || task.status === 'UNKNOWN'" :size="22" />
                  <PhXCircle v-else :size="22" />
                </div>

                <div class="task-info">
                  <div class="task-title-line">
                    <h3 class="task-name">{{ formatTaskDisplayTitle(task) }}</h3>
                    <span class="status-badge" :class="statusMeta(task.status).tone">
                      {{ statusMeta(task.status).label }}
                    </span>
                  </div>
                  <div class="task-meta-line tabular-nums">
                    <template v-if="task.status === 'SUCCEEDED'">消费 {{ task.costCredits }} 点</template>
                    <template v-else-if="task.status === 'FAILED'">
                      已返还 {{ task.costCredits }} 点 · {{ formatTaskFailureReason(task.reason) || '生成未完成' }}
                    </template>
                    <template v-else-if="task.status === 'CANCELLED'">已返还 {{ task.costCredits }} 点</template>
                    <template v-else>已冻结 {{ task.costCredits }} 点</template>
                    <span aria-hidden="true">·</span>
                    <span>{{ formatLocalDateTime(task.createdAt) }}</span>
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
                    v-if="task.status === 'FAILED'"
                    type="button"
                    class="row-action-link warn-text"
                    @click="requoteFailedTask(task)"
                  >
                    重新报价 ↗
                  </button>

                  <button
                    v-else-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                    type="button"
                    class="row-action-link"
                    @click="openWorkDetail(task)"
                  >
                    查看作品 ↗
                  </button>

                  <button
                    v-else-if="task.status !== 'CANCELLED'"
                    type="button"
                    class="row-action-link"
                    @click="openTaskProgress(task)"
                  >
                    查看进度 ↗
                  </button>

                  <button
                    v-else
                    type="button"
                    class="row-action-link"
                    @click="router.push('/create')"
                  >
                    返回创作 ↗
                  </button>
                </div>
              </article>
            </div>

            <!-- Optional 3-Column Kanban View -->
            <div v-else class="kanban-board" :class="{ filtered: statusFilter !== 'all' }">
              <section v-for="lane in lanes" :key="lane.key" class="kanban-lane" :class="lane.key">
                <header class="lane-head">
                  <span class="lane-dot" :class="lane.tone" aria-hidden="true" />
                  <h2>{{ lane.label }}</h2>
                  <small class="lane-count tabular-nums">{{ lane.items.length }}</small>
                </header>

                <div v-if="!lane.items.length" class="lane-empty">
                  当前没有{{ lane.label }}任务
                </div>

                <div v-else class="job-stack">
                  <article
                    v-for="task in lane.items"
                    :key="task.taskId"
                    class="job-card"
                    :class="{ delivered: task.status === 'SUCCEEDED', attention: task.status === 'FAILED' }"
                  >
                    <div class="job-top">
                      <strong class="job-title">{{ formatTaskDisplayTitle(task) }}</strong>
                      <span class="status-badge" :class="statusMeta(task.status).tone">
                        {{ task.status === 'FAILED' ? `已返还 ${task.costCredits} 点` : statusMeta(task.status).label }}
                      </span>
                    </div>
                    <p v-if="task.status === 'FAILED'" class="job-reason-box">
                      {{ formatTaskFailureReason(task.reason) || `冻结的 ${task.costCredits} 点已退回可用余额。` }}
                    </p>
                    <div class="job-foot">
                      <span class="job-meta tabular-nums">{{ formatLocalDateTime(task.createdAt) }}</span>
                      <div class="job-actions">
                        <button
                          v-if="task.status === 'FAILED'"
                          type="button"
                          class="btn btn-primary btn-sm"
                          @click="requoteFailedTask(task)"
                        >
                          重新报价
                        </button>
                        <button
                          v-else-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                          type="button"
                          class="inline-action-btn"
                          @click="openWorkDetail(task)"
                        >
                          查看作品 →
                        </button>
                        <button
                          v-else-if="task.status !== 'CANCELLED'"
                          type="button"
                          class="inline-action-btn"
                          @click="openTaskProgress(task)"
                        >
                          查看进度 →
                        </button>
                      </div>
                    </div>
                  </article>
                </div>
              </section>
            </div>
          </div>

          <!-- V2 Right 286px Warm Sidebar ("按创作查看") -->
          <aside v-if="viewMode !== 'board'" class="previewlist" aria-label="按创作查看">
            <h3>按创作查看</h3>
            <div v-if="sidebarBatches.length" class="batch-side-cards">
              <RouterLink
                v-for="b in sidebarBatches"
                :key="b.batchId"
                :to="{ name: 'batch-detail', params: { batchId: b.batchId } }"
                class="side-batch-card"
              >
                <div class="side-batch-top">
                  <strong>{{ formatBatchDisplayTitle(b) }}</strong>
                  <span class="status-badge" :class="b.status === 'SUCCEEDED' ? 'success' : b.pending > 0 ? 'info' : 'warning'">
                    {{ batchLabels[b.status] || b.status }}
                  </span>
                </div>
                <small class="tabular-nums">{{ b.succeeded }} / {{ b.total }} 张已交付 · {{ b.templateTitle || '多风格' }}</small>
              </RouterLink>
            </div>
            <p v-else class="side-empty">发起多风格批次创作后，可在这里按创作组快速切换。</p>

            <RouterLink to="/credits?tab=ledger" class="btn btn-secondary btn-block side-ledger-btn">
              查看算力流水
            </RouterLink>
          </aside>
        </div>
      </section>

      <!-- Tab 2: Delivered Works -->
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

      <!-- Tab 3: Creation Batches -->
      <section v-else aria-label="创作批次">
        <div v-if="!batches.length && !pageLoading && !pageError" class="empty-panel panel">
          <h2>暂无创作批次</h2>
          <RouterLink to="/templates" class="btn btn-primary">选择创作模板</RouterLink>
        </div>
        <div v-if="batches.length" class="batch-history-list panel">
          <RouterLink
            v-for="batch in batches"
            :key="batch.batchId"
            :to="{ name: 'batch-detail', params: { batchId: batch.batchId } }"
            class="batch-link-row"
          >
            <div class="task-info">
              <div class="task-title-line">
                <strong class="task-name">{{ formatBatchDisplayTitle(batch) }}</strong>
                <span class="mono batch-num">{{ batch.batchId }}</span>
              </div>
              <div class="task-meta-line tabular-nums">
                <span>{{ formatLocalDateTime(batch.createdAt) }}</span>
                <span aria-hidden="true">·</span>
                <span>{{ batch.total - batch.pending }} / {{ batch.total }} 已结束</span>
                <span aria-hidden="true">·</span>
                <span>{{ batch.succeeded }} 张交付</span>
                <span aria-hidden="true">·</span>
                <span>消费 {{ batch.consumedCredits }} / 冻结 {{ batch.frozenCredits }} / 返还 {{ batch.releasedCredits }} 点</span>
              </div>
            </div>
            <span class="status-badge" :class="batch.status === 'SUCCEEDED' ? 'success' : batch.pending > 0 ? 'info' : 'warning'">
              {{ batchLabels[batch.status] || batch.status }}
            </span>
          </RouterLink>
        </div>
      </section>

      <template v-if="activeTab !== 'tasks'">
        <p v-if="pageError" class="notice-banner danger" role="alert">{{ pageError }}</p>
        <p v-if="pageLoading" role="status" class="loading-status">正在加载…</p>
        <button
          v-else-if="cursor || pageError"
          type="button"
          class="btn btn-secondary page-more"
          @click="loadPage(invalidCursor)"
        >
          {{ invalidCursor ? '重新加载列表' : pageError ? '重试' : '加载更多' }}
        </button>
      </template>
    </template>

    <Teleport to="body">
      <div
        v-if="quickPreviewAsset"
        class="modal-backdrop"
        role="dialog"
        aria-modal="true"
        aria-label="放大查看作品"
        @click.self="quickPreviewAsset = null"
        @keydown.esc="quickPreviewAsset = null"
      >
        <div class="modal-card preview-dialog">
          <div class="preview-dialog-head">
            <h3>{{ quickPreviewAsset.title }}</h3>
            <button type="button" class="close-btn" aria-label="关闭大图" @click="quickPreviewAsset = null">
              <PhX :size="18" />
            </button>
          </div>
          <div class="preview-dialog-body">
            <PrivateImage :asset-id="quickPreviewAsset.assetId" :alt="quickPreviewAsset.title" fit="contain" />
          </div>
          <div class="preview-dialog-foot">
            <RouterLink
              :to="{ path: `/works/${quickPreviewAsset.assetId}`, query: { fromTask: quickPreviewAsset.taskId } }"
              class="btn btn-primary btn-sm"
              @click="quickPreviewAsset = null"
            >
              打开作品详情
              <PhArrowRight :size="14" />
            </RouterLink>
          </div>
        </div>
      </div>
    </Teleport>
  </component>
</template>

<style scoped>
.library-page {
  max-width: 1220px;
}

.library-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.head-title-block {
  display: grid;
  gap: 4px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.error-bar {
  margin-bottom: var(--space-4);
  align-items: center;
}

.empty-panel {
  padding: 52px 24px;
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
}

.empty-panel p {
  margin: 0;
  color: var(--text-secondary);
}

.tabs-bar {
  display: flex;
  gap: 6px;
  border-bottom: 1px solid var(--border-subtle);
  margin-bottom: 20px;
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 10px 14px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--text-secondary);
  font-size: 14px;
  font-weight: 550;
}

.tab-btn.active {
  color: var(--text-primary);
  border-bottom-color: var(--brand-primary);
  font-weight: 650;
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--bg-subtle);
  font-size: 11.5px;
  font-weight: 700;
}

/* V2 2-Column Task Dashboard */
.taskdash {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 286px;
  gap: 28px;
  align-items: start;
}

.taskdash.board-wide {
  grid-template-columns: 1fr;
}

.library-main {
  min-width: 0;
}

.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.filter-pills {
  display: inline-flex;
  gap: 3px;
  padding: 4px;
  border-radius: 12px;
  background: #f2f2f2;
  flex-wrap: wrap;
}

.filter-pills button {
  padding: 6px 11px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: #60626a;
  font-size: 13px;
  font-weight: 550;
}

.filter-pills button[aria-pressed='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 4px rgba(24, 24, 27, 0.1);
}

.view-switcher {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  border-radius: 10px;
  background: #f2f2f2;
}

.view-switcher button {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-height: 30px;
  padding: 0 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 550;
}

.view-switcher button[aria-pressed='true'] {
  background: #ffffff;
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.08);
}

/* V2 Task Rows */
.task-list {
  display: grid;
}

.empty-inline {
  padding: 36px 12px;
  text-align: center;
  color: var(--text-muted);
  font-size: 13.5px;
}

.taskline {
  display: flex;
  align-items: center;
  gap: 15px;
  padding: 14px 4px;
  border-bottom: 1px solid var(--border-subtle);
  transition: background-color var(--transition-fast);
}

.taskline:hover {
  background: #fafafa;
}

.taskline.condensed {
  padding: 9px 4px;
}

.task-media-btn,
.previewblock {
  width: 76px;
  height: 69px;
  border-radius: 11px;
  overflow: hidden;
  border: 0;
  padding: 0;
  flex-shrink: 0;
}

.taskline.condensed .task-media-btn,
.taskline.condensed .previewblock {
  width: 42px;
  height: 42px;
  border-radius: 9px;
}

.previewblock {
  display: grid;
  place-items: center;
  background: #f2f4f7;
  color: var(--tone-blue);
}

.previewblock.warn {
  background: #faf2e9;
  color: var(--tone-warn);
}

.previewblock.muted {
  background: #f3f3f4;
  color: var(--text-muted);
}

.task-info {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 4px;
}

.task-title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.task-name {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: var(--text-primary);
}

.task-meta-line {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--text-muted);
}

.task-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.row-action-link {
  border: 0;
  background: transparent;
  padding: 4px 2px;
  font-size: 13px;
  font-weight: 600;
  color: #565961;
  white-space: nowrap;
}

.row-action-link:hover {
  color: var(--text-primary);
  text-decoration: underline;
  text-underline-offset: 4px;
}

.row-action-link.warn-text {
  color: var(--tone-warn);
}

/* V2 Right 286px Warm Batch Sidebar */
.previewlist {
  background: #f6f6f4;
  padding: 18px;
  border-radius: 18px;
  display: grid;
  gap: 14px;
}

.previewlist h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
}

.batch-side-cards {
  display: grid;
  gap: 10px;
}

.side-batch-card {
  padding: 12px 13px;
  border-radius: 12px;
  background: #ffffff;
  border: 1px solid #ecebe8;
  display: grid;
  gap: 5px;
  transition: border-color var(--transition-fast);
}

.side-batch-card:hover {
  border-color: var(--border-strong);
}

.side-batch-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.side-batch-top strong {
  font-size: 13.5px;
  font-weight: 650;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.side-batch-card small {
  font-size: 12px;
  color: var(--text-muted);
}

.side-empty {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.6;
}

.side-ledger-btn {
  background: #ffffff;
}

/* Optional Kanban View */
.kanban-board {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
  align-items: start;
}

.kanban-board.filtered {
  grid-template-columns: 1fr;
}

.kanban-lane {
  background: #f7f7f6;
  border: 1px solid var(--border-subtle);
  border-radius: 16px;
  padding: 14px;
  display: grid;
  gap: 12px;
}

.lane-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.lane-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--text-muted);
}

.lane-dot.info { background: var(--tone-blue); }
.lane-dot.danger { background: var(--tone-warn); }
.lane-dot.success { background: var(--tone-good); }

.lane-head h2 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 650;
}

.lane-count {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-muted);
}

.lane-empty {
  padding: 20px 10px;
  text-align: center;
  font-size: 12.5px;
  color: var(--text-muted);
}

.job-stack {
  display: grid;
  gap: 10px;
}

.job-card {
  padding: 13px;
  border-radius: 12px;
  background: #ffffff;
  border: 1px solid var(--border-subtle);
  display: grid;
  gap: 9px;
}

.job-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.job-title {
  font-size: 13.5px;
  font-weight: 650;
}

.job-reason-box {
  margin: 0;
  padding: 8px 10px;
  border-radius: 9px;
  background: #fff4ee;
  color: var(--tone-warn);
  font-size: 12px;
}

.job-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.job-meta {
  font-size: 11.5px;
  color: var(--text-muted);
}

.job-actions {
  display: flex;
  gap: 6px;
}

.inline-action-btn {
  border: 0;
  background: transparent;
  padding: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

/* Works & Batch History Tabs */
.works-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
}

.work-card {
  overflow: hidden;
  transition: transform var(--transition-fast), box-shadow var(--transition-fast);
}

.work-card:hover {
  transform: translateY(-2px);
  box-shadow: var(--shadow-card-hover);
}

.work-square {
  aspect-ratio: 1;
  background: var(--bg-subtle);
}

.work-card-foot {
  padding: 10px 12px;
}

.work-card-name {
  font-size: 13px;
  font-weight: 600;
}

.batch-history-list {
  overflow: hidden;
}

.batch-link-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 15px 18px;
  border-bottom: 1px solid var(--border-subtle);
}

.batch-link-row:last-child {
  border-bottom: 0;
}

.batch-link-row:hover {
  background: #fafafa;
}

.batch-num {
  font-size: 12px;
  color: var(--text-muted);
}

.loading-status {
  margin: 14px 0 0;
  color: var(--text-muted);
}

.page-more {
  margin-top: 16px;
}

/* Quick Preview Modal */
.preview-dialog {
  max-width: min(760px, 92vw);
}

.preview-dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 15px 18px;
  border-bottom: 1px solid var(--border-subtle);
}

.preview-dialog-head h3 {
  margin: 0;
  font-size: 16px;
}

.close-btn {
  width: 34px;
  height: 34px;
  border: 0;
  border-radius: 10px;
  background: var(--bg-subtle);
  display: inline-grid;
  place-items: center;
}

.preview-dialog-body {
  padding: 18px;
  max-height: 68dvh;
  overflow: auto;
}

.preview-dialog-foot {
  padding: 12px 18px 16px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 1020px) {
  .taskdash {
    grid-template-columns: 1fr 236px;
    gap: 18px;
  }

  .works-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 820px) {
  .taskdash,
  .kanban-board {
    grid-template-columns: 1fr;
  }

  .works-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .task-media-btn,
  .previewblock {
    width: 52px;
    height: 52px;
  }
}
</style>
