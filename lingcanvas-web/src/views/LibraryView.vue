<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhClockCountdown,
  PhImageSquare,
  PhKanban,
  PhListBullets,
  PhPlus,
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
type TaskFilter = 'all' | 'active' | 'attention' | 'delivered'

const activeTab = computed<LibraryTab>(() =>
  props.worksOnly ? 'works' : route.query.tab === 'works' || route.query.tab === 'batches' ? route.query.tab : 'tasks'
)
const viewMode = ref<'board' | 'list'>('board')
const statusFilter = ref<TaskFilter>('all')
const quickPreviewAsset = ref<{ assetId: string; title: string; taskId: string } | null>(null)
const cancellingId = ref<string | null>(null)

const visibleTasks = computed(() => creationStore.tasks)
const activeTasks = computed(() => visibleTasks.value.filter((t) => !isTerminalTaskStatus(t.status)))
const attentionTasks = computed(() => visibleTasks.value.filter((t) => t.status === 'FAILED' || t.status === 'CANCELLED'))
const deliveredTasks = computed(() => visibleTasks.value.filter((t) => t.status === 'SUCCEEDED'))

const lanes = computed(() => {
  const all = [
    { key: 'active' as const, label: '进行中', tone: 'info', items: activeTasks.value },
    { key: 'attention' as const, label: '需关注', tone: 'danger', items: attentionTasks.value },
    { key: 'delivered' as const, label: '已交付', tone: 'success', items: deliveredTasks.value }
  ]
  if (statusFilter.value === 'all') return all
  return all.filter((lane) => lane.key === statusFilter.value)
})

const filteredFlatTasks = computed(() => {
  if (statusFilter.value === 'active') return activeTasks.value
  if (statusFilter.value === 'attention') return attentionTasks.value
  if (statusFilter.value === 'delivered') return deliveredTasks.value
  return visibleTasks.value
})

const assets = ref<CreationAsset[]>([])
const batches = ref<BatchSummary[]>([])
const cursor = ref<string | null>(null)
const pageLoading = ref(false)
const pageError = ref('')
const invalidCursor = ref(false)
let pageRequest: AbortController | undefined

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
  },
  { immediate: true, flush: 'sync' }
)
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
      <h1 class="page-title">任务中心</h1>

      <div class="header-actions">
        <div v-if="authStore.isLoggedIn && activeTab === 'tasks'" class="view-switcher" role="group" aria-label="任务视图切换">
          <button type="button" :aria-pressed="viewMode === 'board'" @click="viewMode = 'board'">
            <PhKanban :size="14" />
            <span>看板</span>
          </button>
          <button type="button" :aria-pressed="viewMode === 'list'" @click="viewMode = 'list'">
            <PhListBullets :size="14" />
            <span>列表</span>
          </button>
        </div>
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

      <!-- Tab 1: Recent Tasks (Plane Light 3-Column Kanban + List Mode) -->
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

        <template v-else>
          <!-- Status Filter Toolbar -->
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
            </div>
          </div>

          <!-- Plane-Style 3-Column Light Kanban Board -->
          <div v-if="viewMode === 'board'" class="kanban-board" :class="{ filtered: statusFilter !== 'all' }">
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
                  :class="{
                    delivered: task.status === 'SUCCEEDED',
                    attention: task.status === 'FAILED' || task.status === 'CANCELLED'
                  }"
                >
                  <!-- Delivered Card: Square Thumbnail + Title/Badge + Clean Footer -->
                  <template v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId">
                    <div class="delivered-top">
                      <button
                        type="button"
                        class="job-media"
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
                      <div class="delivered-info">
                        <div class="job-top">
                          <strong class="job-title">{{ formatTaskDisplayTitle(task) }}</strong>
                          <span class="status-badge success">{{ statusMeta(task.status).label }}</span>
                        </div>
                        <span class="job-sub">{{ task.batchId ? `批量任务 · ${task.batchId}` : '单图创作 · 768 × 768 PNG' }}</span>
                      </div>
                    </div>

                    <div class="job-foot">
                      <span class="job-meta tabular-nums">消费 {{ task.costCredits }} 点 · {{ formatLocalDateTime(task.createdAt) }}</span>
                      <div class="job-actions">
                        <RouterLink
                          v-if="task.batchId"
                          :to="`/batches/${encodeURIComponent(task.batchId)}`"
                          class="inline-link"
                        >
                          比稿详情 →
                        </RouterLink>
                        <button
                          type="button"
                          class="inline-action-btn"
                          @click="openWorkDetail(task)"
                        >
                          查看作品 →
                        </button>
                      </div>
                    </div>
                  </template>

                  <!-- Active & Attention Cards: Crisp White Surface, Zero Dark Media Box -->
                  <template v-else>
                    <div class="job-top">
                      <div class="job-title-stack">
                        <strong class="job-title">{{ formatTaskDisplayTitle(task) }}</strong>
                        <span class="job-sub mono">{{ task.batchId ? `批次 ${task.batchId}` : task.taskId }}</span>
                      </div>
                      <span class="status-badge" :class="statusMeta(task.status).tone">
                        {{ task.status === 'FAILED' ? `已返还 ${task.costCredits} 点` : statusMeta(task.status).label }}
                      </span>
                    </div>

                    <!-- Subtle charcoal progress bar for running/submitting/delivering -->
                    <div
                      v-if="task.status === 'RUNNING' || task.status === 'SUBMITTING' || task.status === 'DELIVERING'"
                      class="job-progress-track"
                      aria-hidden="true"
                    >
                      <span
                        class="job-progress-fill"
                        :style="{ width: task.status === 'DELIVERING' ? '82%' : task.status === 'RUNNING' ? '58%' : '26%' }"
                      />
                    </div>

                    <!-- Warm coral callout for failed tasks -->
                    <p v-if="task.status === 'FAILED'" class="job-reason-box">
                      {{ formatTaskFailureReason(task.reason) || `渲染未完成，冻结的 ${task.costCredits} 点算力已自动退回可用余额。` }}
                    </p>

                    <div class="job-foot">
                      <span class="job-meta tabular-nums">
                        <template v-if="task.status === 'FAILED' || task.status === 'CANCELLED'">
                          {{ formatLocalDateTime(task.createdAt) }}
                        </template>
                        <template v-else>
                          冻结 {{ task.costCredits }} 点 · {{ formatLocalDateTime(task.createdAt) }}
                        </template>
                      </span>

                      <div class="job-actions">
                        <button
                          v-if="task.status === 'QUEUED'"
                          type="button"
                          class="btn btn-secondary btn-sm"
                          :disabled="cancellingId === task.taskId"
                          @click="handleCancel(task)"
                        >
                          {{ cancellingId === task.taskId ? '取消中…' : '取消排队' }}
                        </button>

                        <RouterLink
                          v-if="task.batchId && task.status === 'FAILED'"
                          :to="`/batches/${encodeURIComponent(task.batchId)}`"
                          class="btn btn-secondary btn-sm"
                        >
                          查看批次
                        </RouterLink>

                        <button
                          v-if="task.status === 'FAILED'"
                          type="button"
                          class="btn btn-primary btn-sm"
                          @click="requoteFailedTask(task)"
                        >
                          重新报价
                        </button>

                        <button
                          v-else-if="task.status !== 'CANCELLED'"
                          type="button"
                          class="inline-action-btn"
                          @click="openTaskProgress(task)"
                        >
                          {{ task.batchId ? '查看批次 →' : '查看进度 →' }}
                        </button>
                      </div>
                    </div>
                  </template>
                </article>
              </div>
            </section>
          </div>

          <!-- Compact List View -->
          <div v-else class="task-list panel">
            <article v-for="task in filteredFlatTasks" :key="task.taskId" class="task-row">
              <div class="task-thumb-box">
                <PrivateImage
                  v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                  :asset-id="task.assets[0].assetId"
                  :alt="formatTaskDisplayTitle(task)"
                  fit="cover"
                  compact
                />
                <div v-else class="task-thumb-placeholder">
                  <PhSpinnerGap
                    v-if="task.status === 'SUBMITTING' || task.status === 'RUNNING' || task.status === 'DELIVERING'"
                    :size="20"
                    class="icon-spin"
                  />
                  <PhClockCountdown v-else-if="task.status === 'QUEUED'" :size="20" />
                  <PhWarningCircle v-else-if="task.status === 'UNKNOWN'" :size="20" />
                  <PhXCircle v-else :size="20" />
                </div>
              </div>

              <div class="task-info">
                <div class="task-title-line">
                  <strong class="task-name">{{ formatTaskDisplayTitle(task) }}</strong>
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
                <p v-if="task.status === 'FAILED' && task.reason" class="job-reason-inline">
                  {{ formatTaskFailureReason(task.reason) }}
                </p>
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
                  class="btn btn-primary btn-sm"
                  @click="requoteFailedTask(task)"
                >
                  重新报价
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
                  v-else-if="task.status === 'CANCELLED'"
                  type="button"
                  class="btn btn-ghost btn-sm"
                  @click="router.push('/create')"
                >
                  返回创作
                </button>
              </div>
            </article>
          </div>
        </template>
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
        <div v-if="batches.length" class="task-list panel">
          <RouterLink
            v-for="batch in batches"
            :key="batch.batchId"
            :to="{ name: 'batch-detail', params: { batchId: batch.batchId } }"
            class="task-row batch-link-row"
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
  background: var(--bg-surface);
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
  gap: 10px;
  flex-wrap: wrap;
}

.view-switcher {
  display: inline-flex;
  gap: 3px;
  padding: 3px;
  border-radius: 10px;
  background: var(--bg-subtle);
}

.view-switcher button {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-height: 30px;
  padding: 0 11px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.view-switcher button:hover {
  color: var(--text-primary);
}

.view-switcher button[aria-pressed='true'] {
  background: var(--bg-surface);
  color: var(--text-primary);
  font-weight: 650;
  box-shadow: 0 1px 3px rgba(24, 24, 27, 0.07);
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
  font-weight: 650;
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
  margin-bottom: 18px;
}

.tab-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 10px 4px;
  margin-right: 16px;
  border: none;
  border-bottom: 2px solid transparent;
  background: transparent;
  font-size: 14px;
  font-weight: 550;
  color: var(--text-muted);
  margin-bottom: -1px;
  transition: color var(--transition-fast);
}

.tab-btn:hover {
  color: var(--text-primary);
}

.tab-btn.active {
  color: var(--text-primary);
  font-weight: 650;
  border-bottom-color: var(--brand-primary);
}

.tab-count {
  padding: 1px 7px;
  border-radius: var(--radius-pill);
  background: var(--bg-subtle);
  font-size: 11.5px;
  color: var(--text-secondary);
}

/* Filter Toolbar */
.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 18px;
}

.filter-pills {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.filter-pills button {
  min-height: 32px;
  padding: 0 12px;
  border: 1px solid var(--border-default);
  border-radius: var(--radius-pill);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 550;
  transition: background-color var(--transition-fast), color var(--transition-fast), border-color var(--transition-fast);
}

.filter-pills button:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}

.filter-pills button[aria-pressed='true'] {
  background: var(--brand-primary);
  border-color: var(--brand-primary);
  color: var(--brand-on-primary);
  font-weight: 600;
}

.scope-note {
  font-size: 12.5px;
  color: var(--text-muted);
}

/* Plane-Style 3-Column Light Kanban */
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
  min-width: 0;
  background: var(--bg-sidebar);
  border: 1px solid var(--border-subtle);
  border-radius: 14px;
  padding: 14px;
  min-height: 360px;
}

.lane-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
}

.lane-head h2 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.lane-count {
  margin-left: auto;
  min-width: 24px;
  height: 22px;
  padding: 0 7px;
  border-radius: var(--radius-pill);
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 600;
}

.lane-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.lane-dot.info { background: #2563eb; }
.lane-dot.danger { background: #dc2626; }
.lane-dot.success { background: #059669; }

.lane-empty {
  padding: 28px 10px;
  text-align: center;
  font-size: 13px;
  color: var(--text-muted);
}

.job-stack {
  display: grid;
  gap: 10px;
}

.kanban-board.filtered .job-stack {
  grid-template-columns: repeat(auto-fit, minmax(min(300px, 100%), 1fr));
}

.job-card {
  border: 1px solid var(--border-default);
  border-radius: 12px;
  background: var(--bg-surface);
  padding: 14px;
  box-shadow: 0 1px 2px rgba(24, 24, 27, 0.03);
  display: grid;
  gap: 10px;
  transition: border-color var(--transition-fast), box-shadow var(--transition-fast);
}

.job-card:hover {
  border-color: var(--border-strong);
  box-shadow: 0 4px 12px rgba(24, 24, 27, 0.05);
}

.job-card.attention {
  border-color: var(--tone-danger-border);
}

.delivered-top {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.job-media {
  width: 52px;
  height: 52px;
  border: 1px solid var(--border-subtle);
  border-radius: 9px;
  padding: 0;
  background: var(--bg-subtle);
  overflow: hidden;
  flex-shrink: 0;
}

.delivered-info {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 4px;
}

.job-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}

.job-title-stack {
  min-width: 0;
  display: grid;
  gap: 2px;
}

.job-title {
  font-size: 13.5px;
  font-weight: 650;
  color: var(--text-primary);
  min-width: 0;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.job-sub {
  font-size: 11.5px;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.job-progress-track {
  height: 4px;
  border-radius: 999px;
  background: var(--bg-subtle);
  overflow: hidden;
}

.job-progress-fill {
  display: block;
  height: 100%;
  border-radius: 999px;
  background: var(--brand-primary);
}

.job-reason-box {
  margin: 0;
  padding: 9px 11px;
  border-radius: 8px;
  background: var(--tone-danger-bg);
  border: 1px solid var(--tone-danger-border);
  font-size: 12px;
  color: var(--tone-danger-text);
  line-height: 1.55;
}

.job-reason-inline {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--tone-danger-text);
}

.job-foot {
  padding-top: 9px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.job-meta {
  font-size: 11.5px;
  color: var(--text-muted);
}

.job-actions {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.job-actions .btn-sm {
  min-height: 28px;
  padding: 0 11px;
  font-size: 12px;
}

.inline-link,
.inline-action-btn {
  border: 0;
  background: transparent;
  padding: 2px 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
}

.inline-link:hover,
.inline-action-btn:hover {
  text-decoration: underline;
}

/* Flat List & Batch Rows */
.task-list {
  overflow: hidden;
}

.task-row {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--border-subtle);
}

.task-row:last-child {
  border-bottom: none;
}

.batch-link-row:hover {
  background: var(--bg-canvas);
}

.batch-num {
  color: var(--text-muted);
  font-size: 12px;
}

.task-thumb-box {
  width: 56px;
  height: 56px;
  border-radius: 10px;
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
  font-size: 14.5px;
  font-weight: 650;
  color: var(--text-primary);
}

.task-meta-line {
  margin-top: 5px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.task-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

/* Works Grid */
.works-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
}

.work-card {
  overflow: hidden;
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
  padding: 11px 13px;
}

.work-card-name {
  font-size: 13px;
  font-weight: 550;
  color: var(--text-primary);
}

.loading-status {
  color: var(--text-muted);
  font-size: 13.5px;
}

.page-more {
  margin-top: var(--space-4);
}

/* Quick Preview Modal */
.preview-dialog {
  max-width: min(760px, 92vw);
}

.preview-dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 20px;
  border-bottom: 1px solid var(--border-subtle);
}

.preview-dialog-head h3 {
  margin: 0;
  font-size: 16px;
}

.close-btn {
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.preview-dialog-body {
  padding: 18px 20px;
  max-height: 70dvh;
  overflow: auto;
}

.preview-dialog-foot {
  padding: 12px 20px 18px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
}

@media (max-width: 1120px) {
  .kanban-board {
    grid-template-columns: 1fr 1fr;
  }

  .kanban-lane:nth-child(3) {
    grid-column: 1 / -1;
  }

  .works-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 768px) {
  .kanban-board {
    grid-template-columns: 1fr;
  }

  .kanban-lane {
    min-height: auto;
  }

  .task-row {
    flex-wrap: wrap;
    padding: 14px;
  }

  .task-actions {
    width: 100%;
    justify-content: flex-end;
  }

  .works-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 12px;
  }
}
</style>
