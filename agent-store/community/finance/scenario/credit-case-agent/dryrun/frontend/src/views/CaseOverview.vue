<template>
  <div class="tab-page">
    <el-skeleton v-if="loading && !state" :rows="6" animated />
    <!-- R17/B6：空演示空间显示装载引导空态，不再误报"案件不存在" -->
    <div v-else-if="!state && !caseId" class="empty-hint">
      当前工作空间暂无案件：演示学习空间请从左侧「运行环境」装载演示场景，业务工作台请确认后端种子数据
    </div>
    <div v-else-if="!state" class="empty-hint">案件不存在或后端不可用</div>
    <template v-else>
      <!-- G07/R4：§4.2 黄金故事九步（真实状态计算，非独立演示状态机）。
           R13/B1（REQ-0038/0028@r3）：教学主线仅演示学习空间展示 -->
      <div v-if="isPresentation" class="panel-card">
        <div class="panel-title">九步黄金故事（§4.2 主线 · 真实状态计算）</div>
        <div class="panel-body">
          <div class="steps-row">
            <div
              v-for="st in goldenSteps" :key="`g${st.n}`"
              class="step-chip golden"
              :class="{ done: st.done, current: goldenNext && st.n === goldenNext.n }"
              :title="st.detail"
            >
              <span class="step-no">{{ st.done ? '✓' : st.n }}</span>
              <span class="step-title">{{ st.title }}</span>
            </div>
          </div>
          <div v-if="goldenNext" class="next-bar">
            <span>故事第 {{ goldenNext.n }} 步：{{ goldenNext.title }} —— {{ goldenNext.detail }}</span>
            <el-button size="small" type="primary" plain @click="goTab(goldenNext.tab)">
              {{ goldenNext.action }}
            </el-button>
          </div>
          <div v-else class="next-bar alldone">
            黄金故事九步已全部完成（当前 V{{ state.risk.version }}，持续监测中）<br>
            <span class="alldone-note">说明：九步完成指本故事线演示流程收口，不代表高风险已消失、收件箱事件全部人工确认或贷款生命周期结束——当前 {{ riskText(state.risk.riskLevel) }} 与待处理事件 {{ state.pendingInboxCount }} 项仍持续监测。</span>
          </div>
        </div>
      </div>

      <!-- G11（R3）：生命周期进度（申请 → 审批 → 合同/放款 → 贷后收口） -->
      <div class="panel-card">
        <div class="panel-title">生命周期进度（真实状态计算）</div>
        <div class="panel-body">
          <div class="steps-row">
            <div
              v-for="st in steps" :key="st.n"
              class="step-chip"
              :class="{ done: st.done, current: nextStep && st.n === nextStep.n }"
              :title="st.detail"
            >
              <span class="step-no">{{ st.done ? '✓' : st.n }}</span>
              <span class="step-title">{{ st.title }}</span>
            </div>
          </div>
          <div v-if="nextStep" class="next-bar">
            <span>下一步：{{ nextStep.title }} —— {{ nextStep.detail }}</span>
            <el-button size="small" type="primary" plain @click="goTab(nextStep.tab)">
              {{ nextStep.action }}
            </el-button>
          </div>
          <div v-else class="next-bar alldone">
            生命周期九步已全部完成（当前 V{{ state.risk.version }}，持续监测中）<br>
            <span class="alldone-note">说明：流程完成不等于风险消失，当前 {{ riskText(state.risk.riskLevel) }} 与待处理事件 {{ state.pendingInboxCount }} 项仍由持续监测跟踪。</span>
          </div>
        </div>
      </div>

      <div class="panel-card">
        <div class="panel-title">持续信用案件概览</div>
        <div class="panel-body">
          <div class="overview-row">
            <div class="overview-item">
              <div class="overview-value">{{ state.case.caseId }}</div>
              <div class="overview-label">案件号</div>
            </div>
            <div class="overview-item">
              <div class="overview-value" style="font-size: 15px">{{ state.case.borrower }}</div>
              <div class="overview-label">借款人</div>
            </div>
            <div class="overview-item">
              <div class="overview-value" style="font-size: 15px">{{ stageText(state.case.stage) }}</div>
              <div class="overview-label">生命周期阶段</div>
            </div>
            <div class="overview-item">
              <div class="overview-value" :style="{ color: riskColor }">{{ riskText(state.risk.riskLevel) }}</div>
              <div class="overview-label">当前风险（V{{ state.risk.version }}）</div>
            </div>
            <div class="overview-item">
              <div class="overview-value" style="font-size: 15px" :title="plainText(state.risk.agentRecommendation)">{{ plainText(state.risk.agentRecommendation) || '—' }}</div>
              <div class="overview-label">Agent 建议（判断/行动摘要）</div>
            </div>
            <div class="overview-item">
              <div class="overview-value">{{ taskText }}</div>
              <div class="overview-label">当前任务</div>
            </div>
            <div class="overview-item">
              <div class="overview-value">{{ state.pendingInboxCount }}</div>
              <div class="overview-label">待处理事件</div>
            </div>
          </div>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">风险版本</div>
        <div class="panel-body">
          <el-table :data="versions" size="small">
            <el-table-column prop="version" label="版本" width="70" />
            <el-table-column prop="reason" label="落版原因" />
            <el-table-column prop="riskLevel" label="风险等级" width="100">
              <template #default="{ row }">
                <el-tag :type="riskTagType(row.riskLevel)" size="small">{{ riskText(row.riskLevel) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" label="落库时间" width="180" />
          </el-table>
        </div>
      </div>

      <!-- G07/G11（R3）：背景简介（V0 档案）与当前结论分栏 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">背景简介与当前结论</div>
        <div class="panel-body split-cols">
          <div class="bg-col">
            <div class="col-label">背景简介（V0 档案，不随调查变化）</div>
            <p class="col-text">{{ plainText(backgroundText) }}</p>
          </div>
          <div class="cur-col">
            <div class="col-label">{{ state.risk.version > 0 ? `当前结论（V${state.risk.version} 落版）` : '初始档案/尚无调查结论' }}</div>
            <!-- MONEY-FACT-r1：总览摘要金额核验状态可见，不把清理后的摘要读成完整结论 -->
            <el-alert
              v-if="riskAmountVerification"
              type="warning"
              :closable="false"
              show-icon
              class="amount-alert"
              :title="riskAmountAlertText"
            />
            <p class="col-text">{{ plainText(state.risk.summary) || '尚未开始调查，暂无结论' }}</p>
            <el-button
              v-if="fullSummarySource"
              size="small" text type="primary" class="full-text-btn"
              @click="openFullText"
            >查看完整分析（V{{ fullSummarySource.version }}）</el-button>
            <!-- R50 §6.2-2：摘要优先业务判断；工具名/evidenceId 归入来源区 -->
            <div class="summary-source">
              摘要优先呈现风险判断/依据/下一行动；工具调用过程与 evidenceId
              见「调查工作台」周期轨迹及「证据与假设」页；有落版任务全文时显示完整分析入口。
            </div>
            <div v-if="state.risk.factors.length" class="factors">
              <div v-for="f in state.risk.factors" :key="f.factorKey" class="factor-row">
                <span class="factor-name">{{ f.name }}</span>
                <el-tag v-if="f.level === 'unknown' || f.score == null" type="info" size="small" effect="plain">
                  未评估
                </el-tag>
                <el-tag v-else :type="f.level === 'high' ? 'danger' : f.level === 'medium' ? 'warning' : 'success'" size="small">
                  {{ riskText(f.level) }} · {{ f.score }} 分
                </el-tag>
                <span class="factor-rationale">{{ bizText(f.rationale) }}</span>
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- r3 REQ-0042：对象计数聚合 + 报告/Playbook 快捷入口 -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">对象与资产（真实计数）</div>
        <div class="panel-body">
          <div class="count-row">
            <div v-for="c in objectCounts" :key="c.label" class="count-item" :title="c.detail">
              <div class="count-value">{{ c.value }}</div>
              <div class="count-label">{{ c.label }}</div>
            </div>
          </div>
          <div class="quick-entries">
            <el-button size="small" plain @click="goTab('evidence')">证据 {{ objectCountsMap.evidence ?? '—' }}</el-button>
            <el-button size="small" plain @click="goTab('risk')">风险版本 {{ objectCountsMap.versions ?? '—' }}</el-button>
            <el-button size="small" plain @click="goTab('audit')">审计 {{ objectCountsMap.audit ?? '—' }}</el-button>
            <el-button size="small" plain @click="goTab('approval')">审批记录 {{ objectCountsMap.decisions ?? '—' }}</el-button>
            <el-button size="small" type="primary" plain @click="generateReport">生成审查报告（{{ reportCount }}）</el-button>
            <el-button size="small" type="primary" plain @click="goTab('dashboard')">Playbook 目录（{{ playbookCount }}）</el-button>
          </div>
        </div>
      </div>

      <!-- r3 REQ-0042：架构解释（演示学习空间可展开；业务空间收起为一行） -->
      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title arch-title">
          <span>架构与流程解释（这个页面上的数字从哪里来）</span>
          <el-button
            v-if="isPresentation"
            size="small" text type="primary"
            @click="archExpanded = !archExpanded"
          >{{ archExpanded ? '收起' : '展开' }}</el-button>
        </div>
        <div v-if="archExpanded || !isPresentation" class="panel-body">
          <div v-if="!isPresentation" class="arch-oneline">数据流：外部事件 → 收件箱 → Agent 调查（工具/假设/异常）→ 风险版本落版 → 人工审批/合同 → 放款门禁 → 贷后监测 → 处置闭环；演示空间可展开完整解释。</div>
          <template v-else>
            <div class="arch-grid">
              <div class="arch-item">
                <div class="arch-name">① 事件层</div>
                <div class="arch-text">外部事件（诉讼/舆情/流水）进入案件收件箱，24h 去重，人工确认后才触发增量调查——系统不自动采信任何外部输入。</div>
              </div>
              <div class="arch-item">
                <div class="arch-name">② Agent 层</div>
                <div class="arch-text">Case Agent 带工具集（财务/流水/征信/涉诉等）调查，产出异常、假设与 Finding；假设必须由证据支持或反证，不能凭空生成。</div>
              </div>
              <div class="arch-item">
                <div class="arch-name">③ 版本层</div>
                <div class="arch-text">每次调查结束落一个风险版本（Vn），版本不可变；相邻版本可计算 Delta，展示事件前后风险因子变化。</div>
              </div>
              <div class="arch-item">
                <div class="arch-name">④ 决策层</div>
                <div class="arch-text">审批决定由人工提交（LLM 不代填）；合同要素与审批条件一致性比对通过后放款门禁才放行。</div>
              </div>
              <div class="arch-item">
                <div class="arch-name">⑤ 记忆层</div>
                <div class="arch-text">调查经验沉淀为 Playbook（内置模板/本案沉淀/组织共享），可跨案采用为参考线索，不复制事实。</div>
              </div>
              <div class="arch-item">
                <div class="arch-name">⑥ 审计层</div>
                <div class="arch-text">全部关键操作写入审计哈希链，逐事件可回放；本页所有计数均来自数据库真实对象，非前端估算。</div>
              </div>
            </div>
          </template>
        </div>
      </div>

      <div class="panel-card" style="margin-top: 12px">
        <div class="panel-title">档案时间线</div>
        <div class="panel-body">
          <el-timeline>
            <el-timeline-item v-for="(e, i) in state.case.timeline" :key="i" :timestamp="e.t">
              {{ bizText(e.event) }}<span v-if="e.detail" style="color: #909399"> · {{ bizText(e.detail) }}</span>
            </el-timeline-item>
          </el-timeline>
        </div>
      </div>

      <!-- R14/REQ0042-SUMMARY：完整分析全文弹窗（跳转任务回放读取完整 text 事件） -->
      <el-dialog
        v-model="fullTextDlg.visible"
        :title="fullTextTitle"
        width="720px"
        top="6vh"
      >
        <div v-if="fullTextDlg.loading" class="full-text-loading">正在读取任务完整轨迹…</div>
        <template v-else>
          <div class="full-text-meta">
            来源任务：{{ fullTextDlg.taskId }}（共 {{ fullTextDlg.eventCount }} 条事件，摘取调查最终答复全文）
            <el-tag
              v-if="fullTextDlg.amountVerification"
              type="warning" size="small" effect="dark" class="partial-tag"
            >部分完成</el-tag>
          </div>
          <!-- MONEY-FACT-r1：该文本有金额句被移除 → 本次为部分完成，正文不可当作完整分析 -->
          <el-alert
            v-if="fullTextDlg.amountVerification"
            type="warning"
            :closable="false"
            show-icon
            class="amount-alert"
            :title="`本次完整分析为部分完成：${partialAmountCount} 处金额未通过核验，已从业务正文移除；未核验原文保留在审计。`"
          />
          <!-- 完整分析为 Agent Markdown 答复：渲染后展示，不直接显示原始标记 -->
          <div class="full-text-body">
            <MarkdownView v-if="fullTextDlg.text" :source="fullTextDlg.text" />
            <span v-else>未找到完整分析文本（该版本可能由种子数据落版）</span>
          </div>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, getWorkspace } from '@/api'
import { useCaseState, riskText, riskTagType, stageText, plainText, bizText } from '@/composables'
import MarkdownView from '@/components/MarkdownView.vue'

const props = defineProps({ caseId: { type: String, required: true } })
const caseIdRef = computed(() => props.caseId)
const { state, loading } = useCaseState(caseIdRef)

// r3 REQ-0042 + R13/B1：工作空间（响应式：切换空间即时生效）与架构解释展开态
const isPresentation = ref(getWorkspace() === 'presentation')
const archExpanded = ref(false)

// R14/REQ0042-SUMMARY：总览摘要简洁化后的全文入口——
// 后端 risk.fullSummarySource 给出落版任务的 taskId，
// 点击后经 GET /api/tasks/{taskId}/events 读取完整 text 事件
const fullSummarySource = computed(() => state.value?.risk?.fullSummarySource || null)
const fullTextDlg = ref({
  visible: false, loading: false, version: null,
  taskId: '', text: '', eventCount: 0, amountVerification: null,
})
// MONEY-FACT-r1：本版本摘要/建议的金额核验状态（业务投影已清理，原文在审计）
const riskAmountVerification = computed(() => state.value?.risk?.amountVerification || null)
const riskAmountAlertText = computed(() => {
  const v = riskAmountVerification.value
  return `本版本摘要/建议存在金额未通过核验，业务投影已清理，原始内容见审计：${
    v?.message || '金额未通过核验'}`
})
/** 完整分析有金额句被移除时，标题明确标注“部分完成” */
const fullTextTitle = computed(() => {
  const v = fullTextDlg.value.version || state.value?.risk?.version || 0
  return `完整分析（V${v} 落版）${fullTextDlg.value.amountVerification ? ' · 部分完成' : ''}`
})
const partialAmountCount = computed(() => {
  const v = fullTextDlg.value.amountVerification
  return (v?.issues?.length) || 1
})
async function openFullText() {
  const src = fullSummarySource.value
  if (!src?.taskId) return
  fullTextDlg.value = {
    ...fullTextDlg.value, visible: true, loading: true,
    version: src.version, taskId: src.taskId, text: '', eventCount: 0,
    amountVerification: null,
  }
  try {
    const r = await api.get(`/api/tasks/${src.taskId}/events`)
    const events = r?.events || []
    // 取最后一条 text 事件（调查最终答复全文）
    const texts = events.filter((e) => e.kind === 'text')
    const last = texts[texts.length - 1]
    fullTextDlg.value = {
      ...fullTextDlg.value, loading: false,
      text: last?.data?.content || '', eventCount: events.length,
      amountVerification: last?.data?.amountVerification || null,
    }
  } catch (e) {
    fullTextDlg.value = { ...fullTextDlg.value, loading: false }
    ElMessage.error(e.message)
  }
}
// 工作空间由 App.vue 顶栏切换（localStorage 同步），轮询刷新保持一致
let wsTimer = null
// R62/UI：总览停留期间后台仍会落新版本/报告；列表与计数须在当前页随真实
// 状态刷新，不能只在 caseId 变化或整页重载后才一致（见 R62 P2）。
let liveTimer = null
let liveBusy = false
function refreshLive() {
  if (!props.caseId || liveBusy) return
  if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return
  liveBusy = true
  Promise.all([loadVersions(), loadProgress(), loadReports(), loadAssets()])
    .catch(() => {})
    .finally(() => { liveBusy = false })
}
function onVisibilityChange() {
  if (document.visibilityState === 'visible') refreshLive()
}
onMounted(() => {
  wsTimer = setInterval(() => {
    isPresentation.value = getWorkspace() === 'presentation'
  }, 1000)
  liveTimer = setInterval(refreshLive, 5000)
  window.addEventListener('focus', refreshLive)
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  clearInterval(wsTimer)
  clearInterval(liveTimer)
  window.removeEventListener('focus', refreshLive)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})

const versions = ref([])
const hits = ref([])
const contract = ref(null)
const disbursements = ref([])
const postLoanActions = ref([])
const externalEvents = ref([])
// r3 REQ-0042：对象计数聚合与快捷入口数据
const reports = ref([])
const playbooks = ref([])
const taskText = computed(() => {
  const t = state.value?.activeTask
  if (!t) return '—'
  return { queued: '排队中', running: '进行中', paused: '已暂停', completed: '已完成', failed: '失败', cancelled: '已取消' }[t.status] || t.status
})
const riskColor = computed(() => ({ high: '#f56c6c', medium: '#e6a23c', low: '#67c23a' }[state.value?.risk?.riskLevel] || '#909399'))

/** V0 档案背景：取受理时间线描述（不随调查落版变化） */
const backgroundText = computed(() =>
  state.value?.case?.timeline?.[0]?.detail || state.value?.case?.summary || '—')

/** r3 REQ-0042：对象计数聚合（全部来自后端真实对象） */
const objectCountsMap = computed(() => {
  const s = state.value || {}
  return {
    evidence: (s.evidence || []).length,
    hypotheses: (s.hypotheses || []).length,
    anomalies: (s.anomalies || []).length,
    findings: (s.findings || []).length,
    versions: versions.value.length || (s.risk?.version || 0),
    decisions: (s.decisions || []).length,
    cycles: (s.investigationCycles || []).length,
    inbox: s.pendingInboxCount ?? 0,
    audit: auditCount.value,
  }
})
const objectCounts = computed(() => ([
  { label: '证据', key: 'evidence', detail: '证据与假设页可查详情' },
  { label: '假设', key: 'hypotheses', detail: '支持/反证/终态在证据与假设页' },
  { label: '异常', key: 'anomalies', detail: '调查中识别的异常信号' },
  { label: 'Finding', key: 'findings', detail: '调查结论性发现' },
  { label: '风险版本', key: 'versions', detail: 'Vn 不可变版本' },
  { label: '审批决定', key: 'decisions', detail: '人工决定（LLM 不代填）' },
  { label: '调查周期', key: 'cycles', detail: 'initial/targeted/incremental' },
  { label: '待处理事件', key: 'inbox', detail: '收件箱待人工确认' },
  { label: '审计事件', key: 'audit', detail: '哈希链可回放' },
].map((c) => ({ ...c, value: objectCountsMap.value[c.key] ?? 0 }))))
const reportCount = computed(() => reports.value.length)
const playbookCount = computed(() => playbooks.value.length)
const auditCount = ref(0)

/** r3 REQ-0042：一键生成审查报告（live 投影） */
async function generateReport() {
  try {
    const r = await api.post(`/api/cases/${props.caseId}/reports`, { basis: 'live' })
    ElMessage.success(`报告已生成：${(r.reportId || '').slice(0, 12)}（当前 ${reports.value.length + 1} 份）`)
    await loadReports()
  } catch (e) {
    ElMessage.error(e.message)
  }
}

/** G07/G11（R3）：九步进度由真实状态计算 */
const steps = computed(() => {
  const s = state.value || {}
  const version = s.risk?.version || 0
  const dec = s.decisions || []
  const cyc = s.investigationCycles || []
  const hasHits = hits.value.length > 0
  const hasContract = !!contract.value?.contractId
  const hasDisb = disbursements.value.length > 0
  const hasExecuted = disbursements.value.some((d) => d.status === 'executed')
  const hasIncremental = cyc.some((c) => c.kind === 'incremental')
  const actions = postLoanActions.value
  const pendingActions = actions.filter((a) => a.status !== 'done')
  return [
    { n: 1, title: '受理建档', done: true, detail: 'V0 基础档案与背景简介', tab: '', action: '' },
    { n: 2, title: '初始调查', done: version >= 1,
      detail: version >= 1 ? 'V1 已落版' : '发起初始调查任务',
      tab: 'investigation', action: '去发起初始调查' },
    { n: 3, title: '政策检查', done: hasHits,
      detail: hasHits ? `${hits.value.length} 条评估记录` : '执行确定性政策评估',
      tab: 'policy', action: '去政策检查' },
    { n: 4, title: '人工审批', done: dec.length > 0,
      detail: dec.length ? `${dec.length} 条人工决定` : '提交人工审批决定（LLM 不代填）',
      tab: 'approval', action: '去提交审批' },
    { n: 5, title: '合同签订修订', done: hasContract,
      detail: hasContract ? `当前修订 rev${contract.value.revision}` : '新增合同修订（要素比对）',
      tab: 'approval', action: '去合同修订' },
    { n: 6, title: '放款门禁核验', done: hasDisb,
      detail: hasDisb ? `${disbursements.value.length} 条放款记录（含阻断）` : '检查门禁并尝试放款',
      tab: 'approval', action: '去放款门禁' },
    { n: 7, title: '放款执行', done: hasExecuted,
      detail: hasExecuted ? '放款成功' : '条件与合同一致后放款通过',
      tab: 'approval', action: '去执行放款' },
    { n: 8, title: '贷后事件增量', done: hasIncremental,
      detail: hasIncremental ? '增量调查周期已存在' : '投递外部事件、人工确认后增量调查',
      tab: 'postloan', action: '去贷后监测' },
    { n: 9, title: '贷后处置收口', done: actions.length > 0 && !pendingActions.length,
      detail: actions.length ? `剩余 ${pendingActions.length} 项处置未完成` : '生成并完成贷后处置任务',
      tab: 'postloan', action: '去完成处置' },
  ]
})
const nextStep = computed(() => steps.value.find((s2) => !s2.done) || null)

/** G07/R4：§4.2 黄金故事九步（完成态由真实业务状态计算，每步可跳转验证） */
const goldenSteps = computed(() => {
  const s = state.value || {}
  const version = s.risk?.version || 0
  const dec = s.decisions || []
  const cyc = s.investigationCycles || []
  const hasApproved = dec.some((d) => d.decisionType === 'approval'
    && ['approve', 'conditional_approve'].includes(d.result))
  const hasConditions = (s.conditions || []).length > 0
  const hasTargeted = cyc.some((c) => c.kind === 'targeted')
  const hasBlocked = disbursements.value.some((d) => d.status === 'blocked')
  const hasExecuted = disbursements.value.some((d) => d.status === 'executed')
  const inPostLoan = ['post_loan', 'watchlist', 'closed'].includes(s.case?.stage)
  const hasLawsuit = externalEvents.value.some((e) => e.type === 'lawsuit')
  const hasIncremental = cyc.some((c) => c.kind === 'incremental')
  const actions = postLoanActions.value
  const pendingActions = actions.filter((a) => a.status !== 'done')
  return [
    { n: 1, title: '首次调查 V1', done: version >= 1,
      detail: version >= 1 ? 'V1 已落版（初始证据/异常/假设/Finding）' : '从 V0 档案生成 V1 风险状态',
      tab: 'investigation', action: '去发起首次调查' },
    { n: 2, title: '定向核实 V2', done: version >= 2 && hasTargeted,
      detail: version >= 2 && hasTargeted
        ? '现金流/关联交易疑点已定向核实，关键假设标记结论并落 V2'
        : '定向核实现金流与关联交易疑点，假设 verified/falsified 后生成 V2',
      tab: 'investigation', action: '去定向核实' },
    { n: 3, title: '人工条件审批', done: hasApproved && hasConditions,
      detail: hasApproved && hasConditions
        ? '人工理由与结构化审批条件（如抵押率 ≤ 60%）已登记'
        : '审批人给出人工理由并设置结构化条件（LLM 不代填）',
      tab: 'approval', action: '去条件审批' },
    { n: 4, title: '合同比对 · 放款被拒', done: hasBlocked,
      detail: hasBlocked
        ? '担保合同抵押率不一致（mismatch），放款被门禁阻断（422）'
        : '初始合同抵押率 75% > 60% → mismatch，尝试放款返回 422',
      tab: 'approval', action: '去合同比对/放款' },
    { n: 5, title: '修订合同 · 放款通过', done: hasExecuted,
      detail: hasExecuted
        ? '合同修订（抵押率 58%）比对 matched，放款执行并进入贷后'
        : '修订合同抵押率至 58% → matched 后放款',
      tab: 'approval', action: '去修订/放款' },
    { n: 6, title: '贷后监控', done: inPostLoan,
      detail: inPostLoan
        ? '已进入贷后监测工作区（收件箱 / 监控计划 / 处置任务）'
        : '放款后进入贷后监测工作区',
      tab: 'postloan', action: '去贷后监测' },
    { n: 7, title: '首次重大诉讼', done: hasLawsuit,
      detail: hasLawsuit
        ? '诉讼事件已投递并触发增量调查（不提前伪造 V3）'
        : '投递故事线首次诉讼事件，由事件触发后台增量调查',
      tab: 'postloan', action: '去投递诉讼事件' },
    { n: 8, title: '增量调查 V3 · Delta', done: version >= 3 && hasIncremental,
      detail: version >= 3 && hasIncremental
        ? `V3 已落版，可查看事件前后风险因子 Delta`
        : '事件唤醒 Case Agent，只调查受影响部分并生成 V3（含因子 Delta）',
      tab: 'risk', action: '去查看 V3/Delta' },
    { n: 9, title: '人工处置闭环', done: actions.length > 0 && !pendingActions.length,
      detail: actions.length
        ? `剩余 ${pendingActions.length} 项处置未完成`
        : '生成贷后处置建议/升级任务，人工接受或调整并完成',
      tab: 'postloan', action: '去完成处置' },
  ]
})
const goldenNext = computed(() => goldenSteps.value.find((st) => !st.done) || null)

function goTab(tab) {
  if (!tab) return
  window.dispatchEvent(new CustomEvent('go-tab', {
    detail: { tab, caseId: props.caseId },
  }))
}

// R18/B6 请求代际守卫：workspace + caseId + 代数构成视图数据身份，
// 晚到响应（切空间/切案后在途旧请求返回）不可回写当前视图。
// R19/B6：分资源代数——四加载器各自维护独立代数（共享单计数器时
// 同一 watch 批次内后调用的加载器会作废先返回的兄弟响应），
// 身份 key（workspace+caseId）仍共享：切空间/切案时 key 变化
// 使全部在途响应失效。
function reqKey() {
  return `${getWorkspace()}::${props.caseId || ''}`
}

let verGen = 0
async function loadVersions() {
  if (!props.caseId) return
  const gen = ++verGen
  const key = reqKey()
  try {
    const data = await api.get(`/api/cases/${props.caseId}/versions`)
    if (gen !== verGen || key !== reqKey()) return
    versions.value = data
  } catch {
    if (gen !== verGen || key !== reqKey()) return
    versions.value = []
  }
}

/** r3 REQ-0042：报告/Playbook/审计计数加载 */
let rptGen = 0
async function loadReports() {
  if (!props.caseId) return
  const gen = ++rptGen
  const key = reqKey()
  const data = await api.get(`/api/cases/${props.caseId}/reports`).catch(() => [])
  if (gen !== rptGen || key !== reqKey()) return
  reports.value = data
}

let astGen = 0
async function loadAssets() {
  if (!props.caseId) return
  const gen = ++astGen
  const key = reqKey()
  const pbs = await api.get('/api/playbooks').catch(() => [])
  const audit = await api.get(`/api/cases/${props.caseId}/audit-chain`).catch(() => [])
  if (gen !== astGen || key !== reqKey()) return
  playbooks.value = pbs
  auditCount.value = Array.isArray(audit) ? audit.length : 0
}

let prgGen = 0
async function loadProgress() {
  const cid = props.caseId
  if (!cid) return
  const gen = ++prgGen
  const key = reqKey()
  const [hitsData, ct, disb, pla, evts] = await Promise.all([
    api.get(`/api/cases/${cid}/policy/hits`).catch(() => []),
    api.get(`/api/cases/${cid}/contracts/latest`).catch(() => ({})),
    api.get(`/api/cases/${cid}/disbursements`).catch(() => []),
    api.get(`/api/cases/${cid}/post-loan-actions`).catch(() => []),
    api.get(`/api/cases/${cid}/external-events`).catch(() => []),
  ])
  if (gen !== prgGen || key !== reqKey()) return
  hits.value = hitsData
  contract.value = ct && ct.contractId ? ct : null
  disbursements.value = disb
  postLoanActions.value = pla
  externalEvents.value = evts
}
watch(() => props.caseId, () => {
  // R17/B6：caseId 为空（空演示空间/切换中）→ 清空各缓存列表，
  // 不保留上一空间的版本/计数残留
  if (!props.caseId) {
    versions.value = []
    reports.value = []
    playbooks.value = []
    auditCount.value = 0
    hits.value = []
    contract.value = null
    disbursements.value = []
    postLoanActions.value = []
    externalEvents.value = []
    return
  }
  loadVersions()
  loadProgress()
  loadReports()
  loadAssets()
}, { immediate: true })
</script>

<style scoped>
.count-row {
  display: flex;
  gap: 28px;
  flex-wrap: wrap;
}
.count-item {
  min-width: 72px;
  text-align: center;
}
.count-value {
  font-size: 20px;
  font-weight: 600;
  color: #303133;
}
.count-label {
  margin-top: 2px;
  font-size: 12px;
  color: #909399;
}
.quick-entries {
  margin-top: 12px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  align-items: center;
}
.arch-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.arch-oneline {
  font-size: 13px;
  color: #606266;
  line-height: 1.7;
}
.arch-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 10px;
}
.arch-item {
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 12px;
}
.arch-name {
  font-weight: 600;
  font-size: 13px;
  color: #409eff;
  margin-bottom: 4px;
}
.arch-text {
  font-size: 12px;
  color: #606266;
  line-height: 1.7;
}
.overview-row {
  display: flex;
  gap: 36px;
  flex-wrap: wrap;
}
.overview-item {
  min-width: 90px;
}
.overview-value {
  font-size: 22px;
  font-weight: 600;
  color: #303133;
}
.overview-label {
  margin-top: 2px;
  font-size: 12px;
  color: #909399;
}
.factors {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.factor-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.factor-name {
  font-weight: 600;
  min-width: 110px;
}
.factor-rationale {
  color: #606266;
  font-size: 13px;
}
.steps-row {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.step-chip {
  display: flex;
  align-items: center;
  gap: 6px;
  border: 1px solid #e4e7ed;
  border-radius: 14px;
  padding: 3px 10px 3px 4px;
  font-size: 12px;
  color: #909399;
  background: #fafbfc;
}
.step-chip .step-no {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: #c0c4cc;
  color: #fff;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.step-chip.done {
  color: #67c23a;
  border-color: #b3e19d;
  background: #f0f9eb;
}
.step-chip.done .step-no { background: #67c23a; }
.step-chip.current {
  color: #409eff;
  border-color: #b3d8ff;
  background: #ecf5ff;
  font-weight: 600;
}
.step-chip.current .step-no { background: #409eff; }
.step-chip.golden {
  border-color: #e6a23c;
}
.step-chip.golden.done {
  color: #b88230;
  border-color: #f3d19e;
  background: #fdf6ec;
}
.step-chip.golden.done .step-no { background: #e6a23c; }
.step-chip.golden.current {
  color: #c45c0f;
  border-color: #f3d19e;
  background: #fdf6ec;
}
.step-chip.golden.current .step-no { background: #e6a23c; }
.next-bar {
  margin-top: 10px;
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  color: #409eff;
}
.next-bar.alldone { color: #67c23a; }
.alldone-note {
  color: #909399;
  font-size: 12px;
  line-height: 1.6;
}
.split-cols {
  display: flex;
  gap: 16px;
}
.split-cols .bg-col {
  flex: 0 0 34%;
  border-right: 1px dashed #e4e7ed;
  padding-right: 16px;
}
.split-cols .cur-col { flex: 1; min-width: 0; }
.col-label {
  font-size: 12px;
  font-weight: 600;
  color: #909399;
  margin-bottom: 6px;
}
.col-text {
  line-height: 1.8;
  color: #606266;
  margin: 0 0 6px;
}
/* MONEY-FACT-r1：金额核验提示与“部分完成”标记 */
.amount-alert {
  margin: 0 0 8px;
}
.partial-tag {
  margin-left: 6px;
}
.full-text-btn {
  padding: 0;
  margin-bottom: 6px;
  font-size: 12px;
}
/* R50 §6.2-2：摘要来源分区提示（工具/evidenceId 不在摘要首行） */
.summary-source {
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
  margin: 0 0 8px;
}
.full-text-loading {
  color: #909399;
  padding: 24px 0;
  text-align: center;
}
.full-text-meta {
  font-size: 12px;
  color: #909399;
  margin-bottom: 10px;
  word-break: break-all;
}
.full-text-body {
  max-height: 62vh;
  overflow: auto;
  white-space: normal;
  word-break: break-word;
  font-size: 13px;
  line-height: 1.8;
  color: #303133;
  background: #fafbfc;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 12px 16px;
  margin: 0;
}
</style>
