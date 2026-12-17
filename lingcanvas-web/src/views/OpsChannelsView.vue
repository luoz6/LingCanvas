<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PhArrowsClockwise } from '@phosphor-icons/vue'
import {
  fetchOpsChannels, fetchOpsIdentity, submitChannelCommand,
  type OpsChannels, type OpsChannel, type OpsChannelCommand, type OpsModelPrice
} from '@/api/ops'
import { ApiError } from '@/api/http'
import ConfirmModal from '@/components/ConfirmModal.vue'
import { useAuthStore } from '@/stores/auth'
import { useUiStore } from '@/stores/ui'
import { createIdempotencyKey, formatLocalDateTime } from '@/utils/format'
import { formatApiErrorMessage } from '@/utils/errorMap'

type Editor = { kind: 'channel'; target: OpsChannel } | { kind: 'price'; target: OpsModelPrice }
const MAX_PRICE = Math.floor(Number.MAX_SAFE_INTEGER / 6)
const auth = useAuthStore()
const ui = useUiStore()
const listing = ref<OpsChannels | null>(null)
const operator = ref(false), forbidden = ref(false), loading = ref(false)
const error = ref(''), notice = ref(''), commandError = ref('')
const editor = ref<Editor | null>(null)
const dialogOpen = ref(false)
const pending = ref<{ command: OpsChannelCommand; key: string } | null>(null)
const reason = ref('')
const limit = ref<number | ''>('')
const enabled = ref(false)
const price = ref<number | ''>('')
const sending = ref(false)
let reading: AbortController | undefined
let writing: AbortController | undefined

const canEdit = computed(() => operator.value && listing.value?.writesEnabled && !pending.value)
const description = computed(() => {
  if (pending.value) return '上次提交结果待核对，可按原请求号重试。'
  const current = editor.value
  if (current?.kind === 'channel') return `当前上限 ${current.target.hardLimit}，版本 ${current.target.version}。暂停和降限只影响后续领取。`
  return `当前每张 ${current?.target.costCredits} 点，版本 ${current?.target.version}。已受理任务继续按原报价结算。`
})
const date = (value: string | null) => value ? formatLocalDateTime(value) : '暂无'
const breakerLabels: Record<string, string> = { CLOSED: '正常', OPEN: '熔断中', HALF_OPEN: '探测中' }
const money = new Intl.NumberFormat('zh-CN',{ style: 'currency', currency: 'CNY', maximumFractionDigits: 6 })

function reset(): void {
  reading?.abort()
  writing?.abort()
  reading = undefined
  writing = undefined
  listing.value = null
  operator.value = false
  forbidden.value = false
  loading.value = false
  sending.value = false
  editor.value = null
  dialogOpen.value = false
  pending.value = null
  error.value = notice.value = commandError.value = reason.value = ''
}

async function load(): Promise<void> {
  const session = auth.session
  if (!session || loading.value) return
  const current = new AbortController()
  reading = current
  loading.value = true
  error.value = ''
  try {
    const [channels, identity] = await Promise.all([fetchOpsChannels(current.signal), fetchOpsIdentity(current.signal)])
    if (reading !== current || auth.session !== session) return
    listing.value = channels
    operator.value = identity.roles.some(grant => grant.role === 'OPERATOR')
    forbidden.value = false
  } catch (cause) {
    if (reading !== current || auth.session !== session) return
    current.abort()
    listing.value = null
    operator.value = false
    forbidden.value = cause instanceof ApiError && cause.status === 403
    if (forbidden.value) {
      editor.value = null
      dialogOpen.value = false
      pending.value = null
    } else {
      error.value = formatApiErrorMessage(cause,'暂时无法读取渠道配置。')
    }
  } finally {
    if (reading === current) {
      reading = undefined
      loading.value = false
    }
  }
}

function open(next: Editor): void {
  if (!canEdit.value) return
  reason.value = commandError.value = notice.value = ''
  editor.value = next
  dialogOpen.value = true
  if (next.kind === 'channel') {
    limit.value = next.target.hardLimit
    enabled.value = next.target.status === 'ACTIVE'
  } else {
    price.value = next.target.costCredits
  }
}

function close(): void {
  if (sending.value) return
  dialogOpen.value = false
  if (!pending.value) editor.value = null
}

function commandFor(current: Editor): OpsChannelCommand | null {
  const explanation = reason.value.trim()
  if (explanation.length < 2 || explanation.length > 200) return null
  if (current.kind === 'channel') {
    const hardLimit = limit.value
    if (typeof hardLimit !== 'number' || !Number.isInteger(hardLimit) || hardLimit < 1 || hardLimit > current.target.physicalSlots) return null
    return { kind: 'channel', id: current.target.providerId,
      input: { version: current.target.version, reason: explanation, enabled: enabled.value, hardLimit } }
  }
  const costCredits = price.value
  if (typeof costCredits !== 'number' || !Number.isSafeInteger(costCredits) || costCredits < 1 || costCredits > MAX_PRICE) return null
  return { kind: 'price', id: current.target.modelId, input: { version: current.target.version, reason: explanation, costCredits } }
}

async function save(): Promise<void> {
  if (!auth.session || !editor.value || sending.value) return
  if (!pending.value) {
    const command = commandFor(editor.value)
    if (!command) {
      commandError.value = '请填写 2 至 200 字的操作理由及有效的整数数值。'
      return
    }
    pending.value = { command, key: createIdempotencyKey('OPS') }
  }
  const snapshot = pending.value
  const current = new AbortController()
  writing = current
  sending.value = true
  commandError.value = ''
  let refresh = false
  try {
    const result = await submitChannelCommand(snapshot.command,snapshot.key,current.signal)
    if (writing !== current) return
    notice.value = snapshot.command.kind === 'channel' ? `渠道配置已更新至版本 ${result.version}。` : `已发布报价版本 ${result.version}。`
    pending.value = null
    editor.value = null
    dialogOpen.value = false
    refresh = true
  } catch (cause) {
    if (writing !== current) return
    const message = formatApiErrorMessage(cause,'暂时无法确认操作结果，可按原请求重试。')
    if (cause instanceof ApiError && ([400,403,404,409].includes(cause.status) || cause.code === 'OPS_WRITES_DISABLED')) {
      notice.value = message
      pending.value = null
      editor.value = null
      dialogOpen.value = false
      refresh = true
    } else {
      commandError.value = message
    }
  } finally {
    if (writing === current) {
      writing = undefined
      sending.value = false
      if (refresh) void load()
    }
  }
}

onMounted(() => {
  watch(() => auth.session, session => {
    reset()
    if (session) void load()
  }, { immediate: true, flush: 'sync' })
})
onBeforeUnmount(reset)
</script>

<template>
  <main class="page-container channels">
    <header class="page-header page-head">
      <h1 class="page-title">渠道管理</h1>
      <button v-if="auth.isLoggedIn && !forbidden" type="button" class="btn btn-secondary" :disabled="loading || sending"
        @click="load()"><PhArrowsClockwise :size="16" aria-hidden="true" />刷新配置</button>
    </header>
    <section v-if="!auth.isLoggedIn || forbidden" class="panel centered">
      <h2>{{ forbidden ? '当前账号没有渠道查看权限' : '请登录后查看渠道' }}</h2>
      <button v-if="!auth.isLoggedIn" type="button" class="btn btn-primary"
        @click="ui.openLoginModal('登录后查看渠道配置。')">登录</button>
      <button v-else type="button" class="btn btn-secondary" :disabled="loading" @click="load()">重新检查权限</button>
    </section>
    <template v-else>
      <p v-if="notice" class="notice-banner info" role="status">{{ notice }}</p>
      <p v-if="error" class="notice-banner danger" role="alert">{{ error }}</p>
      <div v-if="pending && !dialogOpen" class="notice-banner warning">
        <span>有一笔运营操作待核对。</span>
        <button type="button" class="btn btn-secondary btn-sm" @click="dialogOpen = true">按原请求重试</button>
      </div>
      <p v-if="loading && !listing" class="panel centered" role="status">正在读取渠道配置…</p>
      <template v-if="listing">
        <p v-if="!listing.writesEnabled" class="notice-banner info">运营写入已关闭，当前为只读模式。</p>
        <section class="channel-grid" aria-label="渠道状态">
          <article v-for="item in listing.items" :key="item.providerId" class="panel channel">
            <div class="channel-head">
              <h2>{{ item.name }}</h2>
              <span class="status-badge" :class="item.adapterAvailable && item.status === 'ACTIVE' ? 'success' : 'neutral'">
                {{ item.status !== 'ACTIVE' ? '已暂停' : item.adapterAvailable ? '已启用' : '适配器未启用' }}
              </span>
            </div>
            <dl class="slot-grid">
              <div><dt>并发上限</dt><dd>{{ item.hardLimit }}<small> / {{ item.physicalSlots }} 槽</small></dd></div>
              <div><dt>当前窗口</dt><dd>{{ item.currentLimit }}</dd></div>
              <div><dt>执行占用</dt><dd>{{ item.occupied }}</dd></div>
              <div><dt>隔离占用</dt><dd>{{ item.isolated }}</dd></div>
            </dl>
            <dl class="channel-facts">
              <div><dt>当日剩余预算（UTC+8）</dt><dd>{{ item.remainingBudgetMicros === null ? '不适用' : money.format(item.remainingBudgetMicros / 1_000_000) }}</dd></div>
              <div><dt>最近完成尝试</dt><dd>{{ date(item.lastSampleAt) }}</dd></div>
              <div v-if="item.adaptive"><dt>自适应冷却截止</dt><dd>{{ date(item.cooldownUntil) }}</dd></div>
              <div v-if="item.breaker"><dt>熔断状态</dt><dd>{{ breakerLabels[item.breaker] || item.breaker }}</dd></div>
              <div v-if="item.breakerOpenUntil"><dt>熔断冷却截止</dt><dd>{{ date(item.breakerOpenUntil) }}</dd></div>
            </dl>
            <button v-if="canEdit" type="button" class="btn btn-secondary btn-sm"
              :disabled="loading || item.physicalSlots === 0" @click="open({ kind: 'channel', target: item })">调整渠道</button>
          </article>
        </section>
        <section class="panel price-panel">
          <h2>模型报价</h2>
          <p v-if="!listing.models.length">暂无可用报价</p>
          <ul class="prices">
            <li v-for="item in listing.models" :key="item.modelId">
              <div><strong>{{ item.name }}</strong><p>模型 {{ item.modelId }} · 版本 {{ item.version }}</p></div>
              <strong class="tabular-nums">{{ item.costCredits }} 点／张</strong>
              <button v-if="canEdit" type="button" class="btn btn-secondary btn-sm" :disabled="loading"
                @click="open({ kind: 'price', target: item })">发布新报价</button>
            </li>
          </ul>
        </section>
      </template>
    </template>
    <ConfirmModal :open="dialogOpen" :title="editor?.kind === 'channel' ? '调整渠道配置' : '发布新报价'"
      :message="description" :confirm-label="pending ? '按原请求重试' : '确认提交'" :loading="sending"
      @confirm="save" @cancel="close">
      <div v-if="editor && !pending" class="editor-fields">
        <strong>{{ editor.target.name }}</strong>
        <template v-if="editor.kind === 'channel'">
          <label class="check"><input v-model="enabled" type="checkbox" />允许领取新任务</label>
          <label>并发上限<input v-model.number="limit" type="number" min="1" :max="editor.target.physicalSlots" /></label>
        </template>
        <label v-else>每张点数<input v-model.number="price" type="number" min="1" :max="MAX_PRICE" /></label>
        <label>操作理由<textarea v-model="reason" rows="3" maxlength="200" /></label>
      </div>
      <p v-if="commandError" class="notice-banner warning" role="alert">{{ commandError }}</p>
    </ConfirmModal>
  </main>
</template>

<style scoped>
.channels { max-width: 1100px; }
.page-head, .channel-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0.75rem; }
.channels h2 { margin: 0; font-size: 1.1rem; }
.centered { padding: 2rem 1rem; text-align: center; }
.centered button { margin-top: 1rem; }
.notice-banner { margin-bottom: 0.85rem; }
.channel-grid { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 1rem; }
.channel, .price-panel { padding: 1.15rem 1.25rem; }
.slot-grid { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 0.6rem; margin: 0.95rem 0; }
.slot-grid dt, .channel-facts dt, .prices p { color: var(--text-secondary); font-size: 0.8rem; }
.slot-grid dd { margin: 0.2rem 0 0; font-size: 1.35rem; font-weight: 650; }
.slot-grid small { color: var(--text-secondary); font-weight: 400; font-size: 0.75rem; white-space: nowrap; }
.channel-facts { border-top: 1px solid var(--border-subtle); padding-top: 0.7rem; }
.channel-facts div { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 0.2rem 0.75rem; margin-bottom: 0.45rem; }
.channel-facts dd { margin: 0; font-size: 0.85rem; }
.price-panel { margin-top: 1rem; }
.prices { list-style: none; padding: 0; margin: 0.6rem 0 0; }
.prices li { display: flex; flex-wrap: wrap; align-items: center; padding: 0.75rem 0; gap: 0.65rem 1rem; border-top: 1px solid var(--border-subtle); }
.prices li div { flex: 1; min-width: min(100%,10rem); }
.prices p { margin: 0.2rem 0 0; }
.editor-fields { display: grid; gap: 0.65rem; margin-bottom: 0.75rem; }
.editor-fields label { display: grid; gap: 0.35rem; font-size: 0.85rem; }
.editor-fields .check { display: flex; gap: 0.45rem; align-items: center; }
.editor-fields input[type=number], .editor-fields textarea { font: inherit; min-height: 2.4rem; padding: 0.4rem 0.6rem; border-radius: var(--radius-sm); border: 1px solid var(--border-strong); }
@media (max-width: 760px) {
  .channel-grid { grid-template-columns: minmax(0,1fr); }
}
@media (max-width: 400px) {
  .slot-grid { grid-template-columns: repeat(2,minmax(0,1fr)); }
}
</style>
