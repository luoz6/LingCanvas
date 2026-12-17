import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import type { OpsOverview } from '@/api/ops'
import { useAuthStore } from '@/stores/auth'
import OpsOverviewView from '@/views/OpsOverviewView.vue'

const snapshot: OpsOverview = {
  asOf: '2026-03-02T00:15:00Z', timezone: 'UTC+08:00',
  from: '2026-03-01T16:00:00Z', to: '2026-03-02T16:00:00Z',
  costFromDay: '2026-03-02', costToDayExclusive: '2026-03-03',
  accepted: 21, succeeded: 17, failed: 1, queued: null, waitP95Ms: null, waitSamples: 0,
  unclaimed: 2, missingTerminalTime: 1, frozenCredits: 7, confirmedCostMicros: 8,
  reservedCostMicros: 14, unavailableMetrics: ['queued']
}
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status })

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
  return { signIn, mountPage: () => mount(OpsOverviewView, { global: { plugins: [pinia] } }) }
}

afterEach(() => {
  vi.restoreAllMocks()
  vi.useRealTimers()
})

it('shows empty samples and unavailable metrics separately, then clears the report on revocation', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(false)
  const { mountPage } = setup()
  const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(json(snapshot))
    .mockResolvedValueOnce(json({ providers: [], models: [] }))
    .mockResolvedValueOnce(json({ code: 'OPS_FORBIDDEN' }, 403))
  const wrapper = mountPage()
  await flushPromises()
  expect(wrapper.text()).toContain('暂无数据')
  expect(wrapper.text()).toContain('暂不可用')
  expect(wrapper.text()).toContain('0.000014')
  expect(wrapper.text()).toContain('历史终态时间缺失 1 项')
  vi.advanceTimersByTime(30_000)
  await flushPromises()
  expect(fetch).toHaveBeenCalledTimes(3)
  expect(wrapper.text()).toContain('当前账号没有看板权限')
  expect(wrapper.text()).not.toContain('0.000014')
  expect(wrapper.find('.ops-filters').exists()).toBe(false)
  wrapper.unmount()
})

it('applies an inclusive local date filter and discards the previous account response', async () => {
  const { signIn, mountPage } = setup()
  let resolveOld!: (response: Response) => void
  const first = new Promise<Response>(resolve => { resolveOld = resolve })
  const fetch = vi.spyOn(globalThis,'fetch').mockReturnValueOnce(first)
    .mockResolvedValueOnce(json({ providers: [], models: [] }))
    .mockResolvedValueOnce(json(snapshot))
    .mockResolvedValueOnce(json({ providers: [{ id: '403', name: '备用演示' }], models: [{ id: '301', name: '插画' }] }))
    .mockResolvedValueOnce(json({ ...snapshot, channel: { attempts: 4, succeeded: 3, failed: 1, executionP95Ms: 93, breaker: 'CLOSED' } }))
  const wrapper = mountPage()
  signIn('32')
  expect(fetch.mock.calls[0][1]?.signal?.aborted).toBe(true)
  await flushPromises()
  resolveOld(json({ ...snapshot, confirmedCostMicros: 999_999 }))
  await flushPromises()
  expect(wrapper.text()).not.toContain('0.999999')
  const dates = wrapper.findAll('input[type=date]')
  await dates[0].setValue('2026-03-02')
  await dates[1].setValue('2026-03-02')
  await wrapper.findAll('select')[0].setValue('403')
  await wrapper.findAll('select')[1].setValue('301')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  const url = new URL(String(fetch.mock.calls[4][0]), 'http://local')
  expect(url.searchParams.get('from')).toBe('2026-03-01T16:00:00.000Z')
  expect(url.searchParams.get('to')).toBe('2026-03-02T16:00:00.000Z')
  expect(url.searchParams.get('providerId')).toBe('403')
  expect(url.searchParams.get('modelId')).toBe('301')
  expect(wrapper.text()).toContain('尝试成功')
  expect(wrapper.text()).not.toContain('成功交付')
  wrapper.unmount()
})
