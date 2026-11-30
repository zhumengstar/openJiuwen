// T06 前端官方客户端端到端冒烟：@ag-ui/client HttpAgent → 后端 /agui/run。
// R18/B4 扩展双空间：business + presentation 各一轮完整运行流。
// 以子进程启动后端（AGENT_MODE=demo + 临时 STATE_DB），验证：
// 1. 官方客户端组装的标准 RunAgentInput（含 protocolVersion/tools/context/
//    forwardedProps）能被后端 RunAgentInput 校验接受
// 2. SSE 流式接收全部 AG-UI 事件（RUN_STARTED / TOOL_CALL_* / TEXT_MESSAGE_* /
//    RUN_FINISHED），事件实例字段与协议 JSON 同名（toolCallName/delta）
// 3. demo chat 剧本：list_cases + memory_recall 工具调用 + 非空回答
// 4. runAgent 正常 resolve，无 RUN_ERROR
// 5. X-Workspace 头路由：presentation 空间同端点独立运行（REQ-0039.2）
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import net from 'node:net'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { HttpAgent } from '@ag-ui/client'

const FRONTEND = path.dirname(path.dirname(fileURLToPath(import.meta.url)))
const ROOT = path.dirname(FRONTEND)
const BACKEND = path.join(ROOT, 'backend')
const VENV_PY = path.join(ROOT, '.venv', 'Scripts', 'python.exe')

const checks = []
function check(name, ok, detail = '') {
  checks.push([name, !!ok, detail])
  console.log(`${ok ? '[PASS]' : '[FAIL]'} ${name}${detail ? '  ' + detail : ''}`)
}

function freePort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer()
    srv.listen(0, '127.0.0.1', () => {
      const { port } = srv.address()
      srv.close(() => resolve(port))
    })
    srv.on('error', reject)
  })
}

async function waitHealth(base, proc, logPath, timeoutMs = 90000) {
  const deadline = Date.now() + timeoutMs
  let lastErr = null
  while (Date.now() < deadline) {
    if (proc.exitCode !== null) {
      const tail = fs.readFileSync(logPath, 'utf8').slice(-3000)
      throw new Error(`backend exited early (code=${proc.exitCode}):\n${tail}`)
    }
    try {
      const r = await fetch(`${base}/api/health`)
      if (r.ok) {
        const j = await r.json()
        if (j.ok) return
        lastErr = `health body=${JSON.stringify(j)}`
      } else {
        lastErr = `health http=${r.status}`
      }
    } catch (e) {
      lastErr = e.message
    }
    await new Promise((r) => setTimeout(r, 500))
  }
  throw new Error(`backend not healthy in ${timeoutMs}ms: ${lastErr}`)
}

/** 单空间一轮官方客户端运行流，返回事件数组。 */
async function runOnce(base, workspace, caseId) {
  const agent = new HttpAgent({
    url: `${base}/agui/run`,
    headers: { 'X-Workspace': workspace },
    threadId: `case-${caseId}`,
    initialState: { caseId },
    initialMessages: [{ id: `msg-${Date.now()}`, role: 'user', content: '当前案件状态如何？' }],
  })
  const events = []
  let runError = null
  const t0 = Date.now()
  try {
    await agent.runAgent(
      { runId: `run-${Date.now()}` },
      { onEvent: ({ event }) => events.push(event) },
    )
  } catch (e) {
    runError = e
  }
  const types = events.map((e) => e.type)
  check(`[${workspace}] runAgent resolve 无异常`, !runError,
    runError ? String(runError.message || runError).slice(0, 200) : '')
  check(`[${workspace}] RUN_STARTED`, types.includes('RUN_STARTED'))
  const toolStarts = events.filter((e) => e.type === 'TOOL_CALL_START')
  check(`[${workspace}] TOOL_CALL_START >= 2（list_cases/memory_recall）`, toolStarts.length >= 2,
    `n=${toolStarts.length} names=[${toolStarts.map((e) => e.toolCallName).join(',')}]`)
  const text = events.filter((e) => e.type === 'TEXT_MESSAGE_CONTENT')
    .map((e) => e.delta).join('')
  check(`[${workspace}] TEXT_MESSAGE_CONTENT 非空`, text.length > 0, `len=${text.length}`)
  check(`[${workspace}] RUN_FINISHED 终态`, types[types.length - 1] === 'RUN_FINISHED',
    `last=${types[types.length - 1]}`)
  check(`[${workspace}] 无 RUN_ERROR`, !types.includes('RUN_ERROR'))
  check(`[${workspace}] 事件实例字段可读（toolCallName/delta）`,
    toolStarts.every((e) => typeof e.toolCallName === 'string')
      && events.some((e) => e.type === 'TEXT_MESSAGE_CONTENT' && typeof e.delta === 'string'))
  console.log(`[INFO] [${workspace}] elapsed=${((Date.now() - t0) / 1000).toFixed(1)}s events=${events.length}`)
  return events
}

async function main() {
  const tmpdir = fs.mkdtempSync(path.join(os.tmpdir(), 'agui-smoke-'))
  const logPath = path.join(tmpdir, 'server.log')
  const port = await freePort()
  const base = `http://127.0.0.1:${port}`
  const env = {
    ...process.env,
    AGENT_MODE: 'demo',
    STATE_DB: path.join(tmpdir, 'state.db'),
    MEMORY_ROOT: path.join(tmpdir, 'memory'),
    A2A_PUBLIC_URL: base,
    PYTHONPATH: BACKEND,
  }
  const logF = fs.openSync(logPath, 'w')
  const proc = spawn(VENV_PY, ['-m', 'uvicorn', 'app:app', '--host', '127.0.0.1',
    '--port', String(port), '--log-level', 'warning'],
  { cwd: tmpdir, env, stdio: ['ignore', logF, logF] })

  try {
    await waitHealth(base, proc, logPath)
    // 双空间各自 seed：demo reset 仅演示空间（需 X-Workspace 头）；
    // business 空间用临时 seed 脚本初始化（STATE_DB 独立库，启动时
    // auto-seed 的标准演示场景）
    await fetch(`${base}/api/demo/reset`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Workspace': 'presentation' },
      body: JSON.stringify({ scenario: 'standard-demo' }),
    }).then((r) => r.json())
    const [bizCases, presCases] = await Promise.all([
      fetch(`${base}/api/cases`).then((r) => r.json()),
      fetch(`${base}/api/cases`, { headers: { 'X-Workspace': 'presentation' } }).then((r) => r.json()),
    ])
    if (!bizCases.length || !presCases.length) {
      throw new Error(`cases empty: business=${bizCases.length} presentation=${presCases.length}`)
    }
    const bizCaseId = bizCases[0].caseId
    const presCaseId = presCases[0].caseId
    console.log(`[INFO] port=${port} business=${bizCaseId} presentation=${presCaseId} log=${logPath}`)

    // ① business 空间（缺省）
    await runOnce(base, 'business', bizCaseId)
    // ② presentation 空间（X-Workspace 头路由，REQ-0039.2）
    await runOnce(base, 'presentation', presCaseId)
  } finally {
    proc.kill()
    fs.closeSync(logF)
  }
  const failed = checks.filter(([, ok]) => !ok)
  console.log(`\n=== AG-UI client smoke: ${checks.length - failed.length}/${checks.length} PASS (server log: ${logPath}) ===`)
  process.exit(failed.length ? 1 : 0)
}

main().catch((e) => {
  console.error(e)
  process.exit(1)
})
