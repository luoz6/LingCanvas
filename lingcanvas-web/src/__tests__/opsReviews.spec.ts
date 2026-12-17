import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, expect, it, vi } from 'vitest'
import { configureHttpAuth } from '@/api/http'
import type { ReviewDetail } from '@/api/ops'
import { useAuthStore } from '@/stores/auth'
import OpsReviewsView from '@/views/OpsReviewsView.vue'

const item = { id: '9007199254748093', version: 4, status: 'APPROVED', title: null, submittedAt: '2026-12-17T06:00:00Z' }
const detail: ReviewDetail = {
  item, canPreview: true, publicReason: null, category: null, recipe: null, tags: [],
  history: [], historyTruncated: false, writesEnabled: true
}
const queue = () => json({ items: [item], nextCursor: null })
const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status })
const image = () => new Response(new Blob(['fixture'], { type: 'image/png' }))

function fixture() {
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
  return { signIn, mountPage: () => mount(OpsReviewsView, { global: { plugins: [pinia] }, attachTo: document.body }) }
}

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

it('retries an uncertain decision with its original version, payload and idempotency key', async () => {
  const { mountPage } = fixture()
  const decisions: RequestInit[] = []
  let blocked = false
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url, init) => {
    const path = String(url)
    if (path.includes('/decision') && init) {
      decisions.push(init)
      if (decisions.length === 1) throw new TypeError('network lost')
      blocked = true
      return json({ status: 'BLOCKED', version: 5 })
    }
    if (path.includes('/image')) return image()
    if (path.includes('?kind=')) return blocked ? json({ items: [], nextCursor: null }) : queue()
    return json(blocked ? { ...detail, item: { ...item, status: 'BLOCKED', version: 5 } } : detail)
  })
  const wrapper = mountPage()
  await flushPromises()
  await wrapper.get('select').setValue('APPROVED')
  await flushPromises()
  await wrapper.get('.queue-item').trigger('click')
  await flushPromises()
  await wrapper.get('.decision-actions button').trigger('click')
  await flushPromises()
  const fields = document.querySelectorAll<HTMLTextAreaElement>('.decision-fields textarea')
  fields[0].value = '内部审核记录'
  fields[1].value = '公开封禁理由'
  fields.forEach(field => field.dispatchEvent(new Event('input', { bubbles: true })))
  const confirm = () => document.querySelector<HTMLButtonElement>('.confirm-foot .btn-danger')!.click()
  await flushPromises()
  confirm()
  await flushPromises()
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('按原请求重试')
  confirm()
  await flushPromises()
  expect(decisions).toHaveLength(2)
  expect(new Headers(decisions[0].headers).get('Idempotency-Key')).toBe(new Headers(decisions[1].headers).get('Idempotency-Key'))
  expect(decisions[0].body).toBe(decisions[1].body)
  expect(JSON.parse(String(decisions[0].body)).version).toBe(4)
  expect(wrapper.text()).toContain('已封禁，修订 5')
  wrapper.unmount()
})

it('drops an in-flight private image on account switch and clears the review workspace on 403', async () => {
  const { mountPage, signIn } = fixture()
  let resolveImage!: (value: Response) => void
  const delayedImage = new Promise<Response>(resolve => { resolveImage = resolve })
  let imageSignal: AbortSignal | null | undefined
  vi.spyOn(globalThis,'fetch').mockImplementation(async (url, init) => {
    if (String(url).includes('/image')) {
      imageSignal = init?.signal
      return delayedImage
    }
    if (new Headers(init?.headers).get('token') === '32') return json({ code: 'OPS_FORBIDDEN' }, 403)
    return String(url).includes('?kind=') ? queue() : json(detail)
  })
  const wrapper = mountPage()
  await flushPromises()
  await wrapper.get('.queue-item').trigger('click')
  await flushPromises()
  signIn('32')
  expect(imageSignal?.aborted).toBe(true)
  resolveImage(image())
  await flushPromises()
  expect(wrapper.text()).toContain('当前账号没有审核权限')
  expect(wrapper.find('.queue-item').exists()).toBe(false)
  expect(wrapper.find('.review-preview img').exists()).toBe(false)
  wrapper.unmount()
})
