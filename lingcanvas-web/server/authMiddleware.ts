import { createCipheriv, createSign, type KeyObject } from 'node:crypto'
import type { IncomingMessage, ServerResponse } from 'node:http'

export interface AuthConfig {
  channelCode: string
  privateKeyPem: string | KeyObject
  gatewayTarget: string
}

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
const MOBILE_RE = /^1[0-9]{10}$/
const OTP_RE = /^[0-9]{6}$/
const CAPTCHA_TOKEN_RE = /^[a-zA-Z0-9_-]{8,128}$/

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

function encryptPointJson(point: { x: number; y: number }, secretKey: string): string {
  const plain = JSON.stringify({ x: point.x, y: point.y })
  if (!secretKey) return plain
  const keyBuf = Buffer.from(secretKey, 'utf8')
  if (keyBuf.length !== 16) {
    throw new Error('INVALID_CAPTCHA_SECRET')
  }
  const cipher = createCipheriv('aes-128-ecb', keyBuf, null)
  cipher.setAutoPadding(true)
  return Buffer.concat([cipher.update(plain, 'utf8'), cipher.final()]).toString('base64')
}

interface UpstreamResponse {
  code?: string | number
  message?: string
  data?: unknown
  repCode?: string
  repMsg?: string
  repData?: unknown
}

async function postSigned(
  cfg: AuthConfig,
  endpoint: string,
  payload: Record<string, unknown>
): Promise<{ ok: boolean; status: number; result: UpstreamResponse }> {
  const businessBody = JSON.stringify({ code: cfg.channelCode, ...payload })
  const sign = signLoginEnvelope(cfg.channelCode, businessBody, cfg.privateKeyPem)
  const upstream = await fetch(`${cfg.gatewayTarget}/lingcanvas/user/user/${endpoint}`, {
    method: 'POST',
    redirect: 'error',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: cfg.channelCode, businessBody, sign }),
    signal: AbortSignal.timeout(15000)
  })
  const result = (await upstream.json()) as UpstreamResponse
  return { ok: upstream.ok, status: upstream.status, result }
}

export function createAuthMiddleware(config: () => AuthConfig) {
  return async (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const path = (req.url || '').split('?')[0]
    const isCaptchaGet = path === '/bff/auth/captcha/get'
    const isCaptchaVerify = path === '/bff/auth/captcha/verify'
    const isSendCode = path === '/bff/auth/email/code'
    const isRegister = path === '/bff/auth/register'
    const isLogin = path === '/bff/auth/login'
    if (req.method !== 'POST' || (!isCaptchaGet && !isCaptchaVerify && !isSendCode && !isRegister && !isLogin)) {
      return next()
    }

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

    const cfg = config()
    if (!cfg.channelCode || !cfg.privateKeyPem) {
      return sendJson(res, 503, { code: 'AUTH_UNAVAILABLE', message: '账号服务暂不可用，请稍后再试。' })
    }

    try {
      // 0a) Get AJ-Captcha blockPuzzle challenge
      if (isCaptchaGet) {
        const clientUid = typeof body?.clientUid === 'string' ? body.clientUid.trim().slice(0, 64) : ''
        const { ok, status, result } = await postSigned(cfg, 'captcha/get', {
          captchaType: 'blockPuzzle',
          clientUid: clientUid || undefined,
          ts: Date.now(),
          operation: 'captcha_get'
        })
        const repCode = result.repCode ? String(result.repCode) : ''
        const apiCode = result.code !== undefined ? String(result.code) : ''
        if (
          status === 429 ||
          ['6201', '6202'].includes(repCode) ||
          ['513', '10056', '40013'].includes(apiCode)
        ) {
          return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '验证请求过于频繁，请稍后再试。' })
        }
        const repData = result.repData as {
          token?: string
          secretKey?: string
          originalImageBase64?: string
          jigsawImageBase64?: string
        } | undefined
        if (
          !ok ||
          repCode !== '0000' ||
          !repData?.token ||
          !repData?.originalImageBase64 ||
          !repData?.jigsawImageBase64
        ) {
          return sendJson(res, 503, {
            code: 'CAPTCHA_UNAVAILABLE',
            message: result.repMsg || result.message || '滑块验证码加载失败，请稍后重试。'
          })
        }
        return sendJson(res, 200, {
          token: repData.token,
          secretKey: repData.secretKey ?? '',
          originalImageBase64: repData.originalImageBase64,
          jigsawImageBase64: repData.jigsawImageBase64
        })
      }

      // 0b) Verify AJ-Captcha blockPuzzle coordinate (AES-128-ECB encrypted in BFF)
      if (isCaptchaVerify) {
        const token = typeof body?.token === 'string' ? body.token.trim() : ''
        const secretKey = typeof body?.secretKey === 'string' ? body.secretKey : ''
        const clientUid = typeof body?.clientUid === 'string' ? body.clientUid.trim().slice(0, 64) : ''
        const rawX = typeof body?.x === 'number' ? body.x : Number.NaN
        const rawY = typeof body?.y === 'number' ? body.y : 5
        if (
          !CAPTCHA_TOKEN_RE.test(token) ||
          !Number.isFinite(rawX) ||
          rawX < 0 ||
          rawX > 310 ||
          !Number.isFinite(rawY) ||
          rawY < 0 ||
          rawY > 155
        ) {
          return sendJson(res, 400, { code: 'CAPTCHA_FAILED', message: '无效的滑块验证参数，请重试。' })
        }
        let pointJson: string
        try {
          pointJson = encryptPointJson({ x: Math.round(rawX), y: Math.round(rawY) }, secretKey)
        } catch {
          return sendJson(res, 400, { code: 'CAPTCHA_FAILED', message: '验证密钥无效，请刷新拼图重试。' })
        }
        const { ok, status, result } = await postSigned(cfg, 'captcha/verify', {
          captchaType: 'blockPuzzle',
          token,
          pointJson,
          clientUid: clientUid || undefined,
          operation: 'captcha_verify'
        })
        const repCode = result.repCode ? String(result.repCode) : ''
        const apiCode = result.code !== undefined ? String(result.code) : ''
        if (
          status === 429 ||
          ['6201', '6202', '6204', '6205'].includes(repCode) ||
          ['513', '10056', '40013'].includes(apiCode)
        ) {
          return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '验证尝试过于频繁，请稍后再试。' })
        }
        if (repCode === '6111') {
          return sendJson(res, 400, { code: 'CAPTCHA_FAILED', message: '拼图未对齐，请重试。' })
        }
        if (repCode === '6110') {
          return sendJson(res, 400, { code: 'CAPTCHA_EXPIRED', message: '验证码已失效，请刷新后重试。' })
        }
        const repData = result.repData as { captchaVerification?: string; result?: boolean } | undefined
        if (!ok || repCode !== '0000' || !repData?.captchaVerification) {
          return sendJson(res, 503, {
            code: 'CAPTCHA_UNAVAILABLE',
            message: result.repMsg || result.message || '人机验证服务暂不可用，请稍后重试。'
          })
        }
        return sendJson(res, 200, {
          verified: true,
          captchaVerification: repData.captchaVerification
        })
      }

      // 1) Send email OTP code (requires one-time AJ-Captcha secondary verification token)
      if (isSendCode) {
        const email = typeof body?.email === 'string' ? body.email.trim().toLowerCase() : ''
        const captchaVerification = typeof body?.captchaVerification === 'string' ? body.captchaVerification.trim() : ''
        if (!email || email.length > 128 || !EMAIL_RE.test(email)) {
          return sendJson(res, 400, { code: 'INVALID_EMAIL', message: '请输入有效的电子邮箱地址。' })
        }
        if (!captchaVerification || captchaVerification.length > 512 || /\s/.test(captchaVerification)) {
          return sendJson(res, 400, { code: 'CAPTCHA_REQUIRED', message: '请先完成滑块人机验证。' })
        }
        const { ok, status, result } = await postSigned(cfg, 'register/email/code', {
          email,
          captchaVerification,
          operation: 'send_email_code'
        })
        const apiCode = String(result.code)
        if (apiCode === '504' || apiCode === '6110') {
          return sendJson(res, 400, {
            code: 'CAPTCHA_INVALID',
            message: result.message || '人机验证已失效，请重新完成滑块验证。'
          })
        }
        if (apiCode === '10054') {
          return sendJson(res, 400, {
            code: 'INVALID_EMAIL',
            message: result.message || '请检查电子邮箱格式后重试。'
          })
        }
        if (apiCode === '20003') {
          return sendJson(res, 409, { code: 'USER_EXIST', message: '该邮箱已注册，请直接登录。' })
        }
        if (status === 429 || ['513', '518', '519', '10056', '40013'].includes(apiCode)) {
          return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '验证码发送过于频繁，请 60 秒后再试。' })
        }
        if (!ok || apiCode !== '0') {
          return sendJson(res, 503, {
            code: 'MAIL_SEND_FAILED',
            message: result.message || '验证码邮件发送失败，请稍后重试。'
          })
        }
        const data = (result.data as { sent?: boolean; cooldownSeconds?: number } | undefined) ?? {}
        return sendJson(res, 200, { sent: true, cooldownSeconds: data.cooldownSeconds ?? 60 })
      }

      // 2) Register (Email + OTP preferred, Phone fallback kept for compatibility)
      if (isRegister) {
        const email = typeof body?.email === 'string' ? body.email.trim().toLowerCase() : ''
        const verifyCode = typeof body?.verifyCode === 'string' ? body.verifyCode.trim() : ''
        const mobile = typeof body?.mobile === 'string' ? body.mobile.trim() : ''
        const password = typeof body?.password === 'string' ? body.password : ''

        if (!password.trim() || password.length < 8 || password.length > 128) {
          return sendJson(res, 400, { code: 'INVALID_PASSWORD', message: '请设置 8 至 128 位密码。' })
        }

        if (email) {
          if (email.length > 128 || !EMAIL_RE.test(email)) {
            return sendJson(res, 400, { code: 'INVALID_EMAIL', message: '请输入有效的电子邮箱地址。' })
          }
          if (!OTP_RE.test(verifyCode)) {
            return sendJson(res, 400, { code: 'INVALID_VERIFY_CODE', message: '请输入 6 位邮箱验证码。' })
          }
          const { ok, status, result } = await postSigned(cfg, 'register/email', {
            email,
            verifyCode,
            password,
            operation: 'register_email'
          })
          const apiCode = String(result.code)
          if (apiCode === '20003') {
            return sendJson(res, 409, { code: 'USER_EXIST', message: '该邮箱已注册，请直接登录。' })
          }
          if (apiCode === '10054') {
            return sendJson(res, 400, {
              code: 'INVALID_VERIFY_CODE',
              message: result.message || '邮箱验证码不正确或已过期。'
            })
          }
          if (status === 429 || ['518', '519', '40013'].includes(apiCode)) {
            return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: result.message || '尝试次数过多，请稍后再试。' })
          }
          if (!ok || apiCode !== '0' || result.data !== true) throw new Error('REGISTER_FAILED')
          return sendJson(res, 200, { registered: true })
        }

        if (!MOBILE_RE.test(mobile)) {
          return sendJson(res, 400, { code: 'INVALID_INPUT', message: '请输入有效的电子邮箱和验证码。' })
        }
        const { ok, status, result } = await postSigned(cfg, 'register/phone', {
          mobile,
          password,
          operation: 'register'
        })
        const apiCode = String(result.code)
        if (apiCode === '20003') {
          return sendJson(res, 409, { code: 'USER_EXIST', message: '该手机号已注册，请直接登录。' })
        }
        if (status === 429 || ['518', '40013'].includes(apiCode)) {
          return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '尝试次数过多，请稍后再试。' })
        }
        if (!ok || apiCode !== '0' || result.data !== true) throw new Error('REGISTER_FAILED')
        return sendJson(res, 200, { registered: true })
      }

      // 3) Login (Supports Email or 11-digit Mobile)
      const rawAccount = typeof body?.account === 'string'
        ? body.account.trim()
        : typeof body?.email === 'string'
          ? body.email.trim()
          : typeof body?.mobile === 'string'
            ? body.mobile.trim()
            : ''
      const password = typeof body?.password === 'string' ? body.password : ''
      const isEmailLogin = rawAccount.includes('@')
      const isMobileLogin = MOBILE_RE.test(rawAccount)
      if ((!isEmailLogin && !isMobileLogin) || (isEmailLogin && !EMAIL_RE.test(rawAccount)) || !password.trim()) {
        return sendJson(res, 400, { code: 'INVALID_INPUT', message: '请输入有效的电子邮箱与密码。' })
      }

      const loginPayload = isEmailLogin
        ? { email: rawAccount.toLowerCase(), password }
        : { mobile: rawAccount, password }
      const { ok, status, result } = await postSigned(cfg, 'login', loginPayload)
      const apiCode = String(result.code)
      if (['501', '20002', '70002'].includes(apiCode)) {
        return sendJson(res, 401, {
          code: 'INVALID_CREDENTIALS',
          message: isEmailLogin ? '邮箱或密码不正确。' : '手机号或密码不正确。'
        })
      }
      if (status === 429 || ['518', '519', '40013'].includes(apiCode)) {
        return sendJson(res, 429, { code: 'AUTH_RATE_LIMIT', message: '尝试次数过多，请稍后再试。' })
      }
      if (!ok || apiCode !== '0') throw new Error('AUTH_FAILED')
      const data = result.data as { userId?: string | number; token?: string } | undefined
      if (typeof data === 'object' && data?.token && data.userId &&
          (typeof data.userId === 'string' || Number.isSafeInteger(data.userId))) {
        return sendJson(res, 200, { userId: String(data.userId), token: data.token, code: cfg.channelCode })
      }
      throw new Error('INVALID_AUTH_RESPONSE')
    } catch {
      sendJson(res, 503, { code: 'AUTH_UNAVAILABLE', message: '账号服务暂不可用，请稍后再试。' })
    }
  }
}
