export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly payload: unknown
  readonly isNetworkError: boolean
  readonly traceId: string | null
  readonly retryAfter: string | null
  readonly details: Record<string, unknown> | null

  constructor(
    status: number,
    code: string,
    message: string,
    payload: unknown = null,
    isNetworkError = false,
    headers?: Headers
  ) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.payload = payload
    this.isNetworkError = isNetworkError
    const body = payload && typeof payload === 'object' ? payload as Record<string, unknown> : null
    this.traceId = headers?.get('X-Trace-Id') ?? (typeof body?.traceId === 'string' ? body.traceId : null)
    this.retryAfter = headers?.get('Retry-After') ?? null
    this.details = body?.details && typeof body.details === 'object' && !Array.isArray(body.details)
      ? body.details as Record<string, unknown>
      : null
  }
}

export function retryDeadline(retryAfter: string | null, now = Date.now()): number {
  if (retryAfter && /^\d+$/.test(retryAfter)) {
    const deadline = now + Number(retryAfter) * 1000
    return Number.isSafeInteger(deadline) ? deadline : now + 1000
  }
  const date = retryAfter ? Date.parse(retryAfter) : NaN
  return Number.isFinite(date) ? date : now + 1000
}

export interface AuthHeaderProvider {
  getCredentials: () => { code: string; token: string } | null
  onUnauthorized: () => void
}

let authProvider: AuthHeaderProvider | null = null

export function configureHttpAuth(provider: AuthHeaderProvider): void {
  authProvider = provider
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'DELETE'
  auth?: boolean
  headers?: Record<string, string>
  body?: unknown
  rawEmptyBody?: boolean
  signal?: AbortSignal
}

export interface JsonResponseWithHeaders<T> {
  data: T
  headers: Headers
  status: number
}

function buildHeaders(options: RequestOptions): Record<string, string> {
  const headers: Record<string, string> = {
    ...(options.headers ?? {})
  }
  if (options.auth) {
    const creds = authProvider?.getCredentials()
    if (!creds?.code || !creds?.token) {
      authProvider?.onUnauthorized()
      throw new ApiError(401, 'UNAUTHORIZED', '请先登录后继续操作。')
    }
    headers.code = creds.code
    headers.token = creds.token
  }
  if (options.body !== undefined && !options.rawEmptyBody) {
    headers['Content-Type'] = 'application/json'
  }
  return headers
}

function handleUnauthorizedResponse(
  status: number,
  options: RequestOptions,
  headers: Record<string, string>
): void {
  if (status !== 401 || !options.auth) return
  // A delayed 401 from a previous login must not expire the current session.
  const current = authProvider?.getCredentials()
  if (current && current.token === headers.token && current.code === headers.code) {
    authProvider?.onUnauthorized()
  }
}

async function parseErrorResponse(res: Response): Promise<ApiError> {
  let payload: unknown = null
  let code = `HTTP_${res.status}`
  let message = res.statusText || `请求失败 (${res.status})`
  try {
    const text = await res.text()
    if (text) {
      try {
        const parsed = JSON.parse(text) as Record<string, unknown> | null
        payload = parsed
        if (typeof parsed?.code === 'string' && parsed.code) {
          code = parsed.code
        } else if (typeof parsed?.code === 'number') {
          code = String(parsed.code)
        }
        if (typeof parsed?.message === 'string' && parsed.message) {
          message = parsed.message
        } else if (typeof parsed?.error === 'string' && parsed.error) {
          message = parsed.error
        }
      } catch {
        payload = text
      }
    }
  } catch {
    // ignore body read errors
  }
  return new ApiError(res.status, code, message, payload, false, res.headers)
}

export async function requestJsonWithHeaders<T>(
  url: string,
  options: RequestOptions = {}
): Promise<JsonResponseWithHeaders<T>> {
  const headers = buildHeaders(options)
  let response: Response
  try {
    response = await fetch(url, {
      method: options.method ?? 'GET',
      headers,
      body:
        options.rawEmptyBody || options.body === undefined
          ? undefined
          : JSON.stringify(options.body),
      cache: 'no-store',
      signal: options.signal
    })
  } catch (err) {
    if ((err as Error)?.name === 'AbortError') {
      throw err
    }
    throw new ApiError(0, 'NETWORK_ERROR', '暂时无法确认结果，稍后再查。', null, true)
  }

  if (!response.ok) {
    const apiErr = await parseErrorResponse(response)
    handleUnauthorizedResponse(response.status, options, headers)
    throw apiErr
  }

  if (response.status === 204) {
    return { data: undefined as T, headers: response.headers, status: response.status }
  }

  const text = await response.text()
  const data = (text ? JSON.parse(text) : undefined) as T
  return { data, headers: response.headers, status: response.status }
}

export async function requestJson<T>(url: string, options: RequestOptions = {}): Promise<T> {
  const { data } = await requestJsonWithHeaders<T>(url, options)
  return data
}

export async function requestEventStream(url: string, signal: AbortSignal): Promise<ReadableStream<Uint8Array>> {
  const options = { auth: true, headers: { Accept: 'text/event-stream' } }
  const headers = buildHeaders(options)
  const response = await fetch(url,{ headers, signal, cache: 'no-store' })
  if (!response.ok) {
    const error = await parseErrorResponse(response)
    if (!signal.aborted) handleUnauthorizedResponse(response.status,options,headers)
    throw error
  }
  if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
    await response.body?.cancel()
    throw new Error('Invalid inbox stream response')
  }
  return response.body
}

export async function requestBlob(url: string, options: RequestOptions = {}): Promise<Blob> {
  const headers = buildHeaders(options)
  let response: Response
  try {
    response = await fetch(url, {
      method: options.method ?? 'GET',
      headers,
      cache: 'no-store',
      signal: options.signal
    })
  } catch (err) {
    if ((err as Error)?.name === 'AbortError') {
      throw err
    }
    throw new ApiError(0, 'NETWORK_ERROR', '图片暂时加载失败，请稍后重试。', null, true)
  }

  if (!response.ok) {
    const apiErr = await parseErrorResponse(response)
    handleUnauthorizedResponse(response.status, options, headers)
    throw apiErr
  }

  return response.blob()
}
