<script setup lang="ts">
import { PhArrowUpRight, PhBell, PhCheck } from '@phosphor-icons/vue'
import type { InboxMessage } from '@/api/inbox'
import { useAuthStore } from '@/stores/auth'
import { useInboxStore } from '@/stores/inbox'
import { useUiStore } from '@/stores/ui'
import { formatLocalDateTime } from '@/utils/format'

const auth = useAuthStore()
const inbox = useInboxStore()
const ui = useUiStore()

function destination(message: InboxMessage) {
  const { type,id } = message.target
  switch (type) {
    case 'TASK': return { path: '/create', query: { task: id } }
    case 'BATCH': return { name: 'batch-detail', params: { batchId: id } }
    case 'ASSET': return { name: 'work-detail', params: { assetId: id } }
    case 'ORDER': return { path: '/credits', query: { tab: 'ledger' } }
  }
}
</script>

<template>
  <main class="page-container inbox">
    <header class="inbox-heading">
      <h1 class="page-title">消息</h1>
      <p v-if="auth.isLoggedIn" class="inbox-unread" aria-live="polite">{{ inbox.unreadCount }} 条未读</p>
    </header>
    <section v-if="!auth.isLoggedIn" class="panel inbox-empty">
      <PhBell :size="26" />
      <p>登录后查看创作、算力和审核消息。</p>
      <button type="button" class="btn btn-primary" @click="ui.openLoginModal('登录后可查看站内消息。')">登录</button>
    </section>
    <template v-else>
      <div class="inbox-filters" role="group" aria-label="筛选消息">
        <button type="button" class="btn btn-ghost" :aria-pressed="!inbox.unreadOnly" @click="inbox.filter(false)">全部</button>
        <button type="button" class="btn btn-ghost" :aria-pressed="inbox.unreadOnly" @click="inbox.filter(true)">未读</button>
      </div>
      <p v-if="inbox.error" class="notice-banner warning" role="alert">
        {{ inbox.error }} <button type="button" class="btn btn-secondary btn-sm" @click="inbox.load()">重试</button>
      </p>
      <p v-if="inbox.loading && !inbox.items.length" class="inbox-empty" role="status">正在读取消息…</p>
      <p v-else-if="!inbox.items.length && !inbox.error" class="inbox-empty">
        {{ inbox.unreadOnly ? '暂无未读消息。' : '暂无消息。' }}
      </p>
      <ul v-if="inbox.items.length" class="inbox-list">
        <li v-for="message in inbox.items" :key="message.messageId" class="inbox-row">
          <div class="inbox-content">
            <div class="inbox-title">
              <span v-if="!message.readAt" class="unread-dot" role="img" aria-label="未读" />
              <RouterLink :to="destination(message)" @click="inbox.markRead(message)">
                {{ message.title }} <PhArrowUpRight :size="14" aria-hidden="true" />
              </RouterLink>
            </div>
            <time :datetime="message.createdAt">{{ formatLocalDateTime(message.createdAt) }}</time>
          </div>
          <button v-if="!message.readAt" type="button" class="btn btn-ghost btn-sm mark-read"
            :disabled="!!inbox.reading" @click="inbox.markRead(message)">
            <PhCheck :size="15" aria-hidden="true" /> 标为已读
          </button>
        </li>
      </ul>
      <div v-if="inbox.nextCursor" class="inbox-more">
        <button type="button" class="btn btn-secondary" :disabled="inbox.loading" @click="inbox.load(true)">
          {{ inbox.loading ? '加载中…' : '加载更多' }}
        </button>
      </div>
    </template>
  </main>
</template>

<style scoped>
.inbox { max-width: 860px; }
.inbox-heading { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; margin-bottom: 18px; }
.inbox-unread, time { color: var(--text-secondary); font-size: 13px; }
.inbox-filters { display: flex; gap: 4px; border-bottom: 1px solid var(--border-subtle); }
.inbox-filters button[aria-pressed="true"] { color: var(--brand-primary); box-shadow: inset 0 -2px var(--brand-primary); }
.inbox-list { list-style: none; padding: 0; margin: 0; }
.inbox-row { display: flex; align-items: center; justify-content: space-between; gap: 12px;
  min-height: 74px; padding: 12px 10px; border-radius: 10px; border-bottom: 1px solid var(--border-subtle);
  transition: background-color var(--transition-fast); }
.inbox-row:hover { background: var(--bg-subtle); }
.inbox-content { min-width: 0; }
.inbox-title { display: flex; align-items: center; gap: 8px; font-weight: 600; margin-bottom: 2px; }
.inbox-title a { overflow-wrap: anywhere; }
.inbox-title a:hover { text-decoration: underline; }
.inbox-title svg { vertical-align: middle; color: var(--text-secondary); }
.unread-dot { background: var(--brand-primary); width: 7px; height: 7px; border-radius: 50%; flex: none; }
.mark-read { white-space: nowrap; min-height: 40px; }
.inbox-empty { padding: 32px 14px; color: var(--text-secondary); text-align: center; }
.inbox-more { margin-top: 20px; text-align: center; }
</style>
