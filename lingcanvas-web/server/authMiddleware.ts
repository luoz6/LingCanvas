import { createSign, type KeyObject } from 'node:crypto'
import type { IncomingMessage, ServerResponse } from 'node:http'

export interface AuthConfig {
  channelCode: string
  privateKeyPem: string | KeyObject
  gatewayTarget: string
}

function readJsonBody(req: IncomingMessage): Promise<Record<string, unknown>> {
  return new Promise((resolveBody, rejectBody) => {
    const chunks: Buffer[] = []
    let size = 0
    req.on('data', (chunk: Buffer) => {
      size += chunk.length
      if (size > 64 * 1024) {
        rejectBody(new Error('REQUEST_BODY_TOO_LARGE'))
        return
      }
      chunks.push(chunk)
    })
    req.on('end', () => {
      try {
        const text = Buffer.concat(chunks).toString('utf8').trim()
        resolveBody(text ? (JSON.parse(text) as Record<string, unknown>) : {})
      } catch {
        rejectBody(new Error('INVALID_JSON'))
      }
    })
    req.on('error', rejectBody)
  })
}

function sendJson(res: ServerResponse, status: number, payload: unknown): void {
  res.statusCode = status
  res.setHeader('Content-Type', 'application/json; charset=utf-8')
  res.setHeader('Cache-Control', 'no-store')
  res.end(JSON.stringify(payload))
}

function signLoginEnvelope(channelCode: string, businessBody: string, privateKeyPem: AuthConfig['privateKeyPem']): string {
  // Matches SignedLogin.java: SHA256withRSA over UTF-8 bytes of "businessBody=<rawJson>&code=<channelCode>"
  const signer = createSign('RSA-SHA256')
  signer.update(`businessBody=${businessBody}&code=${channelCode}`, 'utf8')
  signer.end()
  return signer.sign(privateKeyPem, 'base64')
}

export function createAuthMiddleware(config: () => AuthConfig) {
  return async (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const path = (req.url || '').split('?')[0]
    const registering = path === '/bff/auth/register'
    if (req.method !== 'POST' || (!registering && path !== '/bff/auth/login')) return next()

    if (req.headers['content-type']?.split(';')[0].trim() !== 'application/json') {
      return sendJson(res, 415, { code: 'INVALID_INPUT', message: '请求格式错误。' })
    }
    let body: Record<string, unknown>
    try {
      body = await readJsonBody(req)
    } catch (error) {
      if (error instanceof Error && error.message === 'REQUEST_BODY_TOO_LARGE') {
        return sendJson(res, 413, { code: 'INVALID_INPUT', message: '请求体过大。' })
      }
      return sendJson(res, 400, { code: 'INVALID_INPUT', message: '请求格式错误。' })
    }
    const mobile = typeof body?.mobile === 'string' ? body.mobile.trim() : ''
    const password = typeof body?.password === 'string' ? body.password : ''
    if (!/^1[0-9]{10}$/.test(mobile) || !password.trim()) {
      return sendJson(res, 400, { code: 'INVALID_INPUT', message: '请输入 11 位手机号和密码。' })
    }
    if (registering && (password.length < 8 || password.length > 128)) {
      return sendJson(res, 400, { code: 'INVALID_PASSWORD', message: '请设置 8 至 128 位密码。' })
    }

    try {
      const { channelCode: code, privateKeyPem, gatewayTarget } = config()
      if (!code || !privateKeyPem) {
        return sendJson(res, 503, { code: 'AUTH_UNAVAILABLE', message: '账号服务暂不可用，请稍后再试。' })
      }
      const businessBody = JSON.stringify({
        code, mobile, password, ...(registering ? { operation: 'register' } : {})
      })
      const sign = signLoginEnvelope(code, businessBody, privateKeyPem)
      const endpoint = registering ? 'register/phone' : 'login'
      const upstream = await fetch(`${gatewayTarget}/lingcanvas/user/user/${endpoint}`, {
        method: 'POST',
        redirect: 'error',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ code, businessBody, sign }),
        signal: AbortSignal.timeout(12000)
      })
      const result = await upstream.json() as {
        code?: string | number
        data?: boolean | { userId?: string | number; token?: string }
      }
      const apiCode = String(result.code)
      if (registering && apiCode === '20003') {
        return sendJson(res, 409, { code: 'USER_EXIST', message: '该手机号已注册，请直接登录。' })
      }
      if (!registering && ['501', '20002'].includes(apiCode)) {
        return sendJson(res, 401, { code: 'INVALID_CREDENTIALS', message: '手机号或密码不正确。' })
      }
      if (upstream.status === 429 || ['518', '40013'].includes(apiCode)) {
        return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '尝试次数过多，请稍后再试。' })
      }
      if (!upstream.ok || apiCode !== '0') throw new Error('AUTH_FAILED')
      const data = result.data
      if (registering && data === true) return sendJson(res, 200, { registered: true })
      if (!registering && typeof data === 'object' && data?.token && data.userId &&
          (typeof data.userId === 'string' || Number.isSafeInteger(data.userId))) {
        return sendJson(res, 200, { userId: String(data.userId), token: data.token, code })
      }
      throw new Error('INVALID_AUTH_RESPONSE')
    } catch {
      sendJson(res, 503, { code: 'AUTH_UNAVAILABLE', message: '账号服务暂不可用，请稍后再试。' })
    }
  }
}
