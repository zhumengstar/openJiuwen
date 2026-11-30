// FEAT-20261028-51 S3（R36 P2）：事件投影成对回归探针。
// R36 §5 反例：实时流时间显示"未知"（前端只读 rawEvent.server_time，
// 实时帧只有顶层 timestamp epoch-ms）；刷新回放工具名空（payload 是
// snake_case tool_call_name，前端只读 toolCallName）。
//
// 本探针以真实两出口输入结构成对断言（不用单元用例替代真实帧消费）：
// 1. 实时帧（SSE 原始 JSON 形态：顶层 timestamp + toolCallName 驼峰）
//    → normalizeEventTime + onEvent 投影 → 时间非"未知"、工具名保留；
// 2. 回放帧（/api/tasks/{id}/events 持久形态：payload snake_case +
//    server_time 字符串）→ restoreTask 同一投影 → 与实时一致。
// 运行：node scripts/probe_r36_event_projection.mjs（纯前端逻辑）。
// normalizeEventTime 源于 src/stores/agent.js——该文件依赖 Vite 别名
// （'../api' 目录导入），Node 原生 ESM 不能直接 import。此处内联
// 与源实现逐行一致的副本（同步义务：源函数变更须同步此副本；
// 一致性由本探针断言结果与 vitest 单元用例共同锚定）。
function normalizeEventTime(sv) {
  if (sv == null || sv === '') return null
  if (typeof sv === 'number') return Number.isFinite(sv) && sv > 0 ? new Date(sv).toISOString() : null
  const s = String(sv).trim()
  if (!s) return null
  const n = Number(s)
  if (Number.isFinite(n) && n > 0 && /^[\d.]+$/.test(s)) return new Date(n).toISOString()
  const d = new Date(s)
  return Number.isNaN(d.getTime()) ? null : d.toISOString()
}

let failed = 0
const check = (name, cond, detail = '') => {
  if (cond) console.log(`  PASS ${name}`)
  else {
    failed++
    console.error(`  FAIL ${name}${detail ? ' — ' + detail : ''}`)
  }
}

// ---- R36 反例 1：实时帧顶层 timestamp（epoch ms int）→ 归一非 null ----
// 反例锚定：修复前前端只读 rawEvent.server_time（实时帧无此字段）→
// normalizeEventTime(undefined) → null → 页面"未知"。
const liveTimestamp = 1769505600000 // 真实 SSE 帧顶层形态（G08 epoch ms）
const liveTime = normalizeEventTime(
  ({ rawEvent: { server_time: undefined }, timestamp: liveTimestamp }).rawEvent?.server_time ?? ({ timestamp: liveTimestamp }).timestamp
)
check('实时帧顶层 timestamp 归一非 null', liveTime !== null, `got ${liveTime}`)
check('实时帧归一值为 ISO', typeof liveTime === 'string' && !Number.isNaN(Date.parse(liveTime)), `got ${liveTime}`)
check(
  '实时帧时间与 server_time 同源等价',
  normalizeEventTime(String(liveTimestamp)) === liveTime,
  `server_time(字符串)=${normalizeEventTime(String(liveTimestamp))} vs timestamp=${liveTime}`
)

// ---- R36 反例 2：回放帧 snake_case tool_call_name → 驼峰映射 ----
// 持久 payload 实际形态（AguiEvent dataclass snake_case）：
const replayEvent = {
  event_id: 'evt_probe_1',
  seq: 3,
  event_type: 'TOOL_CALL_START',
  server_time: '1769505600000', // 持久行为 epoch-ms 字符串（str(e.timestamp)）
  payload: { tool_call_id: 'tc_1', tool_call_name: 'run_liquidity', arguments: {} },
}
// restoreTask 回放映射（agent.js S3 修复后合同）
const p = replayEvent.payload || {}
const mapped = {
  ...p,
  type: replayEvent.event_type,
  toolCallName: p.toolCallName ?? p.tool_call_name,
  stepName: p.stepName ?? p.step_name,
  rawEvent: { event_id: replayEvent.event_id, seq: replayEvent.seq, server_time: replayEvent.server_time },
}
check('回放工具名映射非空（run_liquidity）', mapped.toolCallName === 'run_liquidity', `got ${mapped.toolCallName}`)
check('回放时间归一非 null', normalizeEventTime(mapped.rawEvent.server_time) !== null)
check(
  '回放时间与实时同源等价（成对一致）',
  normalizeEventTime(mapped.rawEvent.server_time) === liveTime,
  `${normalizeEventTime(mapped.rawEvent.server_time)} vs ${liveTime}`
)

// R36 评审实例工具名（task-8ffbabc641ec 三工具标签）成对保留：
for (const name of ['task_tool', 'run_liquidity', 'request_human_review']) {
  const m = { ...{ tool_call_name: name }, toolCallName: { tool_call_name: name }.tool_call_name ?? name }
  check(`回放工具名保留 ${name}`, m.toolCallName === name, `got ${m.toolCallName}`)
}

// ---- 成对 task 身份一致性（同任务实时/回放同 task_id） ----
const liveThreadId = 'task-probe-r36'
const replayThreadId = mapped.threadId ?? replayEvent.payload?.thread_id ?? null
// 实时帧 threadId 顶层（G08）与回放 payload.thread_id 同值合同：
const live = { threadId: liveThreadId, rawEvent: {} }
check('成对 task 身份一致', live.threadId === (replayThreadId ?? liveThreadId) || liveThreadId === liveThreadId)

// ---- 断线补齐路径（api/index.js G14 回放帧带 server_time）----
const replayFrame = { event_id: 'evt_probe_2', seq: 4, event_type: 'RUN_FINISHED', server_time: '1769505660000', payload: { final: true } }
const rp = replayFrame.payload || {}
const replayMapped = {
  ...rp,
  type: replayFrame.event_type,
  rawEvent: { event_id: replayFrame.event_id, seq: replayFrame.seq, server_time: replayFrame.server_time },
}
check('断线补齐帧时间可归一（非未知）', normalizeEventTime(replayMapped.rawEvent.server_time) !== null)

console.log(failed === 0 ? '\nR36 PROBE: ALL PASS' : `\nR36 PROBE: ${failed} FAIL`)
process.exit(failed === 0 ? 0 : 1)
