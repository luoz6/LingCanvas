import { createDecipheriv, generateKeyPairSync } from 'node:crypto'
import { EventEmitter } from 'node:events'
import type { IncomingMessage, ServerResponse } from 'node:http'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, describe, expect, it, vi } from 'vitest'
import LoginModal from '@/components/LoginModal.vue'
import SliderCaptchaModal from '@/components/SliderCaptchaModal.vue'
import { useUiStore } from '@/stores/ui'
import { createAuthMiddleware } from '../../server/authMiddleware'

const { privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })

function invokeMiddleware(
  middleware: ReturnType<typeof createAuthMiddleware>,
  url: string,
  body: Record<string, unknown>
): Promise<{ status: number; json: Record<string, unknown> }> {
  return new Promise((resolve, reject) => {
    const req = new EventEmitter() as IncomingMessage & EventEmitter
    req.method = 'POST'
    req.url = url
    req.headers = { 'content-type': 'application/json' }

    const chunks: string[] = []
    const res = {
      statusCode: 200,
      setHeader: vi.fn(),
      end: vi.fn((chunk?: string | Buffer) => {
        if (chunk) chunks.push(String(chunk))
        const text = chunks.join('')
        resolve({ status: res.statusCode, json: text ? JSON.parse(text) : {} })
      })
    } as unknown as ServerResponse

    void middleware(req, res, () => resolve({ status: 404, json: {} })).catch(reject)
    req.emit('data', Buffer.from(JSON.stringify(body), 'utf8'))
    req.emit('end')
  })
}

afterEach(() => {
  vi.restoreAllMocks()
  sessionStorage.clear()
})

describe('AJ-Captcha Anti-Abuse Integration (BFF + SliderModal + LoginModal)', () => {
  it('BFF blocks /bff/auth/email/code without captchaVerification and never calls gateway', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch')
    const middleware = createAuthMiddleware(() => ({
      channelCode: 'WEB_CHANNEL',
      privateKeyPem: privateKey,
      gatewayTarget: 'http://gateway.local'
    }))

    const res = await invokeMiddleware(middleware, '/bff/auth/email/code', { email: 'user@example.com' })
    expect(res.status).toBe(400)
    expect(res.json.code).toBe('CAPTCHA_REQUIRED')
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  it('BFF proxies captcha/get, AES-128-ECB encrypts coordinates for captcha/verify, and forwards captchaVerification to email/code', async () => {
    const secretKey = 'tIDLvXdmDfMlfMHT'
    const capturedBodies: Record<string, Record<string, unknown>> = {}

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      const envelope = JSON.parse(String(init?.body)) as { businessBody: string; sign: string; code: string }
      const inner = JSON.parse(envelope.businessBody) as Record<string, unknown>

      if (url.endsWith('/captcha/get')) {
        capturedBodies.get = inner
        return new Response(
          JSON.stringify({
            repCode: '0000',
            repData: {
              token: 'tok-12345678',
              secretKey,
              originalImageBase64: 'AAA',
              jigsawImageBase64: 'BBB'
            }
          }),
          { status: 200 }
        )
      }
      if (url.endsWith('/captcha/verify')) {
        capturedBodies.verify = inner
        return new Response(
          JSON.stringify({
            repCode: '0000',
            repData: { result: true, captchaVerification: 'ENC-VERIFIED-TOKEN' }
          }),
          { status: 200 }
        )
      }
      if (url.endsWith('/register/email/code')) {
        capturedBodies.sendCode = inner
        return new Response(JSON.stringify({ code: '0', data: { sent: true, cooldownSeconds: 60 } }), { status: 200 })
      }
      return new Response('{}', { status: 404 })
    })

    const middleware = createAuthMiddleware(() => ({
      channelCode: 'WEB_CHANNEL',
      privateKeyPem: privateKey,
      gatewayTarget: 'http://gateway.local'
    }))

    // 1. Get challenge
    const getRes = await invokeMiddleware(middleware, '/bff/auth/captcha/get', { clientUid: 'cid-1' })
    expect(getRes.status).toBe(200)
    expect(getRes.json).toEqual({
      token: 'tok-12345678',
      secretKey,
      originalImageBase64: 'AAA',
      jigsawImageBase64: 'BBB'
    })
    expect(capturedBodies.get.operation).toBe('captcha_get')
    expect(capturedBodies.get.captchaType).toBe('blockPuzzle')

    // 2. Verify coordinate -> check AES-128-ECB decryption matches Java AesUtil format
    const verifyRes = await invokeMiddleware(middleware, '/bff/auth/captcha/verify', {
      token: 'tok-12345678',
      secretKey,
      x: 168.4,
      y: 5,
      clientUid: 'cid-1'
    })
    expect(verifyRes.status).toBe(200)
    expect(verifyRes.json).toEqual({ verified: true, captchaVerification: 'ENC-VERIFIED-TOKEN' })
    expect(capturedBodies.verify.operation).toBe('captcha_verify')

    const decipher = createDecipheriv('aes-128-ecb', Buffer.from(secretKey, 'utf8'), null)
    const decrypted = Buffer.concat([
      decipher.update(Buffer.from(String(capturedBodies.verify.pointJson), 'base64')),
      decipher.final()
    ]).toString('utf8')
    expect(JSON.parse(decrypted)).toEqual({ x: 168, y: 5 })

    // 3. Send email code with secondary captchaVerification token
    const codeRes = await invokeMiddleware(middleware, '/bff/auth/email/code', {
      email: 'Test@Example.com',
      captchaVerification: 'ENC-VERIFIED-TOKEN'
    })
    expect(codeRes.status).toBe(200)
    expect(codeRes.json).toEqual({ sent: true, cooldownSeconds: 60 })
    expect(capturedBodies.sendCode).toMatchObject({
      email: 'test@example.com',
      captchaVerification: 'ENC-VERIFIED-TOKEN',
      operation: 'send_email_code'
    })
  })

  it('BFF maps AJ-Captcha coordinate mismatch (6111) and rejected secondary token (504) cleanly', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url.endsWith('/captcha/verify')) {
        return new Response(JSON.stringify({ repCode: '6111', repMsg: '验证失败' }), { status: 200 })
      }
      if (url.endsWith('/register/email/code')) {
        return new Response(JSON.stringify({ code: 504, message: '验证码已失效，请重新获取' }), { status: 200 })
      }
      return new Response('{}', { status: 404 })
    })

    const middleware = createAuthMiddleware(() => ({
      channelCode: 'WEB_CHANNEL',
      privateKeyPem: privateKey,
      gatewayTarget: 'http://gateway.local'
    }))

    const failVerify = await invokeMiddleware(middleware, '/bff/auth/captcha/verify', {
      token: 'tok-12345678',
      secretKey: 'tIDLvXdmDfMlfMHT',
      x: 50,
      y: 5
    })
    expect(failVerify.status).toBe(400)
    expect(failVerify.json.code).toBe('CAPTCHA_FAILED')

    // Malformed token with glob / whitespace is rejected locally before hitting gateway
    const badToken = await invokeMiddleware(middleware, '/bff/auth/captcha/verify', {
      token: 'bad*token',
      secretKey: 'tIDLvXdmDfMlfMHT',
      x: 50,
      y: 5
    })
    expect(badToken.status).toBe(400)
    expect(badToken.json.code).toBe('CAPTCHA_FAILED')

    const replayCode = await invokeMiddleware(middleware, '/bff/auth/email/code', {
      email: 'test@example.com',
      captchaVerification: 'USED-OR-FAKE-TOKEN'
    })
    expect(replayCode.status).toBe(400)
    expect(replayCode.json.code).toBe('CAPTCHA_INVALID')
  })

  it('SliderCaptchaModal closes cleanly on Escape without closing LoginModal, and auto-refreshes after mismatch', async () => {
    vi.useFakeTimers()
    let getCount = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/bff/auth/captcha/get') {
        getCount += 1
        return new Response(
          JSON.stringify({
            token: `tok-refresh-${getCount}`,
            secretKey: '1234567890abcdef',
            originalImageBase64: 'AAA',
            jigsawImageBase64: 'BBB'
          }),
          { status: 200 }
        )
      }
      if (url === '/bff/auth/captcha/verify') {
        return new Response(JSON.stringify({ code: 'CAPTCHA_FAILED', message: '拼图未对齐，请重试。' }), {
          status: 400
        })
      }
      return new Response('{}', { status: 404 })
    })

    const pinia = createPinia()
    setActivePinia(pinia)
    const ui = useUiStore()
    ui.openLoginModal()

    const wrapper = mount(LoginModal, { global: { plugins: [pinia], stubs: { Teleport: true } } })
    try {
      await wrapper.findAll('.modal-tab')[1].trigger('click')
      await wrapper.get('#login-account').setValue('retry@qq.com')
      await wrapper.get('.otp-send-btn').trigger('click')
      await flushPromises()
      expect(getCount).toBe(1)

      // Trigger wrong slide -> verify fail banner -> auto-refresh triggers 2nd challenge
      const slider = wrapper.get('[role="slider"]')
      await slider.trigger('keydown', { key: 'ArrowRight', shiftKey: true })
      await slider.trigger('keydown', { key: 'Enter' })
      await flushPromises()
      expect(wrapper.text()).toContain('拼图未对齐')

      vi.advanceTimersByTime(800)
      await flushPromises()
      expect(getCount).toBe(2)

      // Pressing Escape closes ONLY SliderCaptchaModal and keeps LoginModal open
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await flushPromises()
      expect(wrapper.findComponent(SliderCaptchaModal).props('open')).toBe(false)
      expect(ui.loginModal.open).toBe(true)
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })

  it('LoginModal opens SliderCaptchaModal on valid email and sends email code only after slider verification passes', async () => {
    vi.useFakeTimers()
    const calls: Array<{ url: string; body: Record<string, unknown> }> = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      const body = JSON.parse(String(init?.body || '{}')) as Record<string, unknown>
      calls.push({ url, body })
      if (url === '/bff/auth/captcha/get') {
        return new Response(
          JSON.stringify({
            token: 'tok-ui',
            secretKey: '1234567890abcdef',
            originalImageBase64: 'AAA',
            jigsawImageBase64: 'BBB'
          }),
          { status: 200 }
        )
      }
      if (url === '/bff/auth/captcha/verify') {
        return new Response(JSON.stringify({ verified: true, captchaVerification: 'SECOND-TOKEN-99' }), {
          status: 200
        })
      }
      if (url === '/bff/auth/email/code') {
        return new Response(JSON.stringify({ sent: true, cooldownSeconds: 60 }), { status: 200 })
      }
      return new Response('{}', { status: 404 })
    })

    const pinia = createPinia()
    setActivePinia(pinia)
    const ui = useUiStore()
    ui.openLoginModal()

    const wrapper = mount(LoginModal, { global: { plugins: [pinia], stubs: { Teleport: true } } })
    try {
      // Switch to register tab
      await wrapper.findAll('.modal-tab')[1].trigger('click')

      // Invalid email should NOT open captcha modal
      await wrapper.get('#login-account').setValue('not-an-email')
      await wrapper.get('.otp-send-btn').trigger('click')
      await flushPromises()
      expect(wrapper.findComponent(SliderCaptchaModal).props('open')).toBe(false)
      expect(calls).toHaveLength(0)

      // Valid email opens SliderCaptchaModal and fetches challenge
      await wrapper.get('#login-account').setValue('creator@qq.com')
      await wrapper.get('.otp-send-btn').trigger('click')
      await flushPromises()
      expect(wrapper.findComponent(SliderCaptchaModal).props('open')).toBe(true)
      expect(calls[0].url).toBe('/bff/auth/captcha/get')

      // Slide via keyboard ArrowRight + Enter to verify
      const slider = wrapper.get('[role="slider"]')
      for (let i = 0; i < 10; i++) {
        await slider.trigger('keydown', { key: 'ArrowRight', shiftKey: true })
      }
      await slider.trigger('keydown', { key: 'Enter' })
      await flushPromises()
      expect(calls[1].url).toBe('/bff/auth/captcha/verify')
      expect(calls[1].body.y).toBe(5)

      // Advance success display delay -> triggers /bff/auth/email/code with captchaVerification
      vi.advanceTimersByTime(400)
      await flushPromises()

      expect(calls[2]).toEqual({
        url: '/bff/auth/email/code',
        body: { email: 'creator@qq.com', captchaVerification: 'SECOND-TOKEN-99' }
      })
      expect(wrapper.findComponent(SliderCaptchaModal).props('open')).toBe(false)
      expect(wrapper.text()).toContain('60s 后重发')
    } finally {
      wrapper.unmount()
      vi.useRealTimers()
    }
  })
})
