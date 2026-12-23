import type { LoginResponse } from '@/types/api'
import { requestJson } from './http'

export interface LoginCredentials {
  account?: string
  email?: string
  mobile?: string
  password: string
}

export interface EmailRegisterCredentials {
  email: string
  verifyCode: string
  password: string
}

export interface PhoneCredentials {
  mobile: string
  password: string
}

export interface CaptchaChallenge {
  token: string
  secretKey: string
  originalImageBase64: string
  jigsawImageBase64: string
}

export interface CaptchaVerifyPayload {
  token: string
  secretKey: string
  x: number
  y: number
  clientUid?: string
}

export function fetchCaptchaChallengeViaBff(clientUid?: string): Promise<CaptchaChallenge> {
  return requestJson<CaptchaChallenge>('/bff/auth/captcha/get', {
    method: 'POST',
    body: clientUid ? { clientUid } : {}
  })
}

export function verifyCaptchaViaBff(
  body: CaptchaVerifyPayload
): Promise<{ verified: boolean; captchaVerification: string }> {
  return requestJson<{ verified: boolean; captchaVerification: string }>('/bff/auth/captcha/verify', {
    method: 'POST',
    body
  })
}

export function sendEmailCodeViaBff(
  email: string,
  captchaVerification: string
): Promise<{ sent: boolean; cooldownSeconds: number }> {
  return requestJson('/bff/auth/email/code', {
    method: 'POST',
    body: { email, captchaVerification }
  })
}

export function loginViaBff(body: LoginCredentials): Promise<LoginResponse> {
  return requestJson<LoginResponse>('/bff/auth/login', { method: 'POST', body })
}

export function registerEmailViaBff(body: EmailRegisterCredentials): Promise<{ registered: boolean }> {
  return requestJson('/bff/auth/register', { method: 'POST', body })
}

export function registerViaBff(body: PhoneCredentials): Promise<{ registered: boolean }> {
  return requestJson('/bff/auth/register', { method: 'POST', body })
}
