<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ApiError, api, errText, getToken } from '@/api/client'
import type { AgUiEvent } from '@/api/types'
import { useCustomer } from '@/stores/customer'
import { useSession } from '@/stores/session'

// 安全 Markdown 渲染——模型回答按 Markdown 生成（标题/列表/表格），
// 纯文本插值会把 # ** | 全部原样显示。此处做最小安全渲染：
// 1) 先 HTML 转义全部内容（不可信输入先当纯文本）；
// 2) 再在其上做受限的 Markdown 子集替换（标题/粗斜体/行内代码/列表/表格/
//    段落换行），不使用 v-html 直接注入原始输出，也不引入 markdown-it
//    依赖——白名单子集在转义后的字符串上生成，天然无 XSS 面。
const MD_SAFE = {
  esc: (s: string) =>
    s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;'),
  inline: (s: string) =>
    s
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
      .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>')
}

function renderMd(text: string): string {
  const lines = MD_SAFE.esc(text).split('\n')
  const out: string[] = []
  let listOpen = false
  let tableRows: string[][] = []
  const closeList = () => {
    if (listOpen) { out.push('</ul>'); listOpen = false }
  }
  const flushTable = () => {
    if (!tableRows.length) return
    const [head, ...body] = tableRows
    const th = head.map(c => `<th>${MD_SAFE.inline(c)}</th>`).join('')
    const trs = body.map(r => `<tr>${r.map(c => `<td>${MD_SAFE.inline(c)}</td>`).join('')}</tr>`).join('')
    out.push(`<table class="md-table"><thead><tr>${th}</tr></thead><tbody>${trs}</tbody></table>`)
    tableRows = []
  }
  for (const raw of lines) {
    const line = raw.trimEnd()
    // 表格行：| a | b |
    if (/^\|.*\|$/.test(line.trim())) {
      closeList()
      const cells = line.trim().slice(1, -1).split('|').map(c => c.trim())
      // 分隔行 |---|---| 跳过（样式由 CSS 承担）
      if (!cells.every(c => /^:?-{2,}:?$/.test(c))) tableRows.push(cells)
      continue
    }
    flushTable()
    if (!line.trim()) { closeList(); continue }
    const h = line.match(/^(#{1,4})\s+(.*)$/)
    if (h) {
      closeList()
      const lv = h[1].length
      out.push(`<div class="md-h md-h${lv}">${MD_SAFE.inline(h[2])}</div>`)
      continue
    }
    const li = line.match(/^\s*[-*]\s+(.*)$/)
    if (li) {
      if (!listOpen) { out.push('<ul>'); listOpen = true }
      out.push(`<li>${MD_SAFE.inline(li[1])}</li>`)
      continue
    }
    closeList()
    out.push(`<p class="md-p">${MD_SAFE.inline(line)}</p>`)
  }
  closeList()
  flushTable()
  return out.join('')
}

interface Msg {
  role: 'user' | 'agent'
  text: string
  meta?: string
  conclusion?: string
  evidence?: string
  next?: string
}

const customer = useCustomer()
const session = useSession()
const query = ref('这个客户当前有哪些需求？')
const msgs = ref<Msg[]>([])
const runEvents = ref<AgUiEvent[]>([])
const error = ref('')
const busy = ref(false)
const skills = ref<Array<Record<string, any>>>([])
const recall = ref<Array<Record<string, any>>>([])
const purpose = ref('customer_service')

// 数据用途（对齐原版 purpose-select：决定本轮可引用的关系上下文范围）
const purposes = [
  { value: 'customer_service', label: '日常服务' },
  { value: 'family_governance', label: '家庭治理' },
  { value: 'kyc_ubo', label: 'KYC/UBO' },
  { value: 'risk', label: '风险管理' }
]

// 五专家 + 总管（对齐原版左侧专家选择；后端为单 Agent，此处仅作提问视角提示）
const experts = [
  { key: 'insight', name: '客户洞察专家', icon: '🧠', desc: '解读 360 画像与意图' },
  { key: 'segment', name: '客群圈选专家', icon: '👥', desc: '自然语言圈选客户' },
  { key: 'churn', name: '流失预警专家', icon: '⚠️', desc: '识别流失风险信号' },
  { key: 'advisor', name: '产品投顾专家', icon: '💡', desc: '匹配产品与话术' },
  { key: 'ops', name: '画像运营专家', icon: '🛠️', desc: '标签与画像治理' }
]
const activeExpert = ref('insight')

// 工具目录动态化——经 /api/agent/tools 读取 build_tools 实际构建
// 的真实工具清单（与真实运行同一出口），不再硬编码把已接入的圈选/漏斗/
// 转介包工具标"规划/未接入"。加载失败时如实显示"目录不可用"，不回退到
// 过期硬编码清单冒充真实能力。
const toolCatalog = ref<Array<{ name: string; description?: string; status: 'available' }>>([])
const toolCatalogError = ref('')

async function loadToolCatalog() {
  toolCatalogError.value = ''
  try {
    const resp = await api.get<{ items: Array<{ name: string; description?: string }>; total: number }>(
      '/api/agent/tools'
    )
    toolCatalog.value = (resp.items ?? []).map((t) => ({
      name: t.name,
      description: t.description,
      status: 'available' as const
    }))
  } catch (e) {
    toolCatalog.value = []
    toolCatalogError.value = errText(e)
  }
}

// 运行模式显示：DeepAgent 主+子为真实模型主链
const agentModeLabel = computed(() => {
  const mode = session.status?.sdk.agent_mode
  if (mode === 'openjiuwen_deepagent') return '运行模式：DeepAgent（主智能体+领域专家子智能体）'
  if (mode === 'openjiuwen_react') return '运行模式：OpenJiuwen ReAct'
  return '运行模式：规则降级'
})

const suggestions = [
  '这个客户当前有哪些需求？',
  '总结客户的状态与依据',
  '客户适合什么产品？',
  '当前证据不足以确认的有哪些？'
]

async function loadContext() {
  if (!customer.list.length) await customer.load()
  try {
    skills.value = (await api.get<{ items: any[] }>('/api/skills')).items
  } catch {
    skills.value = []
  }
  await loadToolCatalog()
  await doRecall()
}

async function doRecall() {
  if (!customer.selectedId) {
    recall.value = []
    return
  }
  try {
    const resp = await api.get<{ items: any[] }>(
      `/api/memory/recall?customer_id=${encodeURIComponent(customer.selectedId)}&query=${encodeURIComponent(query.value)}`
    )
    recall.value = resp.items
  } catch {
    recall.value = []
  }
}

onMounted(loadContext)
watch(() => customer.selectedId, doRecall)
// 身份变化（登出/切换角色）清理消息、运行事件与召回，
// 不让上一身份的会话内容残留到新身份
// 同时作废上一身份的进行中运行——递增代际、中止旧 reader 并复位
// 取消标志/忙碌态，旧 run 的流事件与轮询收敛不再写入新身份界面。
watch(
  () => session.actor,
  () => {
    runEpoch.value += 1
    streamAbort.value?.abort()
    streamAbort.value = null
    cancelRequested.value = false
    busy.value = false
    streaming.value = false
    msgs.value = []
    runEvents.value = []
    recall.value = []
    error.value = ''
    activeRunId.value = ''
  }
)

function pushAsk() {
  msgs.value.push({ role: 'user', text: query.value })
}

function pushAnswer(text: string, meta?: string) {
  msgs.value.push({ role: 'agent', text: text || '（无输出）', meta })
}

// AG-UI 事件摘要（运行事件表展示）
function aguiSummary(evt: AgUiEvent): string {
  if (evt.type === 'TEXT_MESSAGE_CONTENT') return String(evt.delta ?? '')
  if (evt.type === 'TOOL_CALL_START') return String(evt.toolCallName ?? '')
  if (evt.type === 'TOOL_CALL_ARGS') return String(evt.delta ?? '')
  if (evt.type === 'TOOL_CALL_RESULT') return String(evt.content ?? '').slice(0, 160)
  if (evt.type === 'RUN_ERROR') return String(evt.message ?? '')
  if (evt.type === 'CUSTOM') return JSON.stringify(evt.value ?? {}).slice(0, 160)
  if (evt.metadata) return JSON.stringify(evt.metadata).slice(0, 160)
  return ''
}

// tri-section 结构化输出：结论 / 依据 / 下一步（对齐原版三色）
function pushTri(resp: Record<string, any>) {
  const fvi = (resp.fact_vs_inference ?? {}) as Record<string, any[]>
  const conclusions = fvi.inferences ?? []
  const unknowns = fvi.unknowns ?? []
  // SDK 同步结果 tool_results 恒空，不能据此推断未调用工具；以 tool_trace 为准
  const trace: Array<Record<string, any>> = resp.tool_trace ?? []
  const calledTools = [...new Set(trace.map((t: Record<string, any>) => String(t.tool)).filter(Boolean))]
  msgs.value.push({
    role: 'agent',
    text: String(resp.answer ?? ''),
    meta: `模式 ${resp.mode ?? ''}${resp.memory?.mode ? ' · 记忆 ' + resp.memory.mode : ''}`,
    conclusion: conclusions.length
      ? `基于受控状态推断：${conclusions.join('、')}（推断层，须以证据复核）`
      : '结论：当前回答仅引用受控事实，未生成新推断。',
    evidence: calledTools.length
      ? `依据：调用工具 ${calledTools.join('、')}，读取经授权裁剪后的状态（见运行事件轨迹）。`
      : '依据：本次运行未调用工具。',
    next: unknowns.length
      ? `证据不足待确认：${unknowns.join('、')}；AI 生成不等于已发送。`
      : '下一步：如需触达，请在行动中心走预检与状态迁移。'
  })
  for (const t of trace) {
    runEvents.value.push({ type: 'CUSTOM', name: 'tool_trace', value: t })
  }
}

async function ask() {
  // 以角色可见列表解析出的客户为准，selectedId 残留不可触发发送
  if (!customer.selected || busy.value) return
  busy.value = true
  error.value = ''
  runEvents.value = []
  // 新运行开始即作废旧 run 的轮询/收敛写回
  runEpoch.value += 1
  // 捕获本次运行的代际——迟到的成功/异常响应不得写入新运行
  // 或新身份的界面（旧请求由后续运行/身份切换接管后只允许丢弃结果）。
  const epoch = runEpoch.value
  pushAsk()
  // 普通发送前端有 40 秒硬超时（AbortController），
  // 但后端运行继续并最终成功——用户侧结果丢失且可能重试造成重复调用。
  // 合同：客户端预生成 run_id 随请求提交；超时 Abort 后凭 run_id 轮询
  // GET /api/agent/runs/{run_id} 回读同一 run 的终态结果（不静默重跑）。
  const runId = `ui-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
  try {
    const resp = await api.postWithTimeout<Record<string, any>>(
      '/api/agent/runs',
      { customer_id: customer.selectedId, query: query.value, purpose: purpose.value, run_id: runId },
      40000,
      // 普通发送与 SSE 同一 purpose 出口：body.purpose 与
      // X-Purpose 一致，选家庭/KYC/risk 后不再触发 422 合同拒绝
      { 'X-Purpose': purpose.value }
    )
    // 代际已变（新 run/身份切换接管）时丢弃本次成功结果
    if (runEpoch.value !== epoch) return
    pushTri(resp)
    await doRecall()
  } catch (e) {
    // 过期运行的异常/恢复不得把提示写入新运行或新身份界面
    if (runEpoch.value !== epoch) return
    // 超时/中断不等于运行失败——后端继续执行并持久化终态；
    // 凭 run_id 轮询回读同一 run（最多再等 120 秒），恢复结果交付。
    // 网络中断单独提示（与 Abort 恢复路径分开），不冒充运行失败。
    if (isAbortError(e)) {
      await recoverRunResult(runId)
    } else if (isNetworkError(e)) {
      error.value = `网络中断：请求未送达或连接已断开；可重新发送（run_id: ${runId}）`
    } else {
      error.value = errText(e)
    }
  } finally {
    // 代际已变时不清理新运行的忙碌态
    if (runEpoch.value === epoch) busy.value = false
    // 运行终态后刷新顶部健康提示（成功/失败都改变采样窗口），无需 F5
    session.loadStatus().catch(() => {})
  }
}

// 判断请求是否被 Abort（前端超时中止；与服务器错误区分）
function isAbortError(e: unknown): boolean {
  return e instanceof DOMException && e.name === 'AbortError'
}

// 区分主动取消与网络中断——主动取消（用户点取消/
// 前端超时后后端已持 persisted cancelled 终态）显示"已取消"；网络中断
// （TypeError/fetch 网络层失败）单独提示"网络中断"，不统一报 network error
// 掩盖真实语义。
function isNetworkError(e: unknown): boolean {
  if (e instanceof TypeError) return true
  if (e instanceof DOMException && e.name === 'NetworkError') return true
  return false
}

// 后端已受理即预登记 AIRun（accepted→running），
// 执行中 GET 不再 404；404 仅剩"执行前拦截（授权拒绝/未知客户）无记录"或
// 预登记提交与超时 Abort 之间的微小竞态。对前两次 404 继续轮询（不把首次
// 404 当"运行未建立"立即终止，恢复窗口照常生效），之后按未建立停止。
async function recoverRunResult(runId: string) {
  const maxAttempts = 12
  const intervalMs = 10000
  const toleratedNotFound = 2
  // 回读窗口内可能开始新运行/切换身份——代际变化后停止写界面，
  // 旧 run 结果不得覆盖新 run 或新身份的会话状态。
  const epoch = runEpoch.value
  const waitingMsg: Msg = { role: 'agent', text: '生成时间较长，正在等待同一运行的结果…' }
  msgs.value.push(waitingMsg)
  const dropWaiting = () => {
    const idx = msgs.value.indexOf(waitingMsg)
    if (idx >= 0) msgs.value.splice(idx, 1)
  }
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    if (runEpoch.value !== epoch) {
      dropWaiting()
      return
    }
    try {
      const run = await api.get<{
        status: string
        result_text: string
        error_summary?: string
        error_category?: string
        tool_trace?: Array<Record<string, any>>
      }>(`/api/agent/runs/${runId}`)
      if (runEpoch.value !== epoch) {
        dropWaiting()
        return
      }
      if (run.status === 'finished') {
        dropWaiting()
        // 与即时返回同一 tri-section 展示（答案/工具轨迹）
        pushTri({ answer: run.result_text, tool_trace: run.tool_trace ?? [] })
        error.value = ''
        await doRecall()
        return
      }
      if (run.status === 'failed') {
        dropWaiting()
        error.value = `运行失败：${run.error_summary || '未知错误（见运行审计）'}`
        return
      }
      if (run.status === 'cancelled' || run.error_category === 'cancelled') {
        dropWaiting()
        // 主动取消语义与网络中断分开——后端 persisted cancelled
        // 终态如实显示"已取消"，不再统一 network error 措辞
        error.value = '运行已取消（用户主动取消，结果未生成）'
        return
      }
      // running/accepted：继续轮询
    } catch (e) {
      // 异常路径同样受代际约束——旧 404/网络波动在代际变化后
      // 不得把"运行未建立"等提示写进新运行或新身份界面。
      if (runEpoch.value !== epoch) {
        dropWaiting()
        return
      }
      // 404：前 toleratedNotFound 次视为竞态继续等待；之后判定未建立
      //（执行前拦截无 AIRun 记录）停止。其余（网络波动）继续按窗口重试。
      if (e instanceof ApiError && e.status === 404) {
        if (attempt >= toleratedNotFound) {
          dropWaiting()
          error.value = `运行未建立（可能被授权拦截）：${errText(e)}`
          return
        }
      }
    }
    await new Promise(resolve => setTimeout(resolve, intervalMs))
  }
  // 超出恢复窗口：给出可理解终态提示，保留 run_id 供用户/排障查询
  // 末次定时等待之后同样校验代际，旧超窗提示不得写回新界面
  if (runEpoch.value !== epoch) {
    dropWaiting()
    return
  }
  dropWaiting()
  error.value = `运行 ${runId} 仍在执行，已超出等待窗口；结果已持久化，可稍后在审计记录中查询（run_id: ${runId}）`
}

const streaming = ref(false)
const activeRunId = ref('')
// 运行代际——新运行开始或身份切换即递增；异步收敛（settleCancelled）
// 与超时回读（recoverRunResult）只在代际未变时写界面，旧 run 的轮询结果
// 不得覆盖新 run 或新身份的界面状态。
const runEpoch = ref(0)
// 用户主动取消标志——POST /cancel 成功后置位；
// stream() 的 catch/收尾按该标志把"读流被取消打断"归因于主动取消，
// 与网络中断（TypeError/NetworkError）分开提示，不冒充 network error。
const cancelRequested = ref(false)
// 本次流式请求的中止句柄——取消确认后主动中止自己的 reader，
// 不依赖服务端连接是否及时关闭，finally 一定释放 busy。
const streamAbort = ref<AbortController | null>(null)

async function cancelStream() {
  if (!activeRunId.value) return
  const runId = activeRunId.value
  // 捕获发起取消时的代际与本次运行的 reader。POST 返回后若该运行
  // 已被新 run/身份切换接管（或已自行收尾），旧取消响应只允许丢弃——不得
  // 中止当前 reader、不得把"已取消"提示写到新界面，也不得启动旧收敛。
  const epoch = runEpoch.value
  const controller = streamAbort.value
  let accepted = false
  try {
    const resp = await api.post<Record<string, any>>(`/api/agent/runs/${runId}/cancel`)
    accepted = resp?.cancelled !== false
  } catch {
    /* 服务端无活动流时静默 */
  }
  if (!accepted) return
  if (runEpoch.value !== epoch || activeRunId.value !== runId) return
  cancelRequested.value = true
  error.value = '运行已取消（用户主动取消，结果未生成）'
  // 主动结束本次读流；随后的 settleCancelled 以同一 run 的权威终态确认。
  controller?.abort()
  void settleCancelled(runId)
}

// 取消后的权威收敛——页面状态以持久 AIRun 终态为准；
// 若取消请求晚于正常完成，则如实展示已完成结果，不冒充"已取消"。
// 取消与失败是两个终态——failed 不再并入"已取消"文案，按
// status/error_category 与 error_summary 如实呈现；代际变化（新 run/换身份）
// 后丢弃本次轮询结果。
// 调用方（cancelStream）在启动收敛前已校验代际与运行归属；
// 旧操作已失效时不再启动收敛。
async function settleCancelled(runId: string) {
  const epoch = runEpoch.value
  for (let attempt = 0; attempt < 20; attempt++) {
    if (runEpoch.value !== epoch) return
    try {
      const run = await api.get<{
        status: string
        result_text: string
        error_summary?: string
        error_category?: string
        tool_trace?: Array<Record<string, any>>
      }>(`/api/agent/runs/${runId}`)
      if (runEpoch.value !== epoch) return
      if (run.status === 'finished') {
        error.value = ''
        pushTri({ answer: run.result_text, tool_trace: run.tool_trace ?? [] })
        return
      }
      if (run.status === 'cancelled' || run.error_category === 'cancelled') {
        error.value = '运行已取消（用户主动取消，结果未生成）'
        return
      }
      if (run.status === 'failed') {
        // 失败不得冒充用户取消：显示真实失败摘要（安全摘要，非原始异常）
        error.value = `运行失败：${run.error_summary || '未知错误（见运行审计）'}`
        return
      }
    } catch {
      /* 终态尚未落库：短暂等待后重试 */
    }
    await new Promise(resolve => setTimeout(resolve, 300))
  }
}

async function stream() {
  if (!customer.selected || busy.value) return
  busy.value = true
  streaming.value = true
  error.value = ''
  runEvents.value = []
  cancelRequested.value = false
  runEpoch.value += 1
  const epoch = runEpoch.value
  pushAsk()
  const runId = `ui-${Date.now()}`
  activeRunId.value = runId
  const abort = new AbortController()
  streamAbort.value = abort
  let answer = ''
  let mode = ''
  try {
    // AG-UI 标准传输：POST RunAgentInput → SSE 事件流（16 类标准事件）
    const resp = await fetch('/api/agent/run', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${getToken()}`,
        'X-Purpose': purpose.value,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        runId,
        threadId: `th-${runId}`,
        messages: [{ id: `m-${runId}`, role: 'user', content: query.value }],
        metadata: { customer_id: customer.selectedId }
      }),
      signal: abort.signal
    })
    const reader = resp.body?.getReader()
    const decoder = new TextDecoder()
    let buf = ''
    while (reader) {
      // 新 run/身份切换后停止读取，旧流事件不得写入新界面
      if (runEpoch.value !== epoch) break
      const { done, value } = await reader.read()
      if (done) break
      buf += decoder.decode(value, { stream: true })
      const parts = buf.split('\n\n')
      buf = parts.pop() ?? ''
      for (const part of parts) {
        const line = part.replace(/^data:\s*/, '')
        if (!line) continue
        try {
          const evt = JSON.parse(line) as AgUiEvent
          runEvents.value.push(evt)
          if (evt.type === 'RUN_STARTED') {
            mode = String((evt.metadata as Record<string, any> | undefined)?.mode ?? '')
          }
          if (evt.type === 'RUN_FINISHED') {
            // 服务端取消终态（RUN_FINISHED.metadata.status=cancelled）
            // 立即收敛，不再等连接关闭；按钮由 finally 统一释放。
            const finishedStatus = String((evt.metadata as Record<string, any> | undefined)?.status ?? '')
            if (finishedStatus === 'cancelled') {
              cancelRequested.value = true
              error.value = '运行已取消（用户主动取消，结果未生成）'
            }
          }
          if (evt.type === 'RUN_ERROR') {
            // 完整处理服务端 error 终态，不静默吞掉
            error.value = `流式运行失败：${String(evt.message ?? '未知错误')}`
          }
          if (evt.type === 'TEXT_MESSAGE_CONTENT') {
            answer += String(evt.delta ?? '')
            const last = msgs.value[msgs.value.length - 1]
            if (last && last.role === 'agent') last.text = answer
            else pushAnswer(answer, mode ? `模式 ${mode} · SSE 流式` : 'SSE 流式')
          }
        } catch {
          /* 忽略解析失败 */
        }
      }
    }
    if (runEpoch.value === epoch && !answer && !cancelRequested.value) pushAnswer('（流式无文本输出）', 'SSE 流式')
    await doRecall()
  } catch (e) {
    // 三类失败语义分开——
    // 1) 主动取消（用户点取消，后端已 POST /cancel）：流被服务端终止，
    //    显示"已取消"，不冒充运行失败或网络错误；
    // 2) 网络中断（fetch 网络层 TypeError/NetworkError）：单独提示；
    // 3) 其余按原错误文案。
    // 本次读取已被新 run/身份切换取代时不再改写界面。
    if (runEpoch.value !== epoch) {
      /* 旧运行已被取代：丢弃本次错误文案 */
    } else if (cancelRequested.value) {
      error.value = '运行已取消（用户主动取消，结果未生成）'
    } else if (isNetworkError(e)) {
      error.value = `网络中断：请求未送达或连接已断开；可重新发送（run_id: ${runId}）`
    } else {
      error.value = errText(e)
    }
  } finally {
    // 代际已变（新 run/身份切换接管）时不清理新运行的忙碌与句柄
    if (runEpoch.value === epoch) {
      streamAbort.value = null
      busy.value = false
      streaming.value = false
      activeRunId.value = ''
    }
    // SSE 终态后同样刷新健康提示
    session.loadStatus().catch(() => {})
  }
}
</script>

<template>
  <div class="agent-layout">
    <!-- 左侧：专家 / 工具 / 用途 / 记忆（对齐原版 agent-side） -->
    <div class="agent-side">
      <div class="cp-card">
        <div class="card-title">智能体专家</div>
        <div
          v-for="e in experts"
          :key="e.key"
          class="expert-item"
          :class="{ active: activeExpert === e.key }"
          @click="activeExpert = e.key"
        >
          <span class="expert-icon">{{ e.icon }}</span>
          <div>
            <div class="expert-name">{{ e.name }}</div>
            <div class="expert-desc">{{ e.desc }}</div>
          </div>
        </div>
      </div>

      <div class="cp-card">
        <div class="card-title">工具目录<span class="sub">实际运行契约 · 动态同步</span></div>
        <div class="tag-group">
          <el-tag
            v-for="t in toolCatalog"
            :key="t.name"
            size="small"
            type="success"
            effect="plain"
            :title="t.description ?? t.name"
          >{{ t.name }}</el-tag>
        </div>
        <p v-if="toolCatalogError" class="small" style="color: #e6a23c; margin: 8px 0 0">
          工具目录加载失败：{{ toolCatalogError }}（不显示过期清单冒充真实能力）
        </p>
        <p v-else-if="!toolCatalog.length" class="small muted" style="margin: 8px 0 0">
          当前权限范围内未构建工具目录（无可用客户主体）。
        </p>
        <p class="small muted" style="margin: 8px 0 0">
          {{ agentModeLabel }}
        </p>
      </div>

      <div class="cp-card">
        <div class="card-title">业务技能</div>
        <div v-for="s in skills" :key="s.name" class="skill-row">
          <b class="small">{{ s.name }}</b>
          <span class="small muted">v{{ s.version }}</span>
          <el-tag size="small" :type="s.enabled ? 'success' : 'info'">{{ s.enabled ? '启用' : '停用' }}</el-tag>
          <el-tag v-if="!s.spec_compliant" size="small" type="danger">规范问题</el-tag>
        </div>
        <p v-if="!skills.length" class="small muted">无技能</p>
      </div>

      <div class="cp-card">
        <div class="card-title">记忆召回<span class="sub">须重验</span></div>
        <div v-for="(r, i) in recall" :key="i" class="recall-item">{{ r.content }}</div>
        <p v-if="!recall.length" class="small muted">暂无可召回记忆</p>
        <p class="small muted" style="margin-bottom: 0">记忆不替代 Evidence/Claim/State。</p>
      </div>
    </div>

    <!-- 右侧：聊天主区（对齐原版 agent-chat） -->
    <div class="agent-main">
      <div class="agent-chat">
        <div class="chat-log">
          <div v-if="!msgs.length" class="chat-empty">
            当前客户：{{ customer.selected?.name ?? '未选择' }}。
            受控话术：证据不足时说「当前证据不足以确认该结论」；越权时说「当前权限/用途无法查看该信息」。
          </div>
          <div v-for="(m, i) in msgs" :key="i" class="msg-row" :class="m.role">
            <div>
              <div
                v-if="m.role === 'agent'"
                class="bubble ai-bubble md-body"
                v-html="renderMd(m.text)"
              ></div>
              <div v-else class="bubble user-bubble">{{ m.text }}</div>
              <div v-if="m.meta" class="msg-meta">{{ m.meta }}</div>
              <template v-if="m.role === 'agent' && (m.conclusion || m.evidence || m.next)">
                <!-- 结论/依据/下一步默认收起、按需展开，避免
                     结构化区块把 6 条回答挤出可视区；内容仍是完整原文 -->
                <details class="tri-details">
                  <summary class="tri-summary">结构化解读（结论 / 依据 / 下一步）</summary>
                  <div v-if="m.conclusion" class="tri-section sec-conclusion">
                    <div class="tri-label">结论</div>{{ m.conclusion }}
                  </div>
                  <div v-if="m.evidence" class="tri-section sec-evidence">
                    <div class="tri-label">依据</div>{{ m.evidence }}
                  </div>
                  <div v-if="m.next" class="tri-section sec-next">
                    <div class="tri-label">下一步</div>{{ m.next }}
                  </div>
                </details>
              </template>
            </div>
          </div>
          <div v-if="busy" class="small muted">正在生成，请稍候…</div>
        </div>

        <div class="sugg-row">
          <el-tag
            v-for="s in suggestions"
            :key="s"
            class="sugg"
            effect="plain"
            @click="query = s"
          >{{ s }}</el-tag>
        </div>

        <div class="input-area">
          <!-- 客户内联选择：窄视口下左侧列表被隐藏（styles.css ≤900px 断点）时，
               工作台自身仍可完成选客户→提问闭环，发送按钮不再无入口可选 -->
          <el-select
            v-model="customer.selectedId"
            class="cust-el"
            filterable
            placeholder="选择客户"
            title="选择客户"
          >
            <el-option
              v-for="c in customer.list"
              :key="c.id"
              :value="c.id"
              :label="`${c.name}（${c.id}）`"
            />
          </el-select>
          <el-select v-model="purpose" class="purpose-el" size="default" title="数据用途：决定本轮可引用的关系上下文范围">
            <el-option v-for="p in purposes" :key="p.value" :value="p.value" :label="p.label" />
          </el-select>
          <el-input
            v-model="query"
            type="textarea"
            :rows="2"
            placeholder="向智能体提问（引用客户状态，不放宽权限）"
            @keydown.ctrl.enter.prevent="ask"
          />
          <el-button type="primary" :disabled="busy || !customer.selected" @click="ask">发送</el-button>
          <el-button :disabled="busy || !customer.selected" @click="stream">流式（SSE）</el-button>
          <el-button v-if="streaming" type="warning" plain @click="cancelStream">取消</el-button>
        </div>
        <p v-if="error" class="small" style="color: #f56c6c; margin: 0 12px 8px">{{ error }}</p>
      </div>

      <!-- 运行事件默认折叠、限高可滚——1280×720 等常见视口下
           token 级 AG-UI 明细表不再挤占回答区（原 6 条回答仅约 1 行可见）；
           展开时也限高 260px，工具轨迹仍可用 -->
      <el-collapse v-if="runEvents.length" class="run-events-collapse">
        <el-collapse-item name="events">
          <template #title>
            <div class="card-title" style="margin: 0">
              运行事件（AG-UI）
              <span class="sub">{{ runEvents.length }} 条 · 默认折叠，展开限高</span>
            </div>
          </template>
          <el-table :data="runEvents" size="small" max-height="260">
            <el-table-column type="index" label="#" width="50" />
            <el-table-column prop="type" label="类型" width="190">
              <template #default="{ row }">
                <el-tag size="small" type="info" effect="plain">{{ row.type }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="内容">
              <template #default="{ row }">
                <code class="mono">{{ aguiSummary(row) }}</code>
              </template>
            </el-table-column>
          </el-table>
        </el-collapse-item>
      </el-collapse>
    </div>
  </div>
</template>

<style scoped>
/* AI 气泡 Markdown 渲染样式（安全子集：标题/列表/表格/段落） */
.md-body :deep(p.md-p) { margin: 4px 0; line-height: 1.7; }
.md-body :deep(div.md-h) { font-weight: 600; color: #303133; margin: 10px 0 4px; }
.md-body :deep(div.md-h1) { font-size: 15px; }
.md-body :deep(div.md-h2) { font-size: 14px; }
.md-body :deep(div.md-h3), .md-body :deep(div.md-h4) { font-size: 13px; }
.md-body :deep(ul) { margin: 4px 0; padding-left: 20px; }
.md-body :deep(li) { margin: 2px 0; line-height: 1.7; }
.md-body :deep(code) {
  background: #f4f4f5; border-radius: 3px; padding: 0 4px;
  font-size: 12px; font-family: ui-monospace, Consolas, monospace;
}
.md-body :deep(table.md-table) {
  border-collapse: collapse; margin: 8px 0; font-size: 12px; max-width: 100%;
}
.md-body :deep(table.md-table th), .md-body :deep(table.md-table td) {
  border: 1px solid #dcdfe6; padding: 4px 8px; text-align: left;
}
.md-body :deep(table.md-table th) { background: #f5f7fa; font-weight: 600; }
/* 折叠容器样式——折叠态只占标题一行，展开后表格限高滚动 */
.run-events-collapse {
  margin-top: 12px;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  flex: none;
}
.run-events-collapse :deep(.el-collapse-item__header) {
  padding: 0 12px;
  background: transparent;
  border-bottom: none;
}
.run-events-collapse :deep(.el-collapse-item__wrap) {
  background: transparent;
  border-bottom: none;
}
.run-events-collapse :deep(.el-collapse-item__content) {
  padding-bottom: 8px;
}
/* 结构化解读折叠（原生 details/summary，轻量不引状态） */
.tri-details { margin-top: 6px; }
.tri-summary {
  cursor: pointer; font-size: 12px; color: #909399; user-select: none;
  width: fit-content; line-height: 1.6;
}
.tri-summary:hover { color: #409eff; }
.expert-item {
  display: flex; align-items: center; gap: 10px;
  padding: 8px 10px; border-radius: 8px; cursor: pointer;
  border: 1px solid transparent;
}
.expert-item:hover { background: #f5f7fa; }
.expert-item.active { background: #ecf5ff; border-color: #b3d8ff; }
.expert-icon { font-size: 20px; }
.expert-name { font-size: 13px; font-weight: 500; color: #303133; }
.expert-desc { font-size: 11px; color: #909399; margin-top: 2px; }
.skill-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px; }
.recall-item { font-size: 12px; border-bottom: 1px dashed #e4e7ed; padding: 6px 0; line-height: 1.5; }
.chat-empty {
  background: #f5f7fa; border: 1px dashed #dcdfe6; border-radius: 8px;
  padding: 14px; font-size: 13px; color: #606266; line-height: 1.7;
}
.sugg-row { display: flex; flex-wrap: wrap; gap: 8px; padding: 10px 12px; background: #fff; }
.sugg { cursor: pointer; }
.cust-el { width: 168px; flex: none; }
.purpose-el { width: 120px; flex: none; }
</style>
