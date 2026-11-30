// FEAT-05：API 客户端（fetch 封装，401 统一跳登录；错误合同 code/message/request_id）
import { useAuthStore } from '../stores/auth'
import { router } from '../router'

export class ApiError extends Error {
  constructor(status, body) {
    super(body?.message || `HTTP ${status}`)
    this.status = status
    this.code = body?.code || 'unknown'
    this.requestId = body?.request_id || ''
    this.retryable = !!body?.retryable
  }
}

async function request(method, path, body) {
  const auth = useAuthStore()
  const headers = { 'Content-Type': 'application/json' }
  if (auth.token) headers['Authorization'] = `Bearer ${auth.token}`
  const resp = await fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  if (resp.status === 401) {
    auth.clearLocal() // 仅本地清理（logout() 会发撤销请求，此处避免递归/多余请求）
    if (router.currentRoute.value.name !== 'login') {
      router.push({ name: 'login', query: { redirect: router.currentRoute.value.fullPath } })
    }
    throw new ApiError(401, { code: 'unauthorized', message: '登录已过期，请重新登录' })
  }
  let data = null
  try {
    data = await resp.json()
  } catch {
    data = null
  }
  if (!resp.ok) throw new ApiError(resp.status, data)
  return data
}

export const api = {
  get: (p) => request('GET', p),
  post: (p, b) => request('POST', p, b ?? {}),
}

// G08/G14：从事件帧提取 event_id（后端放 rawEvent；兼容官方 metadata 位置）
export function eventIdOf(ev) {
  return ev?.rawEvent?.event_id || ev?.metadata?.event_id || ''
}

// G14：任务级游标——从事件帧提取 seq（持久化游标，用于 after= 增量回放）
export function seqOf(ev) {
  return ev?.rawEvent?.seq ?? 0
}

// SSE 消费（F5/G14）：先建任务（幂等键防重复），再 fetch 流式；data: 帧解析、event_id 去重；
// 断线重放通过 /api/tasks/{id}/events?after=<seq> 补齐；取消调用服务端 cancel API 传播。
export async function streamAgentRun({ objective, scenario, client_id, onEvent, signal, onTaskId }) {
  const auth = useAuthStore()
  // 1) 创建任务（REQ-0068 幂等）
  const created = await request('POST', '/api/tasks', {
    objective,
    scenario,
    client_id,
    idempotency_key: `fe-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
  })
  const taskId = created.task.id
  if (onTaskId) onTaskId(taskId) // G14：任务创建即回传，取消可在流式期间调用服务端 cancel
  // 2) 流式运行
  const resp = await fetch('/api/agent/run', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${auth.token}` },
    body: JSON.stringify({ task_id: taskId, query: objective }),
    signal,
  })
  if (!resp.ok || !resp.body) {
    let body = null
    try { body = await resp.json() } catch { /* ignore */ }
    throw new ApiError(resp.status, body)
  }
  const reader = resp.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  const seenIds = new Set()
  let lastSeq = 0
  const dispatch = (ev) => {
    const eid = eventIdOf(ev)
    if (eid) {
      if (seenIds.has(eid)) return // 重放去重（前后端同一 event_id 字段）
      seenIds.add(eid)
    }
    const s = seqOf(ev)
    if (s > lastSeq) lastSeq = s
    onEvent(ev)
  }
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buf += decoder.decode(value, { stream: true })
      let idx
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, idx)
        buf = buf.slice(idx + 2)
        for (const line of frame.split('\n')) {
          if (!line.startsWith('data: ')) continue // 心跳 ": ping" 与注释忽略
          try {
            dispatch(JSON.parse(line.slice(6)))
          } catch { /* 非完整帧忽略 */ }
        }
      }
    }
  } catch (e) {
    // G14：连接中断（非主动取消）→ 通过回放 API 增量补齐 after=lastSeq 之后的事件
    if (e?.name === 'AbortError') throw e
    try {
      const replay = await request('GET', `/api/tasks/${taskId}/events?after=${lastSeq}`)
      for (const r of replay.events || []) {
        if (seenIds.has(r.event_id)) continue
        seenIds.add(r.event_id)
        // FEAT-20261028-51 S3：回放补齐帧与实时帧同结构——带 server_time
        // （agent.js normalizeEventTime 消费），工具名 snake_case 归一。
        const p = r.payload || {}
        // R44/P2：持久 payload 若为官方 wire 帧，扩展字段在 metadata.pba。
        const pba = p.metadata?.pba || {}
        onEvent({
          ...p,
          type: r.event_type,
          toolCallName: p.toolCallName ?? p.tool_call_name ?? pba.toolCallName,
          stepName: p.stepName ?? p.step_name ?? pba.stepName,
          rawEvent: { event_id: r.event_id, seq: r.seq, run_id: r.run_id, agent: r.agent, server_time: r.server_time },
        })
      }
    } catch { /* 回放失败则保留已接收内容 */ }
  }
  return taskId
}

// G14：服务端取消——abort 本地连接并调用任务 cancel API，传播到运行循环
export async function cancelTask(taskId) {
  try {
    await request('POST', `/api/tasks/${taskId}/cancel`)
    return true
  } catch {
    return false // 任务可能已终态或网络失败；本地 abort 已执行
  }
}

// FEAT-20261027-47（R32 §3.1）：人工等待交互——列表/受权答复/续接 run。
// waiting 态任务的答复入口数据源与提交通道；answer 后任务回 pending，
// resumeRun 以新 /api/agent/run 续接（后端会透出 pb.human_answer.v1 恢复引用）。
export async function listInteractions(taskId) {
  return request('GET', `/api/tasks/${taskId}/interactions`)
}

export async function answerInteraction(taskId, interactionId, answer, version) {
  return request('POST', `/api/tasks/${taskId}/interactions/${interactionId}/answer`, { answer, version })
}

export async function resumeTaskRun(taskId, query, { onEvent, signal } = {}) {
  const resp = await fetch('/api/agent/run', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${useAuthStore().token}` },
    body: JSON.stringify({ task_id: taskId, query }),
    signal,
  })
  if (!resp.ok || !resp.body) {
    let body = null
    try { body = await resp.json() } catch { /* ignore */ }
    throw new ApiError(resp.status, body)
  }
  // 续接复用 SSE 帧解析（dispatch 语义同 streamAgentRun：event_id 去重 + onEvent）
  const reader = resp.body.getReader()
  const decoder = new TextDecoder()
  let buf = ''
  const seenIds = new Set()
  const dispatch = (ev, onEvent) => {
    const eid = eventIdOf(ev)
    if (eid) {
      if (seenIds.has(eid)) return
      seenIds.add(eid)
    }
    onEvent(ev)
  }
  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) break
      buf += decoder.decode(value, { stream: true })
      let idx
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, idx)
        buf = buf.slice(idx + 2)
        for (const line of frame.split('\n')) {
          if (!line.startsWith('data: ')) continue
          try { dispatch(JSON.parse(line.slice(6)), (ev) => onEvent?.(ev)) } catch { /* 非完整帧忽略 */ }
        }
      }
    }
  } catch { /* 中断保留已接收内容（可经最近任务恢复时间线） */ }
}
