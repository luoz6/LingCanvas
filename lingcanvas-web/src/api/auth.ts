import type { LoginResponse } from '@/types/api'
import { requestJson } from './http'

export interface PhoneCredentials {
  mobile: string
  password: string
}

export function loginViaBff(body: PhoneCredentials): Promise<LoginResponse> {
  return requestJson<LoginResponse>('/bff/auth/login', { method: 'POST', body })
}

export function registerViaBff(body: PhoneCredentials): Promise<{ registered: boolean }> {
  return requestJson('/bff/auth/register', { method: 'POST', body })
}
