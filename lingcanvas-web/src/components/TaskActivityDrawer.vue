<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  PhArrowRight,
  PhArrowsClockwise,
  PhClockCountdown,
  PhSparkle,
  PhWarningCircle,
  PhX,
  PhXCircle
} from '@phosphor-icons/vue'
import PrivateImage from '@/components/PrivateImage.vue'
import { useAuthStore } from '@/stores/auth'
import { isTerminalTaskStatus, useCreationStore } from '@/stores/creation'
import { useUiStore } from '@/stores/ui'
import type { ApiTaskView } from '@/types/api'
import { formatLocalDateTime, formatTaskDisplayTitle } from '@/utils/format'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ close: [] }>()

const auth = useAuthStore()
const creation = useCreationStore()
const ui = useUiStore()
const router = useRouter()
const closeBtnRef = ref<HTMLButtonElement | null>(null)
let previousFocus: HTMLElement | null = null

const orderedTasks = computed(() => {
  const seen = new Set<string>()
  const active: ApiTaskView[] = []
  const attention: ApiTaskView[] = []
  const delivered: ApiTaskView[] = []

  for (const task of creation.tasks) {
    if (seen.has(task.taskId)) continue
    seen.add(task.taskId)
    if (!isTerminalTaskStatus(task.status)) {
      active.push(task)
    } else if (task.status === 'FAILED' || task.status === 'CANCELLED') {
      attention.push(task)
    } else {
      delivered.push(task)
    }
  }
  return [...active, ...attention, ...delivered].slice(0, 18)
})

const activeCount = computed(() =>
  creation.tasks.filter((task) => !isTerminalTaskStatus(task.status)).length
)

function onWindowKeydown(event: KeyboardEvent): void {
  if (props.open && event.key === 'Escape') {
    event.preventDefault()
    emit('close')
  }
}

watch(
  () => props.open,
  async (opened) => {
    if (opened) {
      window.addEventListener('keydown', onWindowKeydown)
      previousFocus = document.activeElement as HTMLElement | null
      if (auth.isLoggedIn) {
        void creation.refreshTasks()
      }
      await nextTick()
      closeBtnRef.value?.focus()
    } else {
      window.removeEventListener('keydown', onWindowKeydown)
      if (previousFocus) {
        previousFocus.focus()
        previousFocus = null
      }
    }
  }
)

onBeforeUnmount(() => window.removeEventListener('keydown', onWindowKeydown))

function statusMeta(status: ApiTaskView['status']): {
  label: string
  tone: 'info' | 'warning' | 'success' | 'danger' | 'neutral'
  costVerb: string
} {
  switch (status) {
    case 'QUEUED':
      return { label: '排队中', tone: 'warning', costVerb: '冻结' }
    case 'SUBMITTING':
    case 'RUNNING':
    case 'DELIVERING':
      return { label: '生成中', tone: 'info', costVerb: '冻结' }
    case 'UNKNOWN':
      return { label: '核对中', tone: 'warning', costVerb: '冻结' }
    case 'SUCCEEDED':
      return { label: '已交付', tone: 'success', costVerb: '消费' }
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral', costVerb: '返还' }
    case 'FAILED':
      return { label: '已返还', tone: 'danger', costVerb: '返还' }
  }
}

function openTask(task: ApiTaskView): void {
  emit('close')
  if (task.batchId) {
    void router.push(`/batches/${encodeURIComponent(task.batchId)}`)
    return
  }
  if (task.status === 'SUCCEEDED' && task.assets[0]?.assetId) {
    void router.push({ path: `/works/${task.assets[0].assetId}`, query: { fromTask: task.taskId } })
    return
  }
  creation.activeTaskId = task.taskId
  void router.push({ path: '/create', query: { task: task.taskId } })
}

function openTaskCenter(): void {
  emit('close')
  void router.push('/library')
}

function requestLogin(): void {
  emit('close')
  ui.openLoginModal('登录后查看你的实时任务动态与算力结算。')
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="drawer-backdrop"
      role="dialog"
      aria-modal="true"
      aria-labelledby="task-drawer-title"
      @click.self="emit('close')"
      @keydown.esc="emit('close')"
    >
      <aside class="drawer-sheet">
        <header class="drawer-head">
          <div>
            <h2 id="task-drawer-title">任务动态</h2>
            <p class="drawer-scope">
              <template v-if="auth.isLoggedIn">
                最近 50 条任务 · {{ activeCount }} 项处理中
              </template>
              <template v-else>
                实时查看排队、生成与算力返还状态
              </template>
            </p>
          </div>
          <div class="drawer-head-actions">
            <button
              v-if="auth.isLoggedIn"
              type="button"
              class="drawer-icon-btn"
              :disabled="creation.tasksLoading"
              aria-label="刷新任务动态"
              title="刷新任务动态"
              @click="creation.refreshTasks()"
            >
              <PhArrowsClockwise :size="18" :class="{ 'icon-spin': creation.tasksLoading }" />
            </button>
            <button
              ref="closeBtnRef"
              type="button"
              class="drawer-icon-btn"
              aria-label="关闭任务动态"
              @click="emit('close')"
            >
              <PhX :size="18" />
            </button>
          </div>
        </header>

        <div class="drawer-body">
          <div v-if="!auth.isLoggedIn" class="drawer-empty">
            <p>登录后可在此追踪进行中的单图与批量任务，无需离开当前画布。</p>
            <button type="button" class="btn btn-primary btn-block" @click="requestLogin">
              登录查看任务动态
            </button>
          </div>

          <div v-else-if="creation.tasksError && !orderedTasks.length" class="notice-banner danger" role="alert">
            <span>{{ creation.tasksError }}</span>
            <button type="button" class="btn btn-secondary btn-sm" @click="creation.refreshTasks()">重试</button>
          </div>

          <div v-else-if="creation.tasksLoading && !orderedTasks.length" class="drawer-skeletons" role="status" aria-label="正在加载任务动态">
            <div v-for="n in 4" :key="n" class="drawer-skeleton-row">
              <span class="skeleton drawer-sk-thumb" />
              <div class="drawer-sk-lines">
                <span class="skeleton drawer-sk-title" />
                <span class="skeleton drawer-sk-sub" />
              </div>
            </div>
          </div>

          <div v-else-if="!orderedTasks.length" class="drawer-empty">
            <p>当前没有近期创作任务。去工作台描述你的画面，进度会同步显示在这里。</p>
            <RouterLink to="/create" class="btn btn-primary btn-block" @click="emit('close')">
              前往创作工作台
              <PhArrowRight :size="15" />
            </RouterLink>
          </div>

          <ul v-else class="activity-list">
            <li v-for="task in orderedTasks" :key="task.taskId">
              <button type="button" class="activity-row" @click="openTask(task)">
                <span class="activity-thumb">
                  <PrivateImage
                    v-if="task.status === 'SUCCEEDED' && task.assets[0]?.assetId"
                    :asset-id="task.assets[0].assetId"
                    :alt="formatTaskDisplayTitle(task)"
                    fit="cover"
                    compact
                  />
                  <span v-else class="activity-swatch" :class="statusMeta(task.status).tone" aria-hidden="true">
                    <PhSparkle v-if="task.status === 'RUNNING' || task.status === 'SUBMITTING' || task.status === 'DELIVERING'" :size="20" />
                    <PhClockCountdown v-else-if="task.status === 'QUEUED'" :size="20" />
                    <PhWarningCircle v-else-if="task.status === 'UNKNOWN'" :size="20" />
                    <PhXCircle v-else :size="20" />
                  </span>
                </span>

                <span class="activity-copy">
                  <strong class="activity-title">{{ formatTaskDisplayTitle(task) }}</strong>
                  <span class="activity-meta tabular-nums">
                    {{ statusMeta(task.status).costVerb }} {{ task.costCredits }} 点 · {{ formatLocalDateTime(task.createdAt) }}
                  </span>
                </span>

                <span class="status-badge" :class="statusMeta(task.status).tone">
                  {{ statusMeta(task.status).label }}
                </span>
              </button>
            </li>
          </ul>
        </div>

        <footer class="drawer-foot">
          <button type="button" class="btn btn-secondary btn-block" @click="openTaskCenter">
            打开任务看板
            <PhArrowRight :size="16" />
          </button>
        </footer>
      </aside>
    </div>
  </Teleport>
</template>

<style scoped>
.drawer-backdrop {
  position: fixed;
  inset: 0;
  z-index: var(--z-drawer);
  background: rgba(24, 24, 27, 0.36);
  backdrop-filter: blur(4px);
  -webkit-backdrop-filter: blur(4px);
  display: flex;
  justify-content: flex-end;
  animation: fade-in 150ms var(--ease-out);
}

@media (prefers-reduced-transparency: reduce) {
  .drawer-backdrop {
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
  }
}

.drawer-sheet {
  width: min(420px, 100%);
  height: 100%;
  background: var(--bg-surface);
  color: var(--text-primary);
  border-left: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-modal);
  display: flex;
  flex-direction: column;
  animation: drawer-slide 220ms var(--ease-out);
}

@keyframes drawer-slide {
  from { transform: translateX(28px); opacity: 0.4; }
  to { transform: translateX(0); opacity: 1; }
}

.drawer-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 20px 22px 16px;
  border-bottom: 1px solid var(--border-subtle);
}

.drawer-head h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 650;
}

.drawer-scope {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
}

.drawer-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.drawer-icon-btn {
  width: 36px;
  height: 36px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--bg-subtle);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background-color var(--transition-fast), color var(--transition-fast);
}

.drawer-icon-btn:hover:not(:disabled) {
  background: var(--bg-muted);
  color: var(--text-primary);
}

.drawer-body {
  flex: 1;
  overflow-y: auto;
  padding: 12px 22px;
}

.drawer-empty {
  padding: 36px 8px;
  display: grid;
  gap: 16px;
  color: var(--text-secondary);
  line-height: 1.65;
}

.drawer-empty p {
  margin: 0;
}

.activity-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.activity-list li + li {
  border-top: 1px solid var(--border-subtle);
}

.activity-row {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 13px 4px;
  border: 0;
  background: transparent;
  text-align: left;
  border-radius: var(--radius-md);
  transition: background-color var(--transition-fast);
}

.activity-row:hover {
  background: var(--bg-subtle);
}

.activity-thumb {
  width: 50px;
  height: 50px;
  border-radius: 10px;
  overflow: hidden;
  flex-shrink: 0;
  background: var(--bg-subtle);
}

.activity-swatch {
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
}

.activity-swatch.info { color: var(--tone-info-text); background: var(--tone-info-bg); }
.activity-swatch.warning { color: var(--tone-warning-text); background: var(--tone-warning-bg); }
.activity-swatch.danger { color: var(--tone-danger-text); background: var(--tone-danger-bg); }
.activity-swatch.neutral { color: var(--text-muted); background: var(--bg-subtle); }

.activity-copy {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.activity-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.activity-meta {
  font-size: 12px;
  color: var(--text-muted);
}

.drawer-skeletons {
  display: grid;
  gap: 14px;
  padding: 12px 0;
}

.drawer-skeleton-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.drawer-sk-thumb {
  width: 50px;
  height: 50px;
  border-radius: 10px;
  flex-shrink: 0;
}

.drawer-sk-lines {
  flex: 1;
  display: grid;
  gap: 8px;
}

.drawer-sk-title { height: 14px; width: 70%; }
.drawer-sk-sub { height: 11px; width: 46%; }

.drawer-foot {
  padding: 16px 22px 20px;
  border-top: 1px solid var(--border-subtle);
}
</style>
