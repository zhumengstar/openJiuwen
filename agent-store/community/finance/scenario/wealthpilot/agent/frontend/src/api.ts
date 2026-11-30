/** API 客户端：REST + SSE 流式 chat（POST + fetch ReadableStream 解析）。 */
import type { ChatSession, Customer, CustomerSummary, Product, SseEvent } from './types'

const API_TOKEN = (import.meta.env.VITE_API_TOKEN as string) || 'change-me-in-env'

async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const resp = await fetch(path, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${API_TOKEN}`,
      ...(init?.headers || {}),
    },
  })
  if (!resp.ok) {
    const detail = await resp.text().catch(() => '')
    throw new Error(`${resp.status} ${detail.slice(0, 200)}`)
  }
  return resp.json() as Promise<T>
}

export const getCustomers = (search?: string) =>
  api<{ customers: Customer[] }>(`/api/customers${search ? `?search=${encodeURIComponent(search)}` : ''}`)

export const getCustomerSummary = (id: number) =>
  api<CustomerSummary>(`/api/customers/${id}/summary`)

/** 客户初印象（SSE 流式；后端完成后缓存，命中即整段回放） */

export interface ImpressionState {
  text: string
  done: boolean
  error?: string
}

interface ImpressionEntry extends ImpressionState {
  /** runImpression 是否已接管（防 StrictMode 双挂载重复拉流） */
  started: boolean
  subs: Set<(s: ImpressionState) => void>
}

/** 模块级缓存：同 id 并发订阅共用一次生成（StrictMode 双挂载/快速切客户），完成后直接回放 */
const impressionCache = new Map<number, ImpressionEntry>()

/** 进度看门狗：只有真正收到新 SSE 帧才重置计时。
 *  不能用「read 超时」兜底——代理/网关可能周期性 flush 空 chunk（read 不断 resolve
 *  却拼不出完整帧），read 级看门狗被无限重置，表现为永远「生成中…」卡首字。 */
class ProgressWatchdog {
  private timer: ReturnType<typeof setTimeout> | undefined
  private reject!: (e: Error) => void
  private readonly ms: number
  private readonly message: string
  readonly promise: Promise<never>
  constructor(ms: number, message: string) {
    this.ms = ms
    this.message = message
    this.promise = new Promise<never>((_, reject) => { this.reject = reject })
    this.promise.catch(() => {}) // 始终被 race 消费；这里消除「未处理 rejection」告警
    this.arm()
  }
  arm() {
    clearTimeout(this.timer)
    this.timer = setTimeout(() => this.reject(new Error(this.message)), this.ms)
  }
  dispose() {
    clearTimeout(this.timer)
  }
}

export function streamFirstImpression(id: number, onUpdate: (s: ImpressionState) => void): () => void {
  let entry = impressionCache.get(id)
  if (entry && entry.done && !entry.error) {
    onUpdate(entry)
    return () => {}
  }
  if (!entry || entry.error || !entry.started) {
    entry = { text: '', done: false, subs: new Set(), started: false }
    impressionCache.set(id, entry)
    void runImpression(id, entry)
  }
  const st = entry!
  st.subs.add(onUpdate)
  onUpdate({ text: st.text, done: st.done, error: st.error })
  return () => { st.subs.delete(onUpdate) }
}

/** 拉一次初印象流。停滞/失败且几乎无产出时复用同一 entry 静默重试一次（网关偶发整流停滞，用户无感）。 */
async function runImpression(id: number, st: ImpressionEntry, retried = false): Promise<void> {
  st.started = true
  try {
    // fetch 本身也可能长期 pending（连接挂在代理/网关），15s 拿不到响应头即判失败
    const ctrl = new AbortController()
    const headerTimer = setTimeout(() => ctrl.abort(), 15000)
    let resp: Response
    try {
      resp = await fetch(`/api/customers/${id}/first-impression/stream`, {
        headers: { Authorization: `Bearer ${API_TOKEN}` },
        signal: ctrl.signal,
      })
    } finally {
      clearTimeout(headerTimer)
    }
    if (!resp.ok || !resp.body) throw new Error(`HTTP ${resp.status}`)
    const reader = resp.body.getReader()
    const decoder = new TextDecoder()
    // 进度看门狗：收到新的完整 SSE 帧才重置；空 chunk 滴漏 / 网关中途停滞都算停滞
    const watchdog = new ProgressWatchdog(12000, '生成停滞，请重试')
    let buf = ''
    try {
      for (;;) {
        const { done, value } = await Promise.race([reader.read(), watchdog.promise])
        if (done) break
        buf += decoder.decode(value, { stream: true })
        let idx: number
        let parsed = false
        while ((idx = buf.indexOf('\n\n')) >= 0) {
          const frame = buf.slice(0, idx)
          buf = buf.slice(idx + 2)
          const line = frame.split('\n').find((l) => l.startsWith('data:'))
          if (!line) continue
          parsed = true
          const d = JSON.parse(line.slice(5).trimStart())
          if (d.type === 'text' && d.text) st.text += d.text
          else if (d.type === 'error') st.error = d.error
          else if (d.type === 'done') st.done = true
          // 必须传新对象：st 是被原地修改的同一引用，setState(同引用) 会被 React bail out 不重渲染
          // （曾导致初印象永远停在首字后的「生成中…」，只有切换客户触发重渲染才恢复）
          st.subs.forEach((cb) => cb({ text: st.text, done: st.done, error: st.error }))
        }
        if (parsed) watchdog.arm()
      }
    } finally {
      watchdog.dispose()
    }
    if (!st.done && !st.error) throw new Error('连接中断')
    st.done = true
  } catch (e) {
    if (e instanceof Error && e.name === 'AbortError') st.error = '连接超时，请重试'
    else st.error = e instanceof Error ? e.message : String(e)
    st.done = true
  }
  st.subs.forEach((cb) => cb({ text: st.text, done: st.done, error: st.error }))
  // 停滞/失败但几乎没产出 → 视为网关抖动，静默重试一次（有正文的失败交给用户手动重试，避免重复大段文字）
  if (st.error && st.text.length < 10 && !retried) {
    st.text = ''
    st.error = undefined
    st.done = false
    await runImpression(id, st, true)
  }
}

/** 重试：丢弃失败/进行中的本地态，下次订阅重新拉流 */
export function resetImpression(id: number) {
  impressionCache.delete(id)
}

/** 产品目录（快捷菜单产品选择弹框） */
export const getProducts = (params: { keyword?: string; page?: number; pageSize?: number } = {}) => {
  const q = new URLSearchParams()
  if (params.keyword) q.set('keyword', params.keyword)
  q.set('page', String(params.page ?? 1))
  q.set('pageSize', String(params.pageSize ?? 100))
  return api<{ products: Product[]; pagination?: { total?: number } }>(`/api/products?${q}`)
}

export const getSessions = (customerId: number) =>
  api<ChatSession[]>(`/api/customers/${customerId}/sessions`)

export const createSession = (customerId: number, title?: string) =>
  api<ChatSession>(`/api/customers/${customerId}/sessions`, {
    method: 'POST',
    body: JSON.stringify({ title: title || '新会话' }),
  })

export const patchSession = (sessionId: string, patch: { title?: string; status?: string }) =>
  api<ChatSession>(`/api/sessions/${sessionId}`, { method: 'PATCH', body: JSON.stringify(patch) })

/** 删除会话（204 无响应体，不能走会 JSON.parse 的 api()） */
export async function deleteSession(sessionId: string): Promise<void> {
  const resp = await fetch(`/api/sessions/${sessionId}`, {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${API_TOKEN}` },
  })
  if (!resp.ok) {
    const detail = await resp.text().catch(() => '')
    throw new Error(`${resp.status} ${detail.slice(0, 200)}`)
  }
}

export const getMessages = (sessionId: string) =>
  api<ChatSession[]>(`/api/sessions/${sessionId}/messages`)

// ---------- 管理页（技能 / 模型 / MCP）----------

export interface AdminSkill {
  name: string
  description: string
  dir: string
  mtime: number
}

export interface AdminSkillDetail {
  name: string
  description: string
  content: string
}

export interface McpServerRow {
  id: number
  name: string
  url: string
  enabled: boolean
  api_token_set: boolean
  api_token: string
}

export interface ModelRow {
  id: number
  name: string
  base_url: string
  model: string
  role: 'main' | 'impression' | 'standby'
  role_label: string
  thinking_budget: number
  max_tokens: number
  enabled: boolean
  token_set: boolean
  token: string
}

export interface ModelInput {
  name: string
  base_url: string
  model: string
  role: string
  enabled: boolean
  token?: string // 留空 = 不修改（编辑时）
  model_id?: number // 草稿测试时留空 token，回落已存模型的 token
  thinking_budget: number
  max_tokens: number
}

export const listSkills = () => api<{ skills: AdminSkill[] }>('/api/admin/skills')

export const getSkill = (name: string) => api<AdminSkillDetail>(`/api/admin/skills/${name}`)

export const createSkill = (p: { name: string; description: string; content: string }) =>
  api<{ name: string }>('/api/admin/skills', { method: 'POST', body: JSON.stringify(p) })

export const updateSkill = (name: string, p: { description: string; content: string }) =>
  api<{ name: string }>(`/api/admin/skills/${name}`, { method: 'PUT', body: JSON.stringify(p) })

export const deleteSkill = (name: string) =>
  api<{ name: string }>(`/api/admin/skills/${name}`, { method: 'DELETE' })

/** 下载技能 zip：带鉴权 fetch → Blob → 触发浏览器下载。 */
async function downloadZip(path: string, filename: string): Promise<void> {
  const resp = await fetch(path, { headers: { Authorization: `Bearer ${API_TOKEN}` } })
  if (!resp.ok) {
    const detail = await resp.text().catch(() => '')
    throw new Error(`${resp.status} ${detail.slice(0, 200)}`)
  }
  const blob = await resp.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}

export const exportSkill = (name: string) =>
  downloadZip(`/api/admin/skills/${name}/export`, `${name}.zip`)

export const exportAllSkills = () =>
  downloadZip('/api/admin/skills/export', 'skills-export.zip')

/** 上传技能 zip（body 为原始文件，非 multipart）。 */
export const importSkills = async (file: File, overwrite = false): Promise<{ imported: string[]; skipped: string[] }> => {
  const resp = await fetch(`/api/admin/skills/import?overwrite=${overwrite}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/zip', Authorization: `Bearer ${API_TOKEN}` },
    body: file,
  })
  if (!resp.ok) {
    const detail = await resp.text().catch(() => '')
    throw new Error(`${resp.status} ${detail.slice(0, 200)}`)
  }
  return resp.json()
}

export const listModels = () => api<{ models: ModelRow[] }>('/api/admin/model')

export const createModel = (p: ModelInput) =>
  api<ModelRow>('/api/admin/model', { method: 'POST', body: JSON.stringify(p) })

export const updateModel = (id: number, p: Partial<ModelInput>) =>
  api<ModelRow>(`/api/admin/model/${id}`, { method: 'PUT', body: JSON.stringify(p) })

export const deleteModel = (id: number) =>
  api<{ ok: boolean }>(`/api/admin/model/${id}`, { method: 'DELETE' })

/** 按行测试连通性（初印象用途关 thinking）。 */
export const testModelRow = (id: number) =>
  api<{ ok: boolean; latency_ms?: number; preview?: string; error?: string; model?: string }>(
    `/api/admin/model/${id}/test`,
    { method: 'POST' },
  )

/** 草稿参数测试（未保存也可测）。 */
export const testModelDraft = (p: ModelInput) =>
  api<{ ok: boolean; latency_ms?: number; preview?: string; error?: string }>(
    '/api/admin/model/test',
    { method: 'POST', body: JSON.stringify(p) },
  )

export const listMcpServers = () => api<{ servers: McpServerRow[] }>('/api/admin/mcp')

export const createMcpServer = (p: { name: string; url: string; enabled: boolean; api_token?: string }) =>
  api<McpServerRow>('/api/admin/mcp', { method: 'POST', body: JSON.stringify(p) })

export const updateMcpServer = (
  id: number,
  p: { name?: string; url?: string; enabled?: boolean; api_token?: string },
) => api<McpServerRow>(`/api/admin/mcp/${id}`, { method: 'PUT', body: JSON.stringify(p) })

export const deleteMcpServer = (id: number) =>
  api<{ ok: boolean }>(`/api/admin/mcp/${id}`, { method: 'DELETE' })

export const testMcpServer = (id: number) =>
  api<{ ok: boolean; tools: { name: string; description: string }[]; error?: string }>(
    `/api/admin/mcp/${id}/test`,
    { method: 'POST' },
  )

export interface ChatHandlers {
  onEvent: (evt: SseEvent) => void
  signal?: AbortSignal
}

/** POST /api/sessions/:id/chat → 解析 SSE data: 帧 */
export async function streamChat(sessionId: string, message: string, handlers: ChatHandlers): Promise<void> {
  const resp = await fetch(`/api/sessions/${sessionId}/chat`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${API_TOKEN}` },
    body: JSON.stringify({ message }),
    signal: handlers.signal,
  })
  if (!resp.ok || !resp.body) {
    const detail = await resp.text().catch(() => '')
    handlers.onEvent({ type: 'error', error: `${resp.status} ${detail.slice(0, 200)}` })
    return
  }
  const reader = resp.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buf += decoder.decode(value, { stream: true })
    let idx: number
    while ((idx = buf.indexOf('\n\n')) >= 0) {
      const frame = buf.slice(0, idx)
      buf = buf.slice(idx + 2)
      const line = frame.split('\n').find((l) => l.startsWith('data:'))
      if (line) handlers.onEvent(JSON.parse(line.slice(5).trimStart()) as SseEvent)
    }
  }
}
