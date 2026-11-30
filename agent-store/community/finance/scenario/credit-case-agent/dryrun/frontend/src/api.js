import axios from 'axios'
import { HttpAgent } from '@ag-ui/client'

// r3 REQ-0038：双工作空间——business（业务工作台）/ presentation（演示学习空间）
// 全部 API 请求经 X-Workspace 头路由；SSE 用 ?workspace= 查询参数（EventSource 无法带自定义头）。
export const WORKSPACE_KEY = 'loanAgent.workspace'
export const WORKSPACES = { business: '业务工作台', presentation: '演示学习空间' }

export function getWorkspace() {
  return localStorage.getItem(WORKSPACE_KEY) || 'business'
}

export function setWorkspace(id) {
  localStorage.setItem(WORKSPACE_KEY, id === 'presentation' ? 'presentation' : 'business')
}

const http = axios.create({ baseURL: '', timeout: 30000, withCredentials: true })

let unauthorizedHandler = null

/** 登录过期/未登录统一出口：由 App.vue 注册，切回登录页并停止轮询 */
export function setUnauthorizedHandler(fn) {
  unauthorizedHandler = fn
}

// r3：所有请求自动携带 X-Workspace 头（缺省 business，向后兼容）
http.interceptors.request.use((config) => {
  config.headers['X-Workspace'] = getWorkspace()
  return config
})

// 错误提示不直接抛出原始 JSON：优先取后端可读消息，其次给出通用提示。
function errorMessage(detail, fallback) {
  if (typeof detail === 'string' && detail) return detail
  if (Array.isArray(detail)) {
    const msgs = detail.map((d) => d?.msg || d?.message).filter(Boolean)
    if (msgs.length) return msgs.join('；')
  }
  if (detail && typeof detail === 'object') {
    return detail.message || detail.msg || detail.detail || fallback
  }
  return fallback
}

http.interceptors.response.use(
  (res) => res.data,
  (err) => {
    if (err.response?.status === 401) unauthorizedHandler?.()
    const detail = err.response?.data?.detail
    return Promise.reject(new Error(errorMessage(detail, err.message || '请求失败')))
  },
)

export const api = {
  get: (url, params) => http.get(url, { params }),
  post: (url, body) => http.post(url, body ?? {}),
}

/** AG-UI 官方客户端流式调用（@ag-ui/client HttpAgent）：onEvent(evt) 接收每个 AG-UI 事件 */
export async function aguiRun({ threadId, runId, caseId, query }, onEvent) {
  // 每次调用新建 HttpAgent：prepareRunAgentInput 会全量重放 agent.messages，
  // 复用实例会把历史消息一并带给后端；此处保持"一条用户消息一次 run"。
  // 事件对象字段（type/toolCallName/delta/message）与协议 JSON 一致，透传给 onEvent。
  const agent = new HttpAgent({
    url: '/agui/run',
    threadId: threadId || `case-${caseId}`,
    initialState: { caseId },
    initialMessages: [
      // content 为 AG-UI Schema 必填字段：query 缺失时传空串，避免 400
      { id: `msg-${Date.now()}`, role: 'user', content: query || '' },
    ],
    headers: { 'X-Workspace': getWorkspace() },
  })
  await agent.runAgent(
    { runId: runId || `run-${Date.now()}` },
    { onEvent: ({ event }) => onEvent(event) },
  )
}

/** SSE 命名事件订阅（R24/REQ-0016）：后端按 topic 发 event: 命名事件 */
function subscribeNamedEvents(es, topics, onMessage) {
  ;[...topics, 'heartbeat', 'message'].forEach((t) => {
    es.addEventListener(t, (e) => {
      try {
        onMessage(JSON.parse(e.data))
      } catch {
        /* 心跳等非 JSON 载荷 */
      }
    })
  })
  return () => es.close()
}

/** SSE 订阅地址带 workspace 查询参数（EventSource 不支持自定义头） */
function sseUrl(path) {
  const ws = getWorkspace()
  return ws === 'presentation' ? `${path}?workspace=presentation` : path
}

/** 任务级 SSE：订阅已有任务的事件流（G01：不再借 /agui/run 附流避免重复建任务） */
export function streamTaskEvents(taskId, onMessage) {
  const es = new EventSource(sseUrl(`/api/tasks/${taskId}/stream`))
  return subscribeNamedEvents(es, ['run_progress', 'task_status'], onMessage)
}

/** 案件事件总线 SSE：onMessage(msg) 接收每个事件对象 */
export function subscribeCaseEvents(caseId, onMessage) {
  const es = new EventSource(sseUrl(`/api/cases/${caseId}/events`))
  return subscribeNamedEvents(
    es,
    ['task_status', 'run_progress', 'version_landed', 'inbox_updated'],
    onMessage,
  )
}
