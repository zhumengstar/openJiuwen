<template>
  <div class="investigate-page">
    <!-- 任务条 -->
    <div class="run-bar">
      <span class="run-cell">调查任务</span>
      <el-button size="small" type="primary" @click="createTask('initial')">初始调查</el-button>
      <el-button size="small" @click="createTask('targeted')">定向核实</el-button>
      <el-button size="small" @click="createTask('incremental')">增量调查</el-button>
      <span class="run-hint">同案件单并发；运行中可暂停 / 恢复 / 取消</span>
      <div class="run-actions" v-if="activeTask">
        <el-tag size="small" :type="statusTag(activeTask.status)">{{ statusText(activeTask.status) }}</el-tag>
        <el-button v-if="activeTask.status === 'running'" size="small" @click="control('pause')">暂停</el-button>
        <el-button v-if="['paused', 'interrupted'].includes(activeTask.status)" size="small" type="primary" @click="control('resume')">
          {{ activeTask.status === 'interrupted' ? '恢复（续跑）' : '恢复' }}
        </el-button>
        <el-button v-if="['queued','running','paused'].includes(activeTask.status)" size="small" type="danger" plain @click="control('cancel')">取消</el-button>
        <span v-if="activeTask.currentStep" class="run-hint">{{ stepText(activeTask.currentStep) }}</span>
      </div>
    </div>

    <div class="main-split">
      <!-- 左侧：AG-UI 对话区 -->
      <div class="panel-card chat-side">
        <div class="panel-title">Case Agent 对话（AG-UI SSE）</div>
        <div class="chat-scroll" ref="chatBox">
          <div v-if="!messages.length" class="empty-hint">
            输入调查指令（如「开始初始调查」「定向核实」「增量调查」）发起任务并落新版本；其他输入与 Case Agent 对话
          </div>
          <div v-for="(m, i) in messages" :key="i" class="bubble-row" :class="m.role">
            <div class="bubble" :class="m.role">
              <template v-if="m.type === 'tool'">
                <div class="tool-line">🔧 {{ m.name }}</div>
              </template>
              <!-- R16：权威风险状态分区卡（中文标签，不拼英文 riskLevel） -->
              <template v-else-if="m.type === 'version'">
                <div class="version-card">
                  <div class="version-head">
                    <span class="version-k">权威风险状态</span>
                    <span class="version-v">
                      V{{ m.version }} ·
                      <el-tag size="small" :type="riskTagType(m.riskLevel)">{{ riskText(m.riskLevel) }}</el-tag>
                    </span>
                  </div>
                  <div v-if="m.reason" class="version-reason">落版原因：{{ m.reason }}</div>
                  <div class="version-note">本次分析结论见上方答复正文；未落版的对话返回权威案件等级，不以单次分析改写</div>
                </div>
              </template>
              <!-- 调查答复为 Markdown：渲染标题/列表/表格；技术 JSON 默认折叠可追溯 -->
              <template v-else-if="m.role === 'assistant'">
                <MarkdownView :source="m.text" />
              </template>
              <template v-else>{{ m.text }}</template>
            </div>
          </div>
        </div>
        <div class="chat-input-bar">
          <el-input
            v-model="input"
            placeholder="调查指令（如：开始初始调查）或直接提问"
            :disabled="running"
            @keyup.enter="send"
          />
          <el-button type="primary" :loading="running" @click="send">发送</el-button>
        </div>
      </div>

      <!-- 右侧：任务列表 -->
      <div class="side-col">
        <div class="panel-card track-panel">
          <div class="section-title">任务列表</div>
          <div v-if="!tasks.length" class="empty-hint">暂无任务</div>
          <div v-for="t in tasks" :key="t.taskId" class="task-row"
               :class="{ attachable: ['queued', 'running', 'paused'].includes(t.status) }"
               :title="['queued', 'running', 'paused'].includes(t.status) ? '点击附着该任务的事件流' : ''"
               @click="onTaskRowClick(t)">
            <div class="task-line1">
              <el-tag size="small" :type="statusTag(t.status)">{{ statusText(t.status) }}</el-tag>
              <span style="font-size: 13px">{{ kindText(t.kind) }}</span>
              <span class="task-id">{{ t.taskId.slice(0, 10) }}</span>
            </div>
            <div class="task-line2">创建 {{ t.createdAt?.slice(5, 16) }} · {{ stepText(t.currentStep) || statusText(t.status) }}</div>
            <!-- R50 §6.2-1：执行完成与候选提交完整性并列，不以 completed 冒充核验成功 -->
            <div v-if="cycleOfTask(t)" class="task-line2 submission-line">
              执行{{ statusText(t.status) }} · 提交完整性：
              <template v-if="cycleOfTask(t).candidateRejectedCount">
                <el-button size="small" text type="danger" class="inline-link"
                           @click.stop="goAudit">{{ cycleOfTask(t).candidateRejectedCount }} 条候选未完整受理（查看审计）</el-button>
              </template>
              <el-tag v-else size="small" type="info" effect="plain"
                      title="仅表示本周期未记录候选拒绝事件，不代表全部候选均已核验通过">
                无候选拒绝记录
              </el-tag>
            </div>
            <div v-if="t.error" class="task-error">{{ t.error }}</div>
            <div v-if="t.status === 'interrupted' || ['completed', 'failed', 'cancelled'].includes(t.status)"
                 class="task-actions">
              <el-button v-if="t.status === 'interrupted'" size="small" type="primary"
                         @click.stop="resumeInterrupted(t)">恢复（续跑）</el-button>
              <el-button v-else size="small"
                         @click.stop="replayTask(t)">回放</el-button>
            </div>
          </div>
        </div>

        <!-- G11/R4：周期八段轨迹（REQ-0029：证据→异常→假设→计划→工具→新证据→验证/证伪→风险变化） -->
        <div class="panel-card cycle-panel">
          <div class="section-title">周期轨迹（八段因果）</div>
          <div v-if="!cycles.length" class="empty-hint">暂无调查周期；发起任务后生成</div>
          <template v-else>
            <el-select v-model="selectedCycleId" size="small" style="width: 100%">
              <el-option v-for="c in cycles" :key="c.id" :value="c.id"
                         :label="`${cycleKindText(c.kind)}${c.producedVersion ? ' · V' + c.producedVersion : ' · 未落版'} · ${c.id.slice(0, 10)}`" />
            </el-select>
            <!-- G11/R3：周期因果元信息（触发事件 / 产出版本风险 / 周期小结） -->
            <!-- R7-C2-2：触发事件行补来源锚点标签（新事件权威关联 / 历史链路回溯）+ 事件ID可复制 -->
            <div v-if="selectedCycle" class="cycle-meta">
              <div v-if="selectedCycle.triggerEvent" class="meta-line">
                <span class="meta-k">触发事件</span>
                <span class="meta-v">
                  {{ triggerText(selectedCycle.triggerEvent) }}
                  <el-tag size="small" :type="selectedCycle.triggerAnchor === 'cycle_trigger_event_id' ? 'success' : 'info'">
                    {{ anchorText(selectedCycle.triggerAnchor) }}
                  </el-tag>
                  <el-button size="small" text type="primary" class="copy-btn"
                             @click="copyEventId(selectedCycle.triggerEventId)">
                    复制事件ID
                  </el-button>
                </span>
              </div>
              <!-- R7-C2-1：周期级继承背景摘要（继承假设 + 引用既有证据，来源周期可查） -->
              <!-- R8/G11：来源版本可点击跳转选中对应周期 -->
              <div v-if="inheritSummary" class="meta-line">
                <span class="meta-k">继承背景</span>
                <span class="meta-v">
                  <template v-if="inheritedOriginCycles.length">
                    继承假设 {{ inheritedHypothesisCount }} 条（来自
                    <template v-for="(oc, i) in inheritedOriginCycles" :key="oc.id">
                      <el-button size="small" text type="primary" class="origin-link"
                                 @click="selectedCycleId = oc.id">
                        {{ originCycleLabel(oc) }}
                      </el-button>
                      <span v-if="i < inheritedOriginCycles.length - 1">、</span>
                    </template>
                    ），本周期核验更新
                  </template>
                  <template v-if="reusedEvidenceCount">
                    {{ reusedEvidenceCount ? (inheritedOriginCycles.length ? '；' : '') : '' }}引用既有证据 {{ reusedEvidenceCount }} 条（复用不重采）
                  </template>
                </span>
              </div>
              <div v-if="selectedCycle.versionRiskLevel" class="meta-line">
                <span class="meta-k">产出版本</span>
                <span class="meta-v">
                  V{{ selectedCycle.producedVersion }} · {{ riskText(selectedCycle.versionRiskLevel) }}
                </span>
              </div>
              <!-- R50 §6.2-1：周期执行状态与候选提交完整性并列展示 -->
              <!-- R51/P2-2：执行状态取关联任务权威状态；无关联任务时表述为周期状态 -->
              <div class="meta-line">
                <span class="meta-k">执行/提交</span>
                <span class="meta-v">
                  {{ cycleExecInfo(selectedCycle).label }}
                  <el-tag size="small" :type="cycleExecInfo(selectedCycle).tag">
                    {{ cycleExecInfo(selectedCycle).text }}
                  </el-tag>
                  · 提交完整性
                  <el-tag v-if="selectedCycle.candidateRejectedCount" size="small" type="danger" effect="plain">
                    {{ selectedCycle.candidateRejectedCount }} 条候选未完整受理
                  </el-tag>
                  <el-tag v-else size="small" type="info" effect="plain"
                          title="仅表示本周期未记录候选拒绝事件，不代表全部候选均已核验通过">
                    无候选拒绝记录
                  </el-tag>
                  <el-button v-if="selectedCycle.candidateRejectedCount" size="small" text type="primary"
                             class="copy-btn" @click="goAudit">查看审计</el-button>
                </span>
              </div>
              <div v-if="selectedCycle.candidateRejectedCount" class="reject-list">
                <div v-for="rj in (selectedCycle.candidateRejections || []).slice(0, 3)"
                     :key="rj.auditEventId" class="reject-item">
                  <el-tag size="small" type="danger" effect="plain">{{ rejectKindText(rj.kind) }}</el-tag>
                  <span class="reject-reason" :title="rj.detail || ''">{{ rejectReasonText(rj.reason) }}</span>
                  <span v-if="rj.summary" class="reject-summary">{{ bizText(rj.summary) }}</span>
                </div>
                <div v-if="selectedCycle.candidateRejectedCount > 3" class="reject-more">
                  … 共 {{ selectedCycle.candidateRejectedCount }} 条，完整原因见审计记录
                </div>
                <div class="reject-note">说明：执行完成仅表示任务结束；工具提交的金额/申报口径拒绝与无效引用不写入权威状态，部分引用剔除时其余有效引用仍可受理。正文清洗留痕不属候选提交。</div>
              </div>
              <div v-if="selectedCycle.summary" class="meta-line">
                <span class="meta-k">周期小结</span>
                <span class="meta-v">{{ bizText(selectedCycle.summary) }}</span>
              </div>
            </div>
            <div v-if="cycleTrace" class="trace-list">
              <div v-for="(sg, i) in cycleTrace" :key="i" class="trace-seg">
                <div class="seg-head">
                  <span class="seg-no">{{ i + 1 }}</span>
                  <span class="seg-label">{{ sg.label }}</span>
                  <span v-if="sg.count" class="seg-count">{{ sg.count }}</span>
                </div>
                <div v-if="sg.items.length" class="seg-items">
                  <div v-for="(it, j) in sg.items.slice(0, 4)" :key="j" class="seg-item">{{ it }}</div>
                  <div v-if="sg.items.length > 4" class="seg-item muted">… 共 {{ sg.items.length }} 条</div>
                </div>
                <!-- R8/G11：空态按是否真实存在继承数据切换——有继承指向摘要，
                     无继承不再误称“继承自前序周期” -->
                <div v-else class="seg-empty">
                  {{ inheritedOriginCycles.length
                    ? '本周期无新增（既有事实继承自前序周期，见“继承背景”）'
                    : '本周期无新增' }}
                </div>
                <div v-if="sg.action" class="seg-action">
                  <el-button size="small" text type="primary" @click="sg.action.onClick">
                    {{ sg.action.label }}
                  </el-button>
                </div>
              </div>
            </div>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, aguiRun, streamTaskEvents, subscribeCaseEvents, getWorkspace } from '@/api'
import { useCaseState, riskText, riskTagType, toolText, eventTypeText, rejectReasonText, stepText, bizText, evidenceSummaryText } from '@/composables'
import MarkdownView from '@/components/MarkdownView.vue'

const props = defineProps({ caseId: { type: String, required: true } })

const messages = ref([])
const input = ref('')
const running = ref(false)
const tasks = ref([])
const chatBox = ref(null)
let unsub = null
let timer = null
let streamCloser = null

// R4/A3：interrupted 计入活动任务（页面恢复入口；续跑不重复执行由后端 checkpoint 保证）
const activeTask = computed(() => tasks.value.find((t) => ['queued', 'running', 'paused', 'interrupted'].includes(t.status)))

// G11/R4：周期轨迹数据（REQ-0029 八段因果序；周期小结/触发事件在元信息区）
const caseIdRef = computed(() => props.caseId)
const { state } = useCaseState(caseIdRef)
const selectedCycleId = ref('')
const cycles = computed(() => state.value?.investigationCycles || [])
watch(cycles, (list) => {
  if (!list.some((c) => c.id === selectedCycleId.value)) {
    selectedCycleId.value = list[0]?.id || ''
  }
}, { immediate: true })

function cycleKindText(k) {
  return { initial: '首查', targeted: '定向核实', incremental: '增量', chat: '问答' }[k] || k
}
// R50 §6.2-1：任务/周期执行状态与候选提交完整性分列展示
const cycleByTaskId = computed(() => {
  const m = {}
  ;(state.value?.investigationCycles || []).forEach((c) => { m[c.id] = c })
  return m
})
function cycleOfTask(t) {
  return t.cycleId ? cycleByTaskId.value[t.cycleId] : null
}
// R51/P2-2：执行状态以关联任务的权威状态为准（后端 executionStatus）；
// 无关联任务时表述为"周期状态"（开放/已完成），不把开放周期读成执行中。
function cycleExecInfo(c) {
  const s = c.executionStatus
  if (s) return { label: '执行状态', text: statusText(s), tag: statusTag(s) }
  return { label: '周期状态', text: cycleStatusText(c.status), tag: cycleStatusTag(c.status) }
}
function cycleStatusText(s) {
  return { open: '开放', closed: '已完成', failed: '失败', cancelled: '已取消' }[s] || s
}
function cycleStatusTag(s) {
  return { open: 'info', closed: 'success', failed: 'danger', cancelled: 'info' }[s] || 'info'
}
function rejectKindText(k) {
  return {
    anomaly: '异常', hypothesis: '假设', finding: '发现',
    hypothesis_verdict: '核验结论', verdict_support: '支持证据',
    verdict_opposing: '反证证据', submit_hypothesis: '假设提交',
    factor_assessment: '风险因子评估',
  }[k] || '候选对象'
}
/** R50 §6.2-1：候选拒绝明细跳转审计页（哈希链可核对） */
function goAudit() {
  window.dispatchEvent(new CustomEvent('go-tab', {
    detail: { tab: 'audit', caseId: props.caseId },
  }))
}
function confC(c) {
  return { high: '高', medium: '中', low: '低' }[c] || c || '—'
}
const cycleTrace = computed(() => {
  const c = cycles.value.find((x) => x.id === selectedCycleId.value)
  if (!c) return null
  const cid = c.id
  const s = state.value || {}
  const plans = (s.investigationPlans || []).filter((p) => p.cycleId === cid)
  const ev = (s.evidence || []).filter((e) => e.cycleId === cid)
  const ans = (s.anomalies || []).filter((a) => a.cycleId === cid)
  const hyps = (s.hypotheses || []).filter((h) => h.cycleId === cid)
  const fds = (s.findings || []).filter((f) => f.cycleId === cid)
  // 引用的既有证据：本周期 Finding 引用、创建于其他周期（复用不重采）
  const evById = new Map((s.evidence || []).map((e) => [e.id, e]))
  const reused = []
  const seenEv = new Set()
  fds.forEach((f) => (f.evidenceIds || []).forEach((id) => {
    const e = evById.get(id)
    if (e && e.cycleId !== cid && !seenEv.has(id)) { seenEv.add(id); reused.push(e) }
  }))
  const seg = (label, items, action = null) =>
    ({ label, items, count: items.length ? String(items.length) : '', action })
  // MONEY-FACT-r1：旧对象金额核验状态可见（原文保留，附待更正/未核验标记）
  const amountFlag = (o) => {
    const v = o && o.amountVerification
    if (!v) return ''
    return v.status === 'MISMATCH' ? `【金额待更正：${v.message || ''}】`
      : `【金额未核验：${v.message || ''}】`
  }
  // G11/R3：工具段优先用审计真实执行记录（含失败状态），无轨迹时退回证据来源口径
  const toolSeg = (c.toolTraces || []).length
    ? (c.toolTraces || []).map((t) =>
        `${toolText(t.tool)} · ${t.status === 'ok' ? '成功' : t.status === 'failed' ? '失败' : '已记录'}` +
        (t.summary ? ` · ${String(t.summary).slice(0, 30)}` : ''))
    : [...new Set(ev.map((e) => e.sourceTool).filter(Boolean))].map((t) => toolText(t))
  return [
    seg('证据（引用既有）', reused.map((e) => `${e.id} · ${evidenceSummaryText(e.content, e.type, e.dataPeriod, 36)}（置信 ${confC(e.confidence)}）`)),
    seg('异常', ans.map((a) => `${bizText(a.description)}${amountFlag(a)}`)),
    seg('假设', hyps.map((h) => `${bizText(h.text)}（${hypText(h.status)} · 提出依据 ${(h.formationIds || []).length} 条）${amountFlag(h)}`)),
    // R14/REQ0043：计划段展示人工责任（谁做）与类型，人工环节不冒充工具步骤；
    // R15/B6 余项：系统动作（落版/去重路由）单独标注，不冒充人工
    seg('调查计划', plans.flatMap((p) => [
      `${bizText(p.title)}（${(p.items || []).length} 项）${amountFlag(p)}`,
      ...(p.items || [])
        .filter((it) => (it.type === 'manual' || it.type === 'system') && it.owner)
        .map((it) => `└ ${it.type === 'system' ? '系统' : '人工'}：${bizText(String(it.goal || '').replace(/^\[Playbook\]\s*/, ''))}（${it.owner}）${it.doneCriteria ? ' · ' + bizText(String(it.doneCriteria).slice(0, 40)) : ''}`),
    ])),
    seg('工具动作', toolSeg),
    seg('新证据', ev.map((e) => `${e.id} · ${evidenceSummaryText(e.content, e.type, e.dataPeriod, 36)}（置信 ${confC(e.confidence)}）`)),
    // G11/R4：核验假设（含继承与本周期新增）+ Finding 结论，来源/终态/证据计数可追溯
    seg('验证/证伪', [
      ...(c.verifiedHypotheses || []).map((h) => {
        const fd = fds.find((f) => f.hypothesisId === h.id)
        return `${bizText(h.text)}（${hypText(h.status)} · ${h.origin || '—'} · 支持 ${(h.supportingIds || []).length} / 反证 ${(h.opposingIds || []).length}${fd ? ' · ' + bizText(String(fd.conclusion).slice(0, 36)) + amountFlag(fd) : ''}）`
      }),
      ...fds.filter((f) => !(c.verifiedHypotheses || []).some((h) => h.id === f.hypothesisId))
        .map((f) => bizText(String(f.conclusion)) + amountFlag(f)),
    ]),
    seg('风险变化',
      c.producedVersion
        ? [`V${c.producedVersion} · ${riskText(c.versionRiskLevel) || '—'}${c.versionSummary ? ' · ' + bizText(String(c.versionSummary).slice(0, 40)) : ''}`]
        : [],
      c.producedVersion
        ? { label: '查看版本 Delta', onClick: () => goRiskDelta() }
        : null),
  ]
})

/** G11/R4：风险变化段跳转风险状态页签（Delta 对比在该页查看） */
function goRiskDelta() {
  window.dispatchEvent(new CustomEvent('go-tab', { detail: { tab: 'risk', caseId: props.caseId } }))
}

const selectedCycle = computed(() =>
  cycles.value.find((x) => x.id === selectedCycleId.value) || null)

function triggerText(te) {
  const d = (te.detail || '').slice(0, 56)
  const at = te.receivedAt ? `（${String(te.receivedAt).replace('T', ' ').slice(5, 16)}）` : ''
  return `${eventTypeText(te.eventType)}：${bizText(d)}${at}`
}

/** R7-C2-2：来源锚点标签（与后端 triggerAnchor 两态对应） */
function anchorText(a) {
  return { cycle_trigger_event_id: '新事件权威关联', backfill: '历史链路回溯' }[a] || a
}

/** R7-C2-2：复制事件 ID（供评审/演示核对原始事件） */
async function copyEventId(id) {
  if (!id) return
  try {
    await navigator.clipboard.writeText(id)
    ElMessage.success(`已复制事件ID：${id}`)
  } catch {
    ElMessage.warning(`事件ID：${id}（浏览器剪贴板不可用，请手动选择复制）`)
  }
}

/** R8/G11：继承背景结构化数据——来源周期（可跳转选中）、继承假设数、
 * 复用既有证据计数；inheritSummary 为聚合文案 */
const inheritedOriginCycles = computed(() => {
  const c = selectedCycle.value
  if (!c) return []
  const s = state.value || {}
  const byId = new Map((s.investigationCycles || []).map((x) => [x.id, x]))
  const ids = [...new Set((c.inheritedHypotheses || [])
    .filter((h) => h.originCycleId && h.originCycleId !== c.id)
    .map((h) => h.originCycleId))]
  return ids.map((id) => byId.get(id)).filter(Boolean)
})
const inheritedHypothesisCount = computed(() => {
  const c = selectedCycle.value
  if (!c) return 0
  return (c.inheritedHypotheses || [])
    .filter((h) => h.originCycleId && h.originCycleId !== c.id).length
})
const reusedEvidenceCount = computed(() => {
  const c = selectedCycle.value
  if (!c) return 0
  const cid = c.id
  const s = state.value || {}
  const evById = new Map((s.evidence || []).map((e) => [e.id, e]))
  const reusedIds = new Set()
  ;(s.findings || []).filter((f) => f.cycleId === cid).forEach((f) =>
    (f.evidenceIds || []).forEach((id) => {
      const e = evById.get(id)
      if (e && e.cycleId !== cid) reusedIds.add(id)
    }))
  return reusedIds.size
})
const inheritSummary = computed(() => {
  const parts = []
  if (inheritedOriginCycles.value.length) {
    parts.push(`继承假设 ${inheritedHypothesisCount.value} 条（来自 ${
      inheritedOriginCycles.value.map((oc) => originCycleLabel(oc)).join('、')}），本周期核验更新`)
  }
  if (reusedEvidenceCount.value) parts.push(`引用既有证据 ${reusedEvidenceCount.value} 条（复用不重采）`)
  return parts.join('；')
})

/** R8/G11：来源周期标签（版本号优先，回退周期 ID 前缀） */
function originCycleLabel(oc) {
  return oc.producedVersion ? `V${oc.producedVersion}` : String(oc.id).slice(0, 10)
}

function statusText(s) {
  return { queued: '排队中', running: '进行中', paused: '已暂停', interrupted: '已中断（可续跑）', completed: '已完成', failed: '失败', cancelled: '已取消' }[s] || s
}
function statusTag(s) {
  return { queued: 'info', running: 'primary', paused: 'warning', interrupted: 'warning', completed: 'success', failed: 'danger', cancelled: 'info' }[s] || 'info'
}
function kindText(k) {
  return { initial: '初始调查', targeted: '定向核实', incremental: '增量调查', chat: '问答' }[k] || k
}
function hypText(s) {
  return { pending: '待验证', verified: '已证实', falsified: '已证伪', inconclusive: '暂无结论' }[s] || s
}

/** 调查指令路由（R40/G01）：命中关键词走任务通道（落新版本），否则走 AG-UI 对话 */
const INVESTIGATION_INTENTS = [
  { kind: 'initial', re: /(初始调查|首次调查|开始调查|完整调查|全面调查)/ },
  { kind: 'targeted', re: /(定向核实|定向调查|定向核查)/ },
  { kind: 'incremental', re: /(增量调查|增量核实|增量核查)/ },
]
function detectInvestigationKind(q) {
  for (const it of INVESTIGATION_INTENTS) {
    if (it.re.test(q)) return it.kind
  }
  return null
}

// R18/B6 请求代际守卫：workspace + caseId + 代数构成视图数据身份，
// 晚到响应（切空间/切案后在途旧请求返回）不可回写当前视图
let reqGen = 0
function reqKey() {
  return `${getWorkspace()}::${props.caseId || ''}`
}

async function loadTasks() {
  // R17/B6：空 caseId（空演示空间/切换中）→ 清空任务列表，不发请求
  if (!props.caseId) {
    reqGen += 1 // 使在途旧请求全部失效
    tasks.value = []
    return
  }
  const gen = ++reqGen
  const key = reqKey()
  try {
    const data = await api.get('/api/tasks', { caseId: props.caseId })
    if (gen !== reqGen || key !== reqKey()) return
    tasks.value = data
  } catch {
    /* ignore */
  }
}

async function createTask(kind) {
  try {
    const r = await api.post('/api/tasks', {
      caseId: props.caseId, kind, query: kindText(kind), trigger: 'manual',
    })
    ElMessage.success(`任务已创建：${r.taskId}`)
    loadTasks()
    streamTask(r.taskId)
  } catch (e) {
    ElMessage.error(e.message)
  }
}

async function control(action) {
  if (!activeTask.value) return
  try {
    await api.post(`/api/tasks/${activeTask.value.taskId}/control`, { action })
    if (action === 'resume') streamTask(activeTask.value.taskId)
    loadTasks()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** R4/A3：点击任务行附着事件流（页面刷新后重新附着，不新建任务） */
function onTaskRowClick(t) {
  if (['queued', 'running', 'paused'].includes(t.status)) {
    streamTask(t.taskId)
    ElMessage.success(`已附着任务 ${t.taskId.slice(0, 10)} 的事件流`)
  }
}

/** R4/A3：interrupted 任务恢复（REQ-0014：从 checkpoint 继续，不重复已完成工具） */
async function resumeInterrupted(t) {
  try {
    await api.post(`/api/tasks/${t.taskId}/control`, { action: 'resume' })
    ElMessage.success('任务已恢复，将从 checkpoint 续跑（不重复已完成工具调用）')
    loadTasks()
    streamTask(t.taskId)
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** G02/R3：已结束任务回放——task_events 全量持久轨迹（含恢复边界） */
async function replayTask(t) {
  try {
    const r = await api.get(`/api/tasks/${t.taskId}/events`)
    pushMsg('assistant', r.isFull
      ? `▶ 回放任务 ${t.taskId.slice(0, 10)}（${kindText(t.kind)} · ${statusText(t.status)} · 完整轨迹 ${r.total} 条）`
      : `▶ 回放任务 ${t.taskId.slice(0, 10)}（${kindText(t.kind)} · 最近 ${r.returned} 条 / 共 ${r.total} 条）`)
    ;(r.interruptions || []).forEach((ts) => {
      pushMsg('assistant', `⏸ 中断于 ${String(ts).replace('T', ' ').slice(5, 16)}（恢复后续跑，轨迹连续不重放）`)
    })
    ;(r.events || []).forEach((e) => renderEvent(e.data || e))
    if (!r.total) pushMsg('assistant', '（该任务无持久事件记录）')
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** 事件渲染（SSE 流与完整回放共用同一口径，工具名中文化） */
function renderEvent(evt) {
  if (evt.kind === 'tool_call') pushMsg('assistant', toolText(evt.name), 'tool')
  else if (evt.kind === 'tool_result' && evt.status && evt.status !== 'ok') {
    pushMsg('assistant', `⚠️ 工具 ${toolText(evt.name)} 执行${evt.status === 'failed' ? '失败' : evt.status}`)
  } else if (evt.kind === 'text' && evt.content) {
    // MONEY-FACT-r1：该文本有金额句被移除 → 本次为部分完成，不能当作完整分析阅读
    const av = evt.amountVerification
    const partial = av
      ? `【部分完成：金额未通过核验】（${(av.issues || []).length || 1} 处金额已从业务正文移除；未核验原文保留在审计）\n\n`
      : ''
    pushMsg('assistant', partial + evt.content)
  } else if (evt.kind === 'version_landed') {
    // R16：结构化消息（模板 type='version' 分区卡渲染），SSE 字段不变
    messages.value.push({
      role: 'assistant', type: 'version', name: '',
      version: evt.version, riskLevel: evt.riskLevel, reason: evt.reason || '',
    })
    nextTick(() => {
      if (chatBox.value) chatBox.value.scrollTop = chatBox.value.scrollHeight
    })
  }
}

function pushMsg(role, text, type) {
  messages.value.push({ role, text, type, name: type === 'tool' ? text : '' })
  nextTick(() => {
    if (chatBox.value) chatBox.value.scrollTop = chatBox.value.scrollHeight
  })
}

/** 附加到任务事件流（任务级 SSE：G01 一次点击只建一个任务，不另启 /agui/run） */
function streamTask(taskId) {
  running.value = true
  if (streamCloser) streamCloser()
  streamCloser = streamTaskEvents(taskId, (msg) => {
    const evt = msg.event || msg
    if (msg.topic === 'task_status') {
      if (['completed', 'failed', 'cancelled'].includes(msg.event?.status)) {
        if (msg.event?.status !== 'completed') {
          pushMsg('assistant', `⚠️ 任务${statusText(msg.event.status)}`)
        }
        finishStream()
      }
      return
    }
    renderEvent(evt)
  })
}

function finishStream() {
  if (streamCloser) {
    streamCloser()
    streamCloser = null
  }
  running.value = false
  loadTasks()
}

async function send() {
  const q = input.value.trim()
  if (!q || running.value) return
  input.value = ''
  pushMsg('user', q)
  const kind = detectInvestigationKind(q)
  if (kind) {
    pushMsg('assistant', `已识别调查指令，创建「${kindText(kind)}」任务并开始执行…`)
    await createTask(kind)
    return
  }
  running.value = true
  // AG-UI 文本按增量到达：聚合到同一条答复气泡后再渲染 Markdown，
  // 避免每个 token 生成一个气泡、破坏标题/列表/表格结构。
  let streamIdx = -1
  try {
    await aguiRun(
      { caseId: props.caseId, threadId: `case-${props.caseId}`, query: q },
      (evt) => {
        if (evt.type === 'TOOL_CALL_START') {
          streamIdx = -1
          pushMsg('assistant', toolText(evt.toolCallName), 'tool')
        } else if (evt.type === 'TEXT_MESSAGE_CONTENT' && evt.delta) {
          if (streamIdx >= 0 && messages.value[streamIdx]) {
            messages.value[streamIdx].text += evt.delta
          } else {
            messages.value.push({ role: 'assistant', text: evt.delta })
            streamIdx = messages.value.length - 1
          }
          nextTick(() => {
            if (chatBox.value) chatBox.value.scrollTop = chatBox.value.scrollHeight
          })
        } else if (evt.type === 'RUN_ERROR') {
          streamIdx = -1
          pushMsg('assistant', `⚠️ ${evt.message}`)
        }
      },
    )
  } catch (e) {
    pushMsg('assistant', `⚠️ ${e.message}`)
  } finally {
    running.value = false
    loadTasks()
  }
}

function bindEvents() {
  if (unsub) unsub()
  // R17/B6：空 caseId 不订阅（空演示空间）
  if (!props.caseId) return
  unsub = subscribeCaseEvents(props.caseId, (msg) => {
    if (msg.topic === 'task_status' || msg.topic === 'version_landed') loadTasks()
  })
}

/** R4/B3：PostLoan 事件确认后跳转附着增量任务 */
function onAttachTaskEvent(e) {
  if (e.detail) {
    if (window.__pendingAttachTask === e.detail) window.__pendingAttachTask = null
    streamTask(e.detail)
  }
}

onMounted(() => {
  loadTasks()
  bindEvents()
  window.addEventListener('attach-task', onAttachTaskEvent)
  // R4/B3：PostLoan 跳转时组件尚未挂载的兜底（事件早于监听注册）
  if (window.__pendingAttachTask) {
    const tid = window.__pendingAttachTask
    window.__pendingAttachTask = null
    streamTask(tid)
  }
  timer = setInterval(loadTasks, 3000)
})
onBeforeUnmount(() => {
  if (unsub) unsub()
  if (streamCloser) streamCloser()
  window.removeEventListener('attach-task', onAttachTaskEvent)
  clearInterval(timer)
})
watch(() => props.caseId, () => {
  messages.value = []
  tasks.value = []
  loadTasks()
  bindEvents()
})
</script>

<style scoped>
.investigate-page {
  height: 100%;
  display: flex;
  flex-direction: column;
}
.run-bar {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 12px;
  margin: 8px 10px 0;
  background: #f0f7ff;
  border: 1px solid #d9ecff;
  border-radius: 6px;
  font-size: 13px;
}
.run-hint {
  font-size: 12px;
  color: #909399;
}
.run-actions {
  margin-left: auto;
  display: flex;
  gap: 6px;
  align-items: center;
}
.main-split {
  flex: 1;
  min-height: 0;
  display: flex;
  gap: 10px;
  padding: 10px;
}
.chat-side {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}
.side-col {
  flex-shrink: 0;
  width: 340px;
  overflow-y: auto;
}
.chat-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  background: #fafbfc;
}
.bubble-row {
  display: flex;
  margin-bottom: 14px;
}
.bubble-row.user {
  justify-content: flex-end;
}
.bubble {
  max-width: 72%;
  padding: 10px 14px;
  border-radius: 10px;
  font-size: 14px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.bubble.assistant {
  background: #fff;
  border: 1px solid #e4e7ed;
  border-top-left-radius: 2px;
}
.bubble.user {
  background: #409eff;
  color: #fff;
  border-top-right-radius: 2px;
}
.tool-line {
  color: #337ecc;
  font-size: 13px;
  background: #ecf5ff;
  border: 1px solid #d9ecff;
  border-radius: 6px;
  padding: 4px 10px;
}
/* R16：权威风险状态分区卡 */
.version-card {
  border: 1px solid #e4e7ed;
  border-left: 3px solid #409eff;
  border-radius: 6px;
  padding: 8px 10px;
  background: #fafcff;
  min-width: 240px;
}
.version-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.version-k {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}
.version-v {
  font-size: 13px;
  color: #606266;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.version-reason {
  margin-top: 6px;
  font-size: 12px;
  color: #606266;
}
.version-note {
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
}
.chat-input-bar {
  display: flex;
  gap: 10px;
  padding: 12px;
  border-top: 1px solid #ebeef5;
  background: #fff;
}
.track-panel {
  padding: 10px;
}
.section-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 8px;
}
.task-row {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  background: #fff;
  padding: 8px 10px;
  margin-bottom: 8px;
}
.task-line1 {
  display: flex;
  align-items: center;
  gap: 6px;
}
.task-id {
  font-size: 12px;
  color: #909399;
  font-family: monospace;
  margin-left: auto;
}
.task-line2 {
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
}
/* R50 §6.2-1：提交完整性与执行状态并列 */
.submission-line {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
  color: #606266;
}
.inline-link {
  padding: 0 2px;
  height: auto;
}
.reject-list {
  margin-top: 4px;
  border: 1px dashed #fab6b6;
  background: #fef0f0;
  border-radius: 6px;
  padding: 5px 8px;
}
.reject-item {
  display: flex;
  gap: 6px;
  align-items: baseline;
  font-size: 12px;
  line-height: 1.7;
  color: #606266;
  word-break: break-all;
}
.reject-reason {
  color: #f56c6c;
}
.reject-summary {
  color: #909399;
}
.reject-more,
.reject-note {
  font-size: 12px;
  color: #909399;
  margin-top: 2px;
}
.task-error {
  margin-top: 4px;
  font-size: 12px;
  color: #f56c6c;
}
.cycle-panel {
  margin-top: 10px;
}
.cycle-meta {
  margin-top: 8px;
  border: 1px dashed #d9ecff;
  background: #f5f9ff;
  border-radius: 6px;
  padding: 6px 10px;
}
.meta-line {
  display: flex;
  gap: 8px;
  font-size: 12px;
  line-height: 1.7;
}
.meta-k {
  flex-shrink: 0;
  color: #337ecc;
  font-weight: 600;
}
.meta-v {
  color: #606266;
  word-break: break-all;
}
.copy-btn {
  padding: 0 4px;
  height: auto;
  margin-left: 4px;
}
.trace-list {
  margin-top: 8px;
}
.trace-seg {
  border-left: 2px solid #d9ecff;
  padding: 0 0 8px 8px;
  margin-left: 6px;
}
.seg-head {
  display: flex;
  align-items: center;
  gap: 6px;
}
.seg-no {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #409eff;
  color: #fff;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.seg-label {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
}
.seg-count {
  font-size: 11px;
  color: #409eff;
  background: #ecf5ff;
  border-radius: 8px;
  padding: 0 6px;
}
.seg-items {
  margin-top: 4px;
}
.seg-item {
  font-size: 12px;
  color: #606266;
  line-height: 1.6;
  word-break: break-all;
}
.seg-item.muted { color: #909399; }
.seg-empty {
  font-size: 12px;
  color: #c0c4cc;
  margin-top: 2px;
}
.seg-action {
  margin-top: 4px;
}
/* R8/G11：继承来源跳转按钮（meta 行内联，视觉轻量） */
.origin-link {
  padding: 0 2px;
  height: auto;
  vertical-align: baseline;
}
.task-row.attachable {
  cursor: pointer;
}
.task-row.attachable:hover {
  border-color: #409eff;
}
.task-actions {
  margin-top: 6px;
}
</style>
