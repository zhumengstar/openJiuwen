// 统一 API Client：认证头、错误合同解析、超时
const TOKEN_KEY = 'cdp_token'

export function getToken(): string {
  return localStorage.getItem(TOKEN_KEY) ?? ''
}

export function setToken(token: string): void {
  localStorage.setItem(TOKEN_KEY, token)
}

export function clearToken(): void {
  localStorage.removeItem(TOKEN_KEY)
}

export class ApiError extends Error {
  status: number
  code: string
  detail: unknown
  constructor(status: number, code: string, message: string, detail?: unknown) {
    super(message)
    this.status = status
    this.code = code
    this.detail = detail
  }
}

async function request<T>(path: string, init: RequestInit = {}, timeoutMs = 20000): Promise<T> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(init.headers as Record<string, string> | undefined)
  }
  const token = getToken()
  if (token) headers['Authorization'] = `Bearer ${token}`

  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  let resp: Response
  try {
    resp = await fetch(path, { ...init, headers, signal: controller.signal })
  } finally {
    clearTimeout(timer)
  }

  const text = await resp.text()
  const body = text ? safeJson(text) : {}
  if (!resp.ok) {
    const code = (body as any).error ?? 'error'
    const message = (body as any).message ?? resp.statusText
    throw new ApiError(resp.status, code, message, (body as any).detail)
  }
  return body as T
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text)
  } catch {
    return { message: text }
  }
}

export const api = {
  get: <T>(path: string) => request<T>(path),
  post: <T>(path: string, body?: unknown, headers?: Record<string, string>) =>
    request<T>(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body), headers }),
  postWithTimeout: <T>(path: string, body: unknown, timeoutMs: number, headers?: Record<string, string>) =>
    request<T>(path, { method: 'POST', body: JSON.stringify(body), headers }, timeoutMs)
}

export function errText(e: unknown): string {
  if (e instanceof ApiError) return `${e.message}（${e.code}）`
  if (e instanceof Error) return e.message
  return String(e)
}
