import { defineStore } from 'pinia'
import { api, answerInteraction, cancelTask, listInteractions, resumeTaskRun, streamAgentRun } from '../api'
import { useWorkspaceStore } from './workspace'

// R16 §5（UI-TIME）：事件发生时间归一——支持合同中两种现存格式：
// epoch-ms（新任务 AgentEventRow.server_time 为毫秒整数）与 ISO 字符串
// （旧任务 HTTP 事件 server_time 为 ISO 格式）。输出规范 ISO 字符串；
// 缺失/非法 → null（展示"未知"，不以本机当前时刻伪造发生时间）。
export function normalizeEventTime(sv) {
  if (sv == null || sv === '') return null
  if (typeof sv === 'number') return Number.isFinite(sv) && sv > 0 ? new Date(sv).toISOString() : null
  const s = String(sv).trim()
  if (!s) return null
  const n = Number(s)
  if (Number.isFinite(n) && n > 0 && /^[\d.]+$/.test(s)) return new Date(n).toISOString()
  const d = new Date(s)
  return Number.isNaN(d.getTime()) ? null : d.toISOString()
}

// FEAT-20261017-10 R02/UX11：主Agent任务状态全局共享。
// 右栏助手（AgentPanel）与智能体页"本次任务"面板消费同一 store，
// 任务时间线/状态/取消跨页面可见。G13/G14 语义保持：
// - pb.human_wait.v1：业务空闲钟在服务端暂停，前端提示等待人工输入；
// - 取消时 abort 本地连接 + cancelTask 服务端取消传播，迟到结果不覆写终态；
// - reasoning（pb.llm.reasoning.v1，CUSTOM 事件）与 TEXT_MESSAGE_* 严格分离，接收即重置 slow 子状态。
export const useAgentStore = defineStore('agent', {
  state: () => ({
    objective: '',
    running: false,
    reasoning: '',
    showReasoning: false, // R02/UX11：折叠区默认收起
    messages: [], // [{role:'assistant'|'user', text}]
    streamStatus: '',
    errorText: '',
    taskId: '',
    lastObjective: '',
    startedAt: null,
    finishedAt: null,
    timeline: [], // [{ts, kind, label}]，R02/UX11 事件时间线
    scenario: 'general',
    // R06 §4.6：会话代际——reset（注销/切换账户）先递增；所有异步回写
    // （onEvent/onTaskId/finally/restore 响应）携带发起时代际，过期一律丢弃。
    // abort 只是尽力停止传输；已排队事件、未带 signal 的请求、迟到的恢复响应
    // 仍会到达，必须靠代际比对拒绝写入。
    sessionGeneration: 0,
    // R09 §4.2（R03/F01+R03/F10）：统一操作代际——每次 run/cancel/restore 递增。
    // 所有异步回写（onEvent/onTaskId/await 结果/catch/finally/取消确认/恢复投影）
    // 同时校验 sessionGeneration + operationEpoch + 发起时的客户上下文 epoch，
    // 旧操作的迟到产物一律丢弃：restore→new run 不覆盖新正文、cancel→new run
    // 不写入 LATE-OLD、旧 finally 不结束新 run、切换客户后旧投影失效。
    // （取代 R08 restoreGeneration：operationEpoch 覆盖其全部场景）
    operationEpoch: 0,
    // FEAT-20261027-47（R32 §3.1）：waiting 投影与答复入口。
    // waitingInteractions：待答人工交互（answer 后由 answerInteraction 刷新）；
    // waiting：任务处于 waiting（非终态，不得显示为"已完成"）。
    // R33 §3.3：权威状态字段——serverTaskState 存服务端任务 state
    // （pending/waiting/…），hasAnsweredInteraction 存"本任务存在已答复
    // 交互"（含答复来源）；canResume 由二者推导（不再用展示文案当状态机）。
    waitingInteractions: [],
    waiting: false,
    answering: false,
    serverTaskState: '',
    hasAnsweredInteraction: false,
  }),
  getters: {
    status: (s) =>
      s.running
        ? 'running'
        : s.waiting
          ? 'waiting'
          : s.errorText
            ? 'error'
            : s.streamStatus === '已取消'
              ? 'cancelled'
              : s.streamStatus === '已完成'
                ? 'done'
                : s.taskId
                  ? 'idle'
                  : 'empty',
    openInteractions: (s) => s.waitingInteractions.filter((i) => i.state === 'open'),
    // R33 §3.3：续接资格按权威状态推导——非运行/非等待 + 有任务身份 +
    // 服务端 pending + 本任务存在已答复交互（区别于新排队任务）。
    // 刷新/重新登录恢复 pending 任务后仍可安全续接原 task，
    // 不引导另建任务绕过原身份与产物。
    canResume: (s) =>
      !!s.taskId && !s.running && !s.waiting && s.serverTaskState === 'pending' && s.hasAnsweredInteraction,
  },
  actions: {
    _push(kind, label, serverTime = null) {
      // R06 §6 + R16 §5：时间线区分 server_time（事件在服务端发生的时刻，恢复
      // 重放时为原始发生时间）与本地 ts；发生时间未知时如实标注"未知"，
      // 不以本机当前时刻伪造（R16 §5：任务完成/等待发生时间不能用查看时间冒充）。
      this.timeline.push({ ts: serverTime || '未知', kind, label, serverTime })
      if (this.timeline.length > 200) this.timeline.splice(0, this.timeline.length - 200)
    },
    onEvent(ev, guard) {
      // R06 §4.6 + R09 §4.2：过期身份事件丢弃——guard() 返回 false 表示
      // 会话代际/操作代际/客户上下文已变更，旧 run 的迟到事件不污染新会话。
      if (guard != null && !guard()) return
      const t = ev.type
      // R44/P2：PBA 扩展（final/reason/toolCallName/stepId…）按官方 schema
      // 已迁入 metadata.pba（官方事件 unevaluatedProperties:false）。
      const pba = ev.metadata?.pba || {}
      // R43-AGUI：CUSTOM 官方必填顶层 name（与 value.name 同值）；value.name 作历史兼容回退。
      const cname = ev.name || ev.value?.name
      // R16 §5 + FEAT-20261028-51 S3（R36 P2）：实时/回放统一事件时间归一。
      // 实时 SSE 顶层为 timestamp（AG-UI G08，epoch-ms 整数），持久回放
      // rawEvent.server_time 为 epoch-ms 字符串或 ISO——三者按序回退，
      // 只取原始服务端字段，不以本机时刻补齐（R36 §5）。
      const serverTime = normalizeEventTime(ev.rawEvent?.server_time ?? ev.timestamp)
      if (t === 'RUN_STARTED') {
        this.streamStatus = '运行中…'
        this._push('run', '任务启动', serverTime)
        // R06 §6：恢复重放时开始时间用 RUN_STARTED 的服务端时刻，不用本机恢复时刻
        if (serverTime) this.startedAt = serverTime
      } else if (t === 'TEXT_MESSAGE_CONTENT') {
        const m = this.messages[this.messages.length - 1]
        if (m && m.role === 'assistant') m.text += ev.delta || ''
        else this.messages.push({ role: 'assistant', text: ev.delta || '' })
      } else if (t === 'CUSTOM' && cname === 'pb.llm.reasoning.v1') {
        // 接收 reasoning 事件即重置 slow 子状态（不触发业务静默阈值）
        if (this.streamStatus === '模型推理中…') {
          /* 已在推理中 */
        } else {
          this.streamStatus = '模型推理中…'
          this._push('reasoning', '模型推理中', serverTime)
        }
        this.reasoning += ev.value.value?.delta || ev.value.delta || ''
      } else if (t === 'CUSTOM' && cname === 'pb.human_wait.v1') {
        this.streamStatus = '等待人工输入…'
        this._push('wait', '等待人工输入', serverTime)
      } else if (t === 'CUSTOM' && cname === 'pb.clock.warn.v1') {
        this.streamStatus = `时钟告警：${ev.value.reason || ''}`
        this._push('warn', `时钟告警：${ev.value.reason || ''}`, serverTime)
      } else if (t === 'CUSTOM' && cname === 'pb.human_wait.v2') {
        // FEAT-20261027-47（R32 §3.1）：等待终结帧——本 run 因等待人工而终止，
        // 任务停 waiting（非终态）。不显示"已完成"，待 RUN_FINISHED(final=false)
        // 到达后统一进入 waiting 投影（拉取待答交互列表）。
        this.streamStatus = '等待人工答复…'
        this._push('wait', '任务等待人工答复（waiting，非完成）', serverTime)
      } else if (t === 'RUN_FINISHED') {
        // FEAT-20261027-47（R32 §3.1）：final=false = 本 run 因等待人工终止，
        // 任务仍 waiting——不得显示"已完成"、不写 finishedAt（等待不是完成）。
        // R43-AGUI：官方 outcome=interrupt 与 final=false 同义（两出口同判）；
        // final 现居 metadata.pba，旧顶层 final 保留兼容。
        if ((ev.final ?? pba.final) === false || ev.outcome?.type === 'interrupt') {
          this.waiting = true
          this.streamStatus = '等待人工答复…'
          this.finishedAt = null
          this._push('wait', '运行因等待人工中止（任务 waiting，待答复续接）', serverTime)
          this.loadWaitingInteractions()
          return
        }
        this.streamStatus = '已完成'
        // FEAT-20261020-12（R05/F10）+ R16 §5 + FEAT-20261028-51 S3：完成时间
        // 用服务端事件时间（server_time 优先，顶层 timestamp 回退——实时流
        // G08 合同），恢复重放不以本机恢复时刻冒充完成时间；顶部 finishedAt
        // 与时间线同一投影；缺/非法时间如实置 null（显示未知），不伪造当前时刻。
        const sv = normalizeEventTime(ev.rawEvent?.server_time ?? ev.timestamp)
        if (sv) {
          this.finishedAt = sv
        } else if (!this.finishedAt) {
          this.finishedAt = null
        }
        this._push('done', '任务完成', serverTime)
      } else if (t === 'RUN_ERROR') {
        // R43-AGUI：官方必填 message；reason 延伸至 metadata.pba，旧顶层 reason 兼容回退。
        const errText = ev.message || pba.reason || ev.reason || '运行错误'
        this.streamStatus = '失败'
        this.errorText = errText
        this._push('error', `任务失败：${errText}`, serverTime)
      } else if (t === 'STEP_STARTED' || t === 'TOOL_CALL_START') {
        const stepName = ev.stepName || pba.stepName || ''
        const toolName = ev.toolCallName || pba.toolCallName || ''
        this.streamStatus = t === 'STEP_STARTED' ? `步骤：${stepName}` : `工具：${toolName}`
        this._push(t === 'STEP_STARTED' ? 'step' : 'tool', this.streamStatus, serverTime)
      }
    },
    async run() {
      if (!this.objective.trim() || this.running) return
      this.errorText = ''
      this.reasoning = ''
      this.timeline = []
      this.streamStatus = '启动中…'
      this._push('start', '发起任务')
      this.messages.push({ role: 'user', text: this.objective })
      const text = this.objective
      this.lastObjective = text
      this.objective = ''
      this.running = true
      this.startedAt = new Date().toISOString()
      this.waiting = false
      this.waitingInteractions = []
      // R33 §3.3：新任务权威状态——刚发起（pending/running 由服务端推进），
      // 无已答复交互（canResume 不误触发新排队任务）。
      this.serverTaskState = 'running'
      this.hasAnsweredInteraction = false
      // R06 §4.6 + R09 §4.2：run 代际 = 发起时的会话代际 + 操作代际；
      // 新 run 递增 operationEpoch 使在途 restore 的迟到投影整体失效。
      const runGen = this.sessionGeneration
      const runOp = ++this.operationEpoch
      // R09 §4.2：内容写入身份（session + operation + workspace.epoch 三重）——
      // 切换客户后旧事件/正文不再写入；run 生命周期本身只受 session/operation 约束
      // （客户切换不"杀死"传输连接，新 run 由用户显式发起，旧连接自然结束）。
      const workspace = useWorkspaceStore()
      const ctxEpoch = workspace.epoch
      const staleContent = () => runGen !== this.sessionGeneration || runOp !== this.operationEpoch || workspace.epoch !== ctxEpoch
      const staleLifecycle = () => runGen !== this.sessionGeneration || runOp !== this.operationEpoch
      const controller = new AbortController()
      this._controller = controller
      // FEAT-20261020-11（R03/F10）：任务绑定当前客户上下文——
      // 不带 client_id 的任务是"无主试算"，跨页无法对账。
      try {
        // R08 §3.3（R07§4.3）：await 结果先存局部变量，代际校验后才提交——
        // reset 后迟到的 streamAgentRun Promise 不能把 old-task 回灌进新会话。
        // R09 §4.2：新 run 后迟到的旧 restore 投影/旧事件已被 stale 拦截。
        const finalTaskId = await streamAgentRun({
          objective: text,
          scenario: this.scenario,
          client_id: workspace.currentId || null,
          onEvent: (ev) => this.onEvent(ev, () => !staleContent()),
          signal: controller.signal,
          onTaskId: (id) => {
            if (!staleContent()) this.taskId = id // R06/R09：迟到 taskId 不写旧值
          },
        })
        if (!staleContent()) this.taskId = finalTaskId
      } catch (e) {
        if (e.name !== 'AbortError' && !staleLifecycle()) {
          this.errorText = e.message || '连接失败'
          this._push('error', `连接失败：${e.message || ''}`)
        }
      } finally {
        // R06 §4.6 + R09 §4.2：过期 finally 不清 running——新 run 的运行态不被旧回调抹掉；
        // 客户切换不卡死 run 生命周期（staleLifecycle 不含 workspace.epoch）
        if (!staleLifecycle()) {
          this.running = false
          this._controller = null
        }
      }
    },
    async cancel() {
      // R09 §4.2：取消是独立操作——递增 operationEpoch 使旧 run 的全部回写失效；
      // 进入 cancelling 中间态，迟到取消确认到达前界面不闪烁。
      this.operationEpoch += 1
      const cancelOp = this.operationEpoch
      const cancelGen = this.sessionGeneration
      const cancelledTaskId = this.taskId // 捕获取消目标；若期间发起新 run，旧确认不写新状态
      this._controller?.abort() // 断本地连接
      this.running = false
      this.streamStatus = '取消中…'
      // FEAT-20261020-11（R03/F10）：取消语义诚实——服务端取消失败时
      // 明说"仅本地中断"，不再统一写"服务端同步取消"。
      let serverCancelled = false
      if (cancelledTaskId) {
        serverCancelled = await cancelTask(cancelledTaskId)
      }
      // R09 §4.2：迟到取消确认——会话已 reset、或已被新操作（run/restore/新 cancel）
      // 取代（epoch 前进或已运行新任务）→ 丢弃，不覆盖新任务状态。
      const superseded = cancelGen !== this.sessionGeneration || cancelOp !== this.operationEpoch || (this.running && this.taskId !== cancelledTaskId)
      if (superseded) return
      if (serverCancelled) {
        this.streamStatus = '已取消'
        this._push('cancel', '任务已取消（服务端已同步，迟到结果不覆写终态）')
      } else {
        this.streamStatus = '本地已中断'
        this._push('cancel', '本地连接已中断；服务端取消未确认（任务可能仍在后台运行）')
      }
    },
    // FEAT-20261020-11（R03/F10）：任务恢复——刷新/重进页面后按 taskId
    // 拉取任务状态与已持久化事件，重建时间线（不伪造未收到的事件）。
    // FEAT-20261020-12（R05/F10）：恢复幂等——先清空消息再按 seq 排序、
    // event_id 去重重放；同一任务恢复两次不拼接两遍回答。
    // R06 §4.6：恢复捕获代际——A/B 并发恢复或恢复期间 reset 时，
    // 迟到响应按代际丢弃，不覆盖新会话/新恢复的结果。
    async restoreTask(taskId) {
      if (!taskId || this.running) return false
      const gen = this.sessionGeneration
      // R09 §4.2（覆盖 R08 restoreGeneration）：每次恢复递增统一操作代际——
      // 同会话内 A/B 并发恢复的迟到响应、以及 restore 期间新发起的 run，
      // 都使旧恢复失去写入资格；两次请求（详情+事件）绑定同一操作代际。
      const op = ++this.operationEpoch
      // R09 §4.2：客户上下文变更（workspace.epoch 前进）使旧恢复投影失效。
      const workspace = useWorkspaceStore()
      const ctxEpoch = workspace.epoch
      const stale = () => gen !== this.sessionGeneration || op !== this.operationEpoch || workspace.epoch !== ctxEpoch
      try {
        const t = await api.get(`/api/tasks/${taskId}`)
        if (stale()) return false // 迟到恢复响应：会话已变更、已被更新恢复取代、或期间已发起新 run
        const task = t.task
        // R08 §3.3：先在局部构建完整任务投影，事件回放完成后原子替换——
        // 不在收到详情时先写一半、再等待事件（旧 reasoning/error 一并清理）。
        const projection = {
          taskId: task.id,
          lastObjective: task.objective,
          messages: [{ role: 'user', text: task.objective }], // 幂等：重建而非追加
          timeline: [],
          finishedAt: null, // 由事件流中的终态事件时间重建
          reasoning: '',
          errorText: '',
          startedAt: null,
          streamStatus: '',
        }
        const push = (kind, label, serverTime = null) => {
          // R16 §5：回放事件时间线用事件原始发生时间（归一后），缺/非法 → "未知"，
          // 不以本机恢复/查看时刻冒充（wait/done/error/tool/step/wait 全口径一致）。
          projection.timeline.push({ ts: serverTime || '未知', kind, label, serverTime })
        }
        // R16 §5：恢复操作自身的时间（查看时刻）单独标注——它用当前时间是合法的，
        // 但不能与任务事件发生时间混在同一口径。
        const restoredAt = new Date().toISOString()
        push('restore', `恢复任务 ${task.id.slice(0, 12)}…（状态 ${task.state}）`, restoredAt)
        const r = await api.get(`/api/tasks/${taskId}/events?after=0`)
        if (stale()) return false
        const events = [...(r.events || [])].sort((a, b) => (a.seq || 0) - (b.seq || 0))
        const seen = new Set()
        for (const ev of events) {
          if (ev.event_id && seen.has(ev.event_id)) continue // event_id 去重
          if (ev.event_id) seen.add(ev.event_id)
          // FEAT-20261028-51 S3（R36 P2）：回放事件归一映射。
          // 持久 payload 是 AguiEvent dataclass 原生 snake_case 字段
          // （tool_call_name/step_id/step_name/thread_id…），实时 SSE 顶层
          // 是 AG-UI 驼峰（G08）。回放与实时共用同一投影消费——把
          // snake_case 归一到消费者读取的驼峰字段，两出口输入结构一致
          // （R36 §5：时间/工具名/task 身份成对一致，服务端持久事实不重造）。
          const p = ev.payload || {}
          const mapped = {
            ...p,
            type: ev.event_type,
            toolCallName: p.toolCallName ?? p.tool_call_name,
            stepName: p.stepName ?? p.step_name,
            threadId: p.threadId ?? p.thread_id,
            rawEvent: { event_id: ev.event_id, seq: ev.seq, server_time: ev.server_time },
          }
          // R43-AGUI：回放同样以官方顶层 name 为准（缺省回退 value.name）
          const cname = mapped.name || mapped.value?.name
          // R44/P2：PBA 扩展区回退（持久 payload 若已是官方 wire 帧则读 metadata.pba）
          const mpba = mapped.metadata?.pba || {}
          // R16 §5：回放事件发生时间统一归一（epoch-ms 与 ISO 双格式，均取原始值）
          const evTime = normalizeEventTime(ev.server_time)
          // 局部投影回放（R06 §6 语义保持：RUN_STARTED/RUN_FINISHED 用 server_time）
          if (mapped.type === 'RUN_STARTED') {
            projection.streamStatus = '运行中…'
            push('run', '任务启动', evTime)
            if (evTime) projection.startedAt = evTime
          } else if (mapped.type === 'TEXT_MESSAGE_CONTENT') {
            const m = projection.messages[projection.messages.length - 1]
            if (m && m.role === 'assistant') m.text += mapped.delta || ''
            else projection.messages.push({ role: 'assistant', text: mapped.delta || '' })
          } else if (mapped.type === 'CUSTOM' && cname === 'pb.llm.reasoning.v1') {
            projection.reasoning += mapped.value.value?.delta || mapped.value.delta || ''
          } else if (mapped.type === 'CUSTOM' && cname === 'pb.human_wait.v1') {
            projection.streamStatus = '等待人工输入…'
            push('wait', '等待人工输入', evTime)
          } else if (mapped.type === 'CUSTOM' && cname === 'pb.human_wait.v2') {
            // FEAT-20261027-47：回放等待终结帧——不冒充完成
            projection.streamStatus = '等待人工答复…'
            push('wait', '任务等待人工答复（waiting，非完成）', evTime)
          } else if (mapped.type === 'RUN_FINISHED') {
            // R43-AGUI：outcome=interrupt 与 final=false 同义（实时/回放同判）
            if ((mapped.final ?? mpba.final) === false || mapped.outcome?.type === 'interrupt') {
              // FEAT-20261027-47（R32 §3.1）：final=false = 因等待人工终止，
              // 任务 waiting——不显示完成、不写 finishedAt。
              projection.streamStatus = '等待人工答复…'
              projection.finishedAt = null
              push('wait', '运行因等待人工中止（任务 waiting，待答复续接）', evTime)
            } else {
              projection.streamStatus = '已完成'
              // R16 §5：完成时间归一后取原始发生时间；缺/非法 → null（未知），
              // 不用 new Date() 冒充（顶部与时间线同一投影）。
              projection.finishedAt = evTime
              push('done', '任务完成', evTime)
            }
          } else if (mapped.type === 'RUN_ERROR') {
            // R43-AGUI：官方 message 优先，metadata.pba.reason / 顶层 reason 兼容回退
            const errText = mapped.message || mpba.reason || mapped.reason || '运行错误'
            projection.streamStatus = '失败'
            projection.errorText = errText
            push('error', `任务失败：${errText}`, evTime)
          } else if (mapped.type === 'STEP_STARTED' || mapped.type === 'TOOL_CALL_START') {
            const stepName = mapped.stepName || mpba.stepName || ''
            const toolName = mapped.toolCallName || mpba.toolCallName || ''
            projection.streamStatus = mapped.type === 'STEP_STARTED' ? `步骤：${stepName}` : `工具：${toolName}`
            push(mapped.type === 'STEP_STARTED' ? 'step' : 'tool', projection.streamStatus, evTime)
          }
        }
        // 服务端终态覆盖本地推断（诚实呈现）
        if (task.state === 'succeeded') projection.streamStatus = '已完成'
        else if (task.state === 'cancelled') projection.streamStatus = '已取消'
        else if (task.state === 'failed') projection.streamStatus = '失败'
        else if (task.state === 'waiting') {
          // FEAT-20261027-47：恢复 waiting 任务——不显示"已完成"，
          // 拉取待答交互供答复入口渲染。
          projection.streamStatus = '等待人工答复…'
          projection.finishedAt = null
        } else if (task.state === 'running' || task.state === 'pending') projection.streamStatus = `服务端状态：${task.state}（本页未连接流，新任务请重新发起）`
        if (stale()) return false // 原子替换前最后一检
        // 原子替换：一次提交全部投影（迟到响应已在上面的 stale 检查中被丢弃）
        this.taskId = projection.taskId
        this.lastObjective = projection.lastObjective
        this.messages = projection.messages
        this.timeline = projection.timeline
        this.finishedAt = projection.finishedAt
        this.reasoning = projection.reasoning
        this.errorText = projection.errorText
        this.startedAt = projection.startedAt
        this.streamStatus = projection.streamStatus
        this.waiting = task.state === 'waiting'
        // R33 §3.3：恢复投影记录权威任务状态；pending + 存在已答复交互
        // → canResume（续接入口不再依赖展示文案）。
        this.serverTaskState = task.state
        this.hasAnsweredInteraction = false
        if (this.waiting) {
          this.loadWaitingInteractions()
        } else {
          this.waitingInteractions = []
          if (task.state === 'pending') {
            // 已答复待续接：拉取交互列表核对是否存在 answered（区别于新排队任务）
            await this.loadWaitingInteractions()
            this.hasAnsweredInteraction = this.waitingInteractions.some((i) => i.state === 'answered')
          }
        }
        return true
      } catch {
        return false
      }
    },
    // ---- FEAT-20261027-47（R32 §3.1）：waiting 任务答复入口 ----
    async loadWaitingInteractions() {
      if (!this.taskId) return
      try {
        const r = await listInteractions(this.taskId)
        this.waitingInteractions = r.interactions || []
        // 交互列表为空且非 open → 等待已解除（答复/取消/失效），刷新投影
        const hasOpen = this.waitingInteractions.some((i) => i.state === 'open')
        if (!hasOpen && this.waiting) this.waiting = false
      } catch {
        /* 拉取失败保留现状（不伪造状态） */
      }
    },
    async submitAnswer(interactionId, answer) {
      if (!this.taskId || !interactionId || this.answering) return false
      this.answering = true
      try {
        const itx = this.waitingInteractions.find((i) => (i.interaction_id || i.id) === interactionId)
        await answerInteraction(this.taskId, interactionId, answer, itx?.version ?? 1)
        await this.loadWaitingInteractions()
        this._push('wait', '已提交人工答复；任务回 pending，可续接运行')
        this.waiting = false
        // R33 §3.3：答复后权威状态推进——pending + 存在已答复交互 →
        // canResume 立即生效（续接入口出现，不等刷新）。
        this.serverTaskState = 'pending'
        this.hasAnsweredInteraction = true
        return true
      } catch (e) {
        this.errorText = e.message || '答复提交失败'
        this._push('error', `答复提交失败：${e.message || ''}`)
        return false
      } finally {
        this.answering = false
      }
    },
    async resumeWaitingTask() {
      // 答复后任务回 pending：新 /api/agent/run 续接（R31 §4.3）。
      // R33 §3.3：续接资格按权威状态推导（canResume），不再依赖文案。
      if (!this.taskId || this.running) return false
      const text = this.lastObjective
      this.errorText = ''
      this.running = true
      this.streamStatus = '续接运行中…'
      this.waiting = false
      this.serverTaskState = 'running'
      this._push('run', '续接任务（受权答复后恢复）')
      const runGen = this.sessionGeneration
      const runOp = ++this.operationEpoch
      const workspace = useWorkspaceStore()
      const ctxEpoch = workspace.epoch
      const staleContent = () => runGen !== this.sessionGeneration || runOp !== this.operationEpoch || workspace.epoch !== ctxEpoch
      const staleLifecycle = () => runGen !== this.sessionGeneration || runOp !== this.operationEpoch
      const controller = new AbortController()
      this._controller = controller
      try {
        await resumeTaskRun(this.taskId, text, {
          onEvent: (ev) => this.onEvent(ev, () => !staleContent()),
          signal: controller.signal,
        })
      } catch (e) {
        if (e.name !== 'AbortError' && !staleLifecycle()) {
          this.errorText = e.message || '续接连通失败'
          this._push('error', `续接连通失败：${e.message || ''}`)
        }
      } finally {
        if (!staleLifecycle()) {
          this.running = false
          this._controller = null
        }
      }
      return true
    },
    reset() {
      // R06 §4.6：先递增代际（旧回调失去写入资格），再清状态，再 abort——
      // 顺序保证：reset 后到达的任何旧 run 事件/Promise/taskId 都被代际比对丢弃
      this.sessionGeneration += 1
      // F01：先中止在途流（AbortController），迟到结果不写入已注销会话
      try { this._controller?.abort() } catch { /* 已结束 */ }
      this.objective = ''
      this.reasoning = ''
      this.messages = []
      this.timeline = []
      this.streamStatus = ''
      this.errorText = ''
      this.taskId = ''
      this.lastObjective = ''
      this.startedAt = null
      this.finishedAt = null
      this.running = false
      this.waiting = false
      this.waitingInteractions = []
      // R33 §3.3：权威状态字段一并清理
      this.serverTaskState = ''
      this.hasAnsweredInteraction = false
    },
  },
})
