import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import OpsDiagnosticsView from '@/views/OpsDiagnosticsView.vue'

const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status })
const task = {
  taskId: '9007199254743989', batchId: '9007199254743977', modelId: '302', providerId: '402',
  status: 'FAILED', costCredits: 8, createdAt: '2026-12-17T06:00:00Z',
  terminalAt: '2026-12-17T06:15:00Z', publicFailureCode: 'DELIVERY_FAILED', deliveryStatus: 'DELIVERY_FAILED'
}
const detail = {
  task, decision: null, attempts: [{
    attemptId: '9007199254744089', attemptNo: 1, providerId: '402', status: 'FAILED',
    createdAt: task.createdAt, updatedAt: task.terminalAt, authorizedAt: task.createdAt, nextCheckAt: null,
    slotStatus: null, costStatus: 'PENDING_REVIEW', budgetDay: '2026-12-17', estimatedCostMicros: 140000, actualCostMicros: null
  }],
  ledgerActions: [{ action: 'RELEASE', deltaAvailable: 8, deltaFrozen: -8, deltaConsumed: 0, createdAt: task.terminalAt }]
}

function setup() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  const signIn = (userId: string) => {
    auth.session = { userId, token: userId, code: 'test', mobile: '19900000001', maskedLabel: userId }
  }
  signIn('31')
  configureHttpAuth({
    getCredentials: () => auth.session && { code: auth.session.code, token: auth.session.token },
    onUnauthorized: vi.fn()
  })
  return { signIn, mountPage: (section: 'tasks' | 'audit') => mount(OpsDiagnosticsView, { props: { section }, global: { plugins: [pinia] } }) }
}

afterEach(() => vi.restoreAllMocks())

it('opens the selected task and keeps pending cost and ledger actions distinct', async () => {
  const { mountPage } = setup()
  const request = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(json({ items: [task], nextCursor: 'next' }))
    .mockResolvedValueOnce(json({ providers: [{ id: '403', name: '备用演示' }], models: [] }))
    .mockResolvedValueOnce(json(detail))
    .mockResolvedValueOnce(json({ items: [], nextCursor: null }))
  const page = mountPage('tasks')
  await flushPromises()
  expect(page.findAll('select')[1].text()).toContain('备用演示')
  await page.get('.result button').trigger('click')
  await flushPromises()
  expect(request.mock.calls[2][0]).toBe(`/api/ops/tasks/${task.taskId}`)
  expect(page.text()).toContain('待核对')
  expect(page.text()).toContain('返还')
  expect(page.text()).toContain('暂无记录')
  await page.get('.more').trigger('click')
  await flushPromises()
  expect(String(request.mock.calls[3][0])).toContain('cursor=next')
  expect(page.findAll('.results li')).toHaveLength(1)
  page.unmount()
})

it('discards the prior-account audit response and hides results on a role denial', async () => {
  const { mountPage, signIn } = setup()
  let reply!: (value: Response) => void
  const prior = new Promise<Response>((resolve) => { reply = resolve })
  const request = vi.spyOn(globalThis,'fetch').mockReturnValueOnce(prior)
    .mockResolvedValueOnce(json({ code: 'OPS_FORBIDDEN' },403))
  const page = mountPage('audit')
  signIn('32')
  expect(request.mock.calls[0][1]?.signal?.aborted).toBe(true)
  reply(json({ items: [{ auditId: '9', reason: 'prior account' }], nextCursor: null }))
  await flushPromises()
  expect(page.text()).toContain('当前账号没有访问权限')
  expect(page.text()).not.toContain('prior account')
  page.unmount()
})
