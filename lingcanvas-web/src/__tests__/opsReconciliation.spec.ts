import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import OpsReconciliationView from '@/views/OpsReconciliationView.vue'

const item = (id: string, version: number) => ({
  id, version, kind: 'OUTBOX_FAILED', status: 'OPEN', source: 'CREATION', businessId: id,
  evidence: { eventState: 'FAILED' }, createdAt: '2026-03-02T00:00:00Z'
})
const first = item('1', 4), second = item('2', 8)
const json = (body: unknown) => new Response(JSON.stringify(body), { status: 200 })

afterEach(() => vi.restoreAllMocks())

it('locks out previous actions during detail loading and binds the command to the displayed case version', async () => {
  const pinia = createPinia()
  setActivePinia(pinia)
  useAuthStore().session = { userId: '99', token: 'fixture', code: 'fixture', mobile: '19900000001', maskedLabel: 'fixture' }
  configureHttpAuth({ getCredentials: () => ({ code: 'fixture', token: 'fixture' }), onUnauthorized: vi.fn() })
  let finish!: (response: Response) => void
  const delayed = new Promise<Response>(resolve => { finish = resolve })
  const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    const path = String(input)
    if (init?.method === 'POST') return json({ caseId: '2', status: 'MANUAL', version: 9 })
    if (path.endsWith('/1')) return json({ item: first, history: [] })
    if (path.endsWith('/2')) return (await delayed).clone()
    return json({ items: [first, second], nextCursor: null, writesEnabled: true, rechecksEnabled: false })
  })
  const page = mount(OpsReconciliationView, { global: { plugins: [pinia] } })
  await flushPromises()
  const button = (label: string) => page.findAll('button').find(candidate => candidate.text() === label)
  await page.findAll('.case-row button')[0].trigger('click')
  await flushPromises()
  expect(button('发起复查')?.attributes('disabled')).toBeDefined()
  await page.findAll('.case-row button')[1].trigger('click')
  expect(button('转人工处理')).toBeUndefined()
  finish(json({ item: second, history: [] }))
  await flushPromises()
  await button('转人工处理')!.trigger('click')
  await page.get('textarea').setValue('核对第二条消息')
  await page.get('form.command').trigger('submit')
  await flushPromises()
  const command = fetch.mock.calls.filter(([, init]) => init?.method === 'POST')
  expect(command).toHaveLength(1)
  expect(command[0][0]).toBe('/api/ops/discrepancies/2/escalate')
  expect(JSON.parse(String(command[0][1]?.body))).toEqual({ version: 8, reason: '核对第二条消息' })
  page.unmount()
})
