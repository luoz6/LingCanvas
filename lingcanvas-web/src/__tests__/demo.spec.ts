import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import App from '@/App.vue'
import DemoView from '@/views/DemoView.vue'
import { parseEntry, parseManifest, replay, type DemoCase, type Manifest } from '@/demo/schema'

const trace: DemoCase = {
  id: 'batch-partial', source: 'ILLUSTRATION', unit: 'ms',
  initial: { available: 100, frozen: 0, consumed: 0 },
  events: [
    { seq: 1, at: 0, service: 'Gateway', action: 'BATCH_ACCEPTED', ref: 'X1', delta: [-30, 30, 0] },
    { seq: 2, at: 1400, service: 'Creation', action: 'DELIVERED', ref: 'T1', delta: [0, -10, 10] },
    { seq: 3, at: 2100, service: 'Creation', action: 'DELIVERED', ref: 'T2', delta: [0, -10, 10] },
    { seq: 4, at: 2500, service: 'Creation', action: 'FAILED_RELEASED', ref: 'T3', delta: [10, -10, 0] }
  ],
  assertions: { available: 80, frozen: 0, consumed: 20 },
  reportId: null
}

async function fixtures() {
  const raw = JSON.stringify(trace)
  const sha = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(raw)))
  const sha256 = Array.from(sha).map(byte => byte.toString(16).padStart(2, '0')).join('')
  const manifest: Manifest = {
    schemaVersion: 1, buildId: 'v7-1', generatedAt: '2026-12-17T00:00:00Z',
    cases: [
      { id: trace.id, title: '三张图，两张成功', path: 'cases/batch-partial.json', sha256 },
      { id: 'broken', title: '坏文件', path: 'cases/broken.json', sha256 }
    ],
    comparisons: [{ id: 'fair-vs-fifo', title: '调度', path: 'comparisons/fair-vs-fifo.json', sha256 }],
    reports: [{ id: 'sample', title: '报告', path: 'reports/sample.json', sha256 }]
  }
  return { raw, manifest }
}

async function visit(path: string) {
  const { raw, manifest } = await fixtures()
  const request = vi.spyOn(globalThis, 'fetch').mockImplementation(async url => {
    const json = url === '/demo/v1/manifest.json' ? JSON.stringify(manifest)
      : url === '/demo/v1/cases/batch-partial.json' ? raw
      : '{}'
    return new Response(json, { headers: { 'Content-Type': 'application/json' } })
  })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: ['/demo', '/demo/traces/:caseId'].map(path => ({ path, component: DemoView, meta: { demo: true } }))
  })
  await router.push(path)
  const wrapper = mount(App, { global: { plugins: [router] } })
  await flushPromises()
  await vi.waitFor(() => expect(wrapper.find('.demo-index').exists()).toBe(true))
  return { wrapper, router, request }
}

afterEach(() => vi.restoreAllMocks())

describe('public showcase', () => {
  it('reconstructs a deep link, resets, and reaches the same balance without contacting a business API', async () => {
    const { wrapper, router, request } = await visit('/demo/traces/batch-partial?step=3')
    const balance = () => wrapper.findAll('.trace-balance dd').map(node => node.element.firstChild?.textContent?.trim())
    await vi.waitFor(() => expect(balance()).toEqual(['70', '10', '20']))
    const button = (label: string) => wrapper.findAll('button').find(item => item.text() === label)!
    await button('单步').trigger('click')
    await flushPromises()
    expect(balance()).toEqual(['80', '0', '20'])
    expect(router.currentRoute.value.query.step).toBe('4')
    await button('Gateway').trigger('click')
    expect(wrapper.findAll('.trace-event')).toHaveLength(1)
    expect(balance()).toEqual(['80', '0', '20'])
    await button('复位').trigger('click')
    await flushPromises()
    expect(balance()).toEqual(['100', '0', '0'])
    await wrapper.get('input[type=range]').setValue(4)
    await flushPromises()
    expect(balance()).toEqual(['80', '0', '20'])
    expect(request.mock.calls.map(([url]) => url)).toEqual(['/demo/v1/manifest.json', '/demo/v1/cases/batch-partial.json'])
    expect(request.mock.calls.every(([, options]) => options?.credentials === 'omit' && options.method === undefined)).toBe(true)
    wrapper.unmount()
  })

  it('isolates a corrupted case and refuses to fetch an unlisted case', async () => {
    const { wrapper, router, request } = await visit('/demo/traces/broken')
    await vi.waitFor(() => expect(wrapper.get('[role=alert]').text()).toContain('未通过校验'))
    await router.push('/demo/traces/missing')
    await flushPromises()
    expect(wrapper.get('[role=alert]').text()).toContain('选择目录')
    expect(request.mock.calls.some(([url]) => String(url).includes('missing'))).toBe(false)
    await router.push('/demo/traces/batch-partial')
    await vi.waitFor(() => expect(wrapper.find('.trace-result').exists()).toBe(true))
    wrapper.unmount()
  })

  it('restarts explicitly and cancels the playback timer when leaving the case', async () => {
    const { wrapper, router } = await visit('/demo/traces/batch-partial?step=4')
    await vi.waitFor(() => expect(wrapper.find('.trace-result').exists()).toBe(true))
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      await wrapper.findAll('button').find(button => button.text() === '重播')!.trigger('click')
      await flushPromises()
      expect(router.currentRoute.value.query.step).toBe('0')
      await vi.advanceTimersByTimeAsync(680)
      expect(router.currentRoute.value.query.step).toBe('1')
      await router.push('/demo/traces/broken')
      await flushPromises()
      await vi.advanceTimersByTimeAsync(8000)
      expect(router.currentRoute.value.fullPath).toBe('/demo/traces/broken')
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })

  it('rejects an unknown field, invalid ledger, and noncanonical manifest path', async () => {
    const { manifest } = await fixtures()
    const parsed = parseManifest(manifest)
    const entry = parsed.cases[0]
    expect(replay(parseEntry(parsed, 'cases', entry, trace), 4)).toEqual(trace.assertions)
    expect(() => parseEntry(parsed, 'cases', entry, { ...trace, token: 'synthetic' })).toThrow()
    const bad = structuredClone(trace)
    bad.events[0].delta = [-300, 300, 0]
    expect(() => parseEntry(parsed, 'cases', entry, bad)).toThrow()
    expect(() => parseManifest({ ...manifest, cases: [{ ...entry, path: '../data.json' }] })).toThrow()
  })
})
