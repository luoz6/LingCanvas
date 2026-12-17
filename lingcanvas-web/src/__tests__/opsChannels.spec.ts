import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import OpsChannelsView from '@/views/OpsChannelsView.vue'

const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status })
const channel = {
  providerId: '401', name: '本地演示', status: 'ACTIVE', version: 1, physicalSlots: 2, hardLimit: 2,
  currentLimit: 2, occupied: 1, isolated: 0, adapterAvailable: true, adaptive: false,
  breaker: null, cooldownUntil: null, remainingBudgetMicros: null, lastSampleAt: null
}
const price = { modelId: '301', name: '演示模型', version: 1, costCredits: 10 }

function setup() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.session = { userId: '31', token: 'test', code: 'test', mobile: '19900000001', maskedLabel: '31' }
  configureHttpAuth({
    getCredentials: () => auth.session && { code: auth.session.code, token: auth.session.token },
    onUnauthorized: vi.fn()
  })
  return () => mount(OpsChannelsView,{ global: { plugins: [pinia] }, attachTo: document.body })
}

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

it.each([false,true])('requires OPERATOR and enabled writes to display editing controls', async (flagOn) => {
  const mountPage = setup()
  const roles = ['VIEWER',...(flagOn ? [] : ['OPERATOR'])]
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url) => String(url) === '/api/ops/me'
    ? json({ roles: roles.map(role => ({ role })) })
    : json({ items: [channel], models: [price], writesEnabled: flagOn }))
  const page = mountPage()
  await flushPromises()
  expect(page.text()).toContain('当前窗口')
  expect(page.text()).not.toContain('调整渠道')
  expect(page.text()).not.toContain('发布新报价')
  page.unmount()
})

it('preserves the exact price input and key if the first response is lost', async () => {
  const mountPage = setup()
  const sends: RequestInit[] = []
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url, init) => {
    if (String(url) === '/api/ops/me') return json({ roles: [{ role: 'VIEWER' },{ role: 'OPERATOR' }] })
    if (String(url).endsWith('/prices') && init) {
      sends.push(init)
      if (sends.length === 1) throw new TypeError('lost response')
      return json({ status: 'ACTIVE', version: 2 })
    }
    return json({ items: [channel], models: [sends.length > 1 ? { ...price, version: 2, costCredits: 12 } : price], writesEnabled: true })
  })
  const page = mountPage()
  await flushPromises()
  await page.get('.prices button').trigger('click')
  await flushPromises()
  const field = document.querySelector<HTMLInputElement>('.editor-fields input[type=number]')!
  const reason = document.querySelector<HTMLTextAreaElement>('.editor-fields textarea')!
  field.value = '12'
  reason.value = '验证报价更新'
  for (const element of [field,reason]) element.dispatchEvent(new Event('input',{ bubbles: true }))
  const confirm = () => document.querySelector<HTMLButtonElement>('.confirm-foot .btn-primary')!.click()
  await flushPromises()
  confirm()
  await flushPromises()
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('按原请求重试')
  confirm()
  await flushPromises()
  expect(sends).toHaveLength(2)
  expect(sends[0].body).toBe(sends[1].body)
  expect(new Headers(sends[0].headers).get('Idempotency-Key')).toBe(new Headers(sends[1].headers).get('Idempotency-Key'))
  expect(page.text()).toContain('已发布报价版本 2')
  expect(page.text()).toContain('12 点／张')
  page.unmount()
})
