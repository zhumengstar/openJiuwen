<script setup>
// REQ-0037 /evaluation：评测总览 + 操作入口（G15：不做只读看板）
// - 案例清单 + 定义池确认（双人独立复核流转）
// - Run 创建/清单/资格查询（真实执行链）
// - Pair 采集 + 独立裁决（采集/裁决责任分离）
// - 协议创建/批准/撤销（append-only 事件）
// FEAT-20261023-24（REQ-0037@r2 / CR §5.6）：分组导航六组（案例建设/专家工作台/
// 执行与回放/效果试验/协议/发布资格），不把所有表单堆成一页长卷；专家工作台以
// 可判断的 Case 为中心（任务/事实快照/必须禁止/允许解域/版本），确认文案映射
// 现有 decision 枚举（approved/rejected/second_review），不擅自引入新后台枚举；
// 目标数量与当前数量视觉分层；折叠仅为界面整洁，不构成金标访问隔离（以后端 RBAC 为准）。
// script 业务数据流不变，仅新增纯导航辅助（TABS/viewCaseAndGo）。
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import { fmtDateTime } from '../lib/format.js'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const summary = ref(null)
const state = ref('loading')
const errorText = ref('')
const cases = ref([])
const reviews = ref([])
const protocols = ref([])
const pairs = ref(null)
const pairsScopeNote = ref('')
const runs = ref([])
// R02/UX08-E：各子清单独立加载错误（错误不伪装空态）
const casesError = ref('')
const reviewsError = ref('')
const protocolsError = ref('')
const pairsError = ref('')
const runsError = ref('')

// ---- 操作状态 ----
const tab = ref('cases') // cases / workbench / runs / pairs / protocols / qualification
// FEAT-20261023-24（REQ-0037@r2）：六组分组导航（纯展示常量）
const TABS = [
  ['cases', '案例建设'],
  ['workbench', '专家工作台'],
  ['runs', '执行与回放'],
  ['pairs', '效果试验'],
  ['protocols', '协议'],
  ['qualification', '发布资格'],
]
const actionMsg = ref('')
const actionErr = ref('')
const busy = ref(false)

// 案例操作
const caseDetail = ref(null)
// FEAT-20261023-24（REQ-0037@r2）：专家工作台 Case 选择器（纯 UI 状态，非业务数据）
const casePick = ref('')
// R02/UX08-C：案例客户端过滤 + 分页（每页 10 条）
const caseStatusFilter = ref('all')
const caseSearch = ref('')
const casePage = ref(1)
const CASE_PAGE_SIZE = 10
// R02/UX08-D：勾选案例 → 填充创建 Run 表单
const selectedCaseIds = ref([])
// FEAT-20261020-11（R03/F07）：逐案例确认草稿——不再全表共用一组 decision/reason
const confirmDrafts = reactive({}) // case_id -> { decision, reason }
function draftFor(c) {
  if (!confirmDrafts[c.case_id]) confirmDrafts[c.case_id] = { decision: 'approved', reason: '' }
  return confirmDrafts[c.case_id]
}
// Run 创建
const runCaseIds = ref('')
const runBaselines = ref('B1')
// Run 详情
const runDetail = ref(null)
// Run 执行结果
const execUnitsResult = ref(null)
// Pair 采集
const pairMapping = ref('')
const pairCutoff = ref('')
const pairB0Ref = ref('')
const pairB4Ref = ref('')
// R02/UX08-J：采集目标 Run 下拉选择
const pairTargetRunId = ref('')
// R02/UX09-G：计时五分项（分钟）——五项全填才提交 timing，否则不含（后端记 null，阻断正式资格）
const TIMING_FIELDS = [
  ['human_active_time', '人工操作耗时'],
  ['human_review_time', '人工复核耗时'],
  ['waiting_time', '等待耗时'],
  ['end_to_end_time', '端到端耗时'],
  ['system_latency', '系统时延'],
]
const pairTiming = ref({ human_active_time: '', human_review_time: '', waiting_time: '', end_to_end_time: '', system_latency: '' })
// FEAT-20261020-11（R03/F08）：B0/B4 分别计时——人工原流程与 AI 辅助流程各自测量
const timingMode = ref('single') // single：单套共用 / split：B0/B4 两套
const pairTimingB0 = ref({ human_active_time: '', human_review_time: '', waiting_time: '', end_to_end_time: '', system_latency: '' })
const pairTimingB4 = ref({ human_active_time: '', human_review_time: '', waiting_time: '', end_to_end_time: '', system_latency: '' })
const timingSource = ref('stopwatch') // stopwatch / external_import / manual_estimate
const timingNote = ref('')
const TIMING_SOURCE_LABEL = { stopwatch: '现场计时', external_import: '外部工时（经核验）', manual_estimate: '人工估算（需理由）' }
// R02/UX09-H：任务绑定输入（来源 + 引用；均为空 → task_binding: {}）
const pairTaskSource = ref('')
const pairTaskRef = ref('')
// Pair 资格查询（R02/UX08-F：理由码中文映射）
const qualPairId = ref('')
const qualProtocol = ref('')
const pairQual = ref(null)
// Pair 裁决
const adjudicatePairId = ref('')
const adjudicateDecision = ref('yes')
const adjudicateReason = ref('')
// R02/UX09-I：裁决修订按目标 Run 下 Pair 的 latest_revision 解析，不再硬编码 r1
const adjudicateTargetRunId = ref('')
// 协议创建
const protoId = ref('')
const protoMinN = ref(1)
const protoTrial = ref('')
// 协议操作
const protoActionId = ref('')
const protoActionRev = ref(1)

const isExpert = computed(() => ['expert', 'admin'].includes(auth.principal?.role))
const canCaseWrite = computed(() => auth.can('evaluation:case:write'))
// F07：我的待评——当前用户可处理的合成待确认案例（专家视角首屏）
const myPending = computed(() => cases.value.filter((c) => !c.restricted && c.truth_status === 'synthetic_pending_expert'))

// R02/UX08-B/F：中文标签映射
const CASE_STATUS_ZH = {
  synthetic_pending_expert: '合成待专家确认',
  expert_confirmed: '专家已确认',
  rejected: '已拒绝',
  expert_second_review: '专家二次复核',
}
// FEAT-20261024-30（R23 §6.1 data_operations/UI）：案例列表提供业务名称入口，
// 不让专家在技术 ID 中盲选——按 suite 映射业务语境名称。
// FEAT-20261026-45（R30 §5 建议2）：业务差异标题优先取后端种子 task.biz_title
// （客户/风险差异/版本），旧数据无该字段回退套件映射，不虚构。
const SUITE_BIZ_NAME = {
  'liquidity-alert': '现金流回款延迟反例',
  'strategic-allocation': '战略资产配置',
  'alternative-valuation': '另类资产估值',
}
function caseBizName(c) {
  const base = c.task?.biz_title || SUITE_BIZ_NAME[c.suite] || c.task?.title || ''
  if (!base) return '—'
  const status = c.truth_status === 'synthetic_pending_expert' ? '（合成·待专家确认）' : ''
  return base + status
}
// FEAT-20261031-57（R47 §页面建议3）：案例列表业务名称优先，长 case_id 折叠为短 ID；
// 完整 ID 仍保留在 title 提示与详情/原始快照中，不影响勾选值与后端合同。
function shortCaseId(id) {
  if (!id) return '—'
  return id.length > 18 ? id.slice(0, 15) + '…' : id
}
// FEAT-37（R26 §4.3）：选择器风险点摘要——来自事实描述（task.objective），截断到 40 字，不虚构
function caseRiskBrief(c) {
  const o = (c.task?.objective || '').trim()
  if (!o) return '无事实描述'
  return o.length > 40 ? o.slice(0, 40) + '…' : o
}
// FEAT-20261023-24（REQ-0037@r2）：专家工作台确认文案映射现有 decision 枚举，不新增后台枚举
const DECISION_ZH = {
  approved: '正确（确认入库）',
  rejected: '拒绝（不合规）',
  second_review: '资料不足（转二次复核）',
}
// FEAT-20261031-59（R48 §仍有的项目差距）：成功提示中文为主，未知枚举回退原值。
// 仅作用于 actionMsg；提交值、下拉选项与详情技术字段保持不变。
const ADJUDICATION_ZH = {
  yes: '一致（确认）',
  no: '不一致（否定）',
  disputed: '有争议',
  arbitrated_yes: '仲裁确认',
  arbitrated_no: '仲裁否定',
}
const PAIR_QUAL_STATUS_ZH = {
  qualified: '具备正式资格',
  not_established: '未建立',
}
// R49/FEAT59：未知枚举回退原值；只查自有属性，避免 constructor/toString/__proto__
// 命中 Object.prototype 而显示函数或对象文本（值仍原样展示，不改后端枚举）。
function zhLabel(map, value) {
  if (value == null || value === '') return '—'
  return Object.prototype.hasOwnProperty.call(map, value) ? map[value] : String(value)
}
function reviewSubmittedMsg(r) {
  const decision = zhLabel(DECISION_ZH, r?.review?.decision)
  const transition = r?.case_transition ? `，案例流转 → ${zhLabel(CASE_STATUS_ZH, r.case_transition.to)}` : ''
  return `评审已提交：${decision}${transition}`
}
function adjudicationSubmittedMsg(r) {
  const a = r?.adjudication || {}
  return `裁决已提交：${zhLabel(ADJUDICATION_ZH, a.decision)}@r${a.pair_revision}（${a.adjudicator}）`
}
function pairQualificationMsg(r) {
  return `Pair 资格已查询：${r?.pair_id}@r${r?.revision} → ${zhLabel(PAIR_QUAL_STATUS_ZH, r?.qualification?.status)}`
}
function demoImportedMsg(r) {
  return r?.imported
    ? `演示候选已导入：${r.case_id}（${zhLabel(CASE_STATUS_ZH, r.truth_status)}；由专家判断后流转，不预填通过）`
    : `演示候选已存在：${r.case_id}（幂等，不重复导入）`
}
// Pair 资格理由码 → 中文（码表来自后端 pair_eligibility）
const REASON_ZH = {
  timing_not_collected: '计时未采集',
  adjudicator_is_collector: '采集者自裁（无效）',
  no_independent_adjudication: '无有效独立裁决',
  unresolved_negative_or_disputed: '存在未解决 no/disputed',
  no_positive_adjudication: '无通过裁决（yes/arbitrated_yes）',
  sample_below_min_n: '样本低于最小 N',
  synthetic_pair: '合成演示 Pair（不进正式分子）',
}
const reasonLabel = (code) => REASON_ZH[code] ?? code

// R02/UX08-C：客户端过滤 + 每页 10 条切片
// FEAT-20261024-28：专家可判断材料存在性（事实/工具快照/候选样例/独立参考/处置边界任一存在）
const hasMaterials = computed(() => {
  const ep = caseDetail.value?.episode || {}
  return Boolean(ep.facts?.length || ep.tool_snapshots?.length || ep.candidate_samples?.length
    || ep.independent_reference || ep.disposition_boundary)
})
const filteredCases = computed(() => {
  const kw = caseSearch.value.trim().toLowerCase()
  return cases.value.filter((c) =>
    (caseStatusFilter.value === 'all' || c.truth_status === caseStatusFilter.value)
    && (!kw || [c.case_id, c.suite, c.task?.objective].some((v) => (v || '').toLowerCase().includes(kw))))
})
const caseTotalPages = computed(() => Math.max(1, Math.ceil(filteredCases.value.length / CASE_PAGE_SIZE)))
const pagedCases = computed(() => {
  const p = Math.min(casePage.value, caseTotalPages.value)
  return filteredCases.value.slice((p - 1) * CASE_PAGE_SIZE, p * CASE_PAGE_SIZE)
})
watch([caseStatusFilter, caseSearch], () => { casePage.value = 1 })

// R02/UX08-F：已批准且未撤销的协议（Pair 资格 min_N 绑定）
const approvedProtocols = computed(() => protocols.value.filter((p) => p.approved && !p.revoked))

async function safe(fn) {
  actionErr.value = ''
  actionMsg.value = ''
  busy.value = true
  try {
    await fn()
  } catch (e) {
    actionErr.value = e.message || String(e)
  } finally {
    busy.value = false
  }
}

async function loadAll() {
  try {
    const r = await api.get('/api/evaluation')
    summary.value = {
      cases_total: r.case_counts?.total ?? 0,
      synthetic: r.case_counts?.synthetic_pending_expert ?? 0,
      confirmed: r.case_counts?.expert_confirmed ?? 0,
      rejected: r.case_counts?.rejected ?? 0,
      variants: r.case_counts?.variants ?? 0,
      development: r.case_counts?.development ?? 0,
      closed: r.case_counts?.closed ?? 0,
      pairs_total: r.pilot_pairs ?? 0,
      protocols_total: r.protocols ?? 0,
      targets: r.expert_confirmed_targets ?? {},
    }
    state.value = 'ok'
    await Promise.all([loadCases(), loadReviews(), loadProtocols(), loadPairs(), loadRuns()])
  } catch (e) {
    state.value = e.status === 403 ? 'forbidden' : 'error'
    errorText.value = e.message
  }
}

// R02/UX08-E：每清单独立 loadError——失败显示 error 态，只有确认无数据才显示 empty
async function loadCases() {
  try {
    cases.value = (await api.get('/api/evaluation/cases')).items ?? []
    casesError.value = ''
  } catch (e) { cases.value = []; casesError.value = e.message || String(e) }
}
async function loadReviews() {
  try {
    reviews.value = (await api.get('/api/evaluation/expert-reviews')).items ?? []
    reviewsError.value = ''
  } catch (e) { reviews.value = []; reviewsError.value = e.message || String(e) }
}
async function loadProtocols() {
  try {
    protocols.value = (await api.get('/api/evaluation/protocols')).items ?? []
    protocolsError.value = ''
  } catch (e) { protocols.value = []; protocolsError.value = e.message || String(e) }
}
async function loadPairs() {
  try {
    const pp = await api.get('/api/evaluation/pilot-pairs?target_run_id=whole_store')
    pairs.value = pp.items ?? []
    pairsScopeNote.value = pp.note ?? '全库采集进展，不提供正式门禁结论'
    pairsError.value = ''
  } catch (e) { pairs.value = []; pairsError.value = e.message || String(e) }
}
async function loadRuns() {
  try {
    runs.value = (await api.get('/api/evaluation/runs')).items ?? []
    runsError.value = ''
  } catch (e) { runs.value = []; runsError.value = e.message || String(e) }
}

function viewCase(c) {
  safe(async () => { caseDetail.value = await api.get(`/api/evaluation/cases/${c.case_id}`) })
}

// FEAT-20261023-24（REQ-0037@r2）：纯导航辅助——清单行"详情"跳专家工作台，不改业务
function viewCaseAndGo(c) {
  viewCase(c)
  tab.value = 'workbench'
}

function submitConfirm(c) {
  const d = confirmDrafts[c.case_id] || { decision: 'approved', reason: '' }
  safe(async () => {
    const r = await api.post(`/api/evaluation/expert-reviews`, {
      pool: 'definition_pool',
      case_id: c.case_id,
      decision: d.decision,
      blinded: true,
      reason: d.reason || `定义池${d.decision}`,
    })
    actionMsg.value = reviewSubmittedMsg(r)
    delete confirmDrafts[c.case_id]
    await Promise.all([loadCases(), loadReviews()])
  })
}

// F07：导入内置演示候选（admin；幂等；truth_status=synthetic_pending_expert 不预填通过）
function importDemoCase() {
  safe(async () => {
    const r = await api.post('/api/evaluation/cases/import-demo')
    actionMsg.value = demoImportedMsg(r)
    await Promise.all([loadCases(), loadAll()])
  })
}

// R02/UX08-D：用勾选案例填充创建 Run 表单（保留手填入口，仍走单次创建端点）
function fillRunFromSelection() {
  if (!selectedCaseIds.value.length) return
  runCaseIds.value = selectedCaseIds.value.join(',')
}

function createRun() {
  safe(async () => {
    const ids = runCaseIds.value.split(',').map(s => s.trim()).filter(Boolean)
    if (!ids.length) throw new Error('请填写 case_id 列表')
    const r = await api.post('/api/evaluation/runs', { case_ids: ids, baselines: runBaselines.value.split(',').map(s => s.trim()).filter(Boolean) })
    actionMsg.value = `Run 已创建：${r.run.id}（${r.run.case_count} 案例 × ${r.run.baselines}）`
    await loadRuns()
  })
}

function viewRun(id) {
  safe(async () => { runDetail.value = await api.get(`/api/evaluation/runs/${id}`) })
}

function viewQualification(id) {
  safe(async () => {
    const r = await api.get(`/api/evaluation/runs/${id}/qualification`)
    runDetail.value = { ...(runDetail.value ?? {}), qualification: r }
  })
}

// FEAT-20261023-24（REQ-0037@r2）：纯导航辅助——Run 资格查询后跳发布资格组
function viewQualificationAndGo(id) {
  viewQualification(id)
  tab.value = 'qualification'
}

function submitExecutionUnits(id) {
  safe(async () => {
    // G15：运行评测入口——按计划网格提交执行单元（服务端执行断言，不接受人工 passed）
    const plan = runDetail.value?.plan?.execution_units ?? []
    if (!plan.length) throw new Error('该 Run 无计划网格，请先确认 Run 详情')
    const units = plan.map(u => ({ case_id: u.case_id, baseline: u.baseline, run_index: u.run_index, artifact_ref: `demo-artifact:${u.case_id}:${u.baseline}` }))
    const r = await api.post(`/api/evaluation/runs/${id}/execution-units`, units)
    execUnitsResult.value = r
    actionMsg.value = `执行单元已提交：${r.units.length} 个（通过 ${r.units.filter(u => u.passed).length}）`
    await loadRuns()
  })
}

function collectPair() {
  safe(async () => {
    if (!pairMapping.value || !pairCutoff.value || !pairB0Ref.value || !pairB4Ref.value) throw new Error('请填写完整采集字段')
    // R02/UX09-G + R03/F08：计时五分项（分钟）全部填写才提交；任一留空 → 不含计时（阻断正式资格）
    const readTiming = (src, prefix) => {
      const vals = {}
      for (const [k, label] of TIMING_FIELDS) {
        const raw = src[k]
        if (raw === '' || raw === null || raw === undefined) continue
        const n = Number(raw)
        if (!Number.isFinite(n) || n < 0) throw new Error(`${prefix}计时项「${label}」必须是非负数字（分钟）`)
        vals[k] = n
      }
      return vals
    }
    const timingComplete = (vals) => TIMING_FIELDS.every(([k]) => k in vals)
    // R02/UX09-H：任务绑定按输入组装；来源与引用均空 → 空 dict
    const taskBinding = {}
    if (pairTaskSource.value) taskBinding.source = pairTaskSource.value
    if (pairTaskRef.value) taskBinding.task_ref = pairTaskRef.value
    const content = {
      client_mapping_ref: pairMapping.value,
      task_binding: taskBinding,
      info_cutoff: pairCutoff.value,
      artifacts: { baseline_artifacts: { B0: [pairB0Ref.value], B4: [pairB4Ref.value] } },
    }
    let timingSubmitted = false
    if (timingMode.value === 'split') {
      // F08：B0/B4 分别计时，两套必须齐备（缺一侧不提交，资格按未采集阻断）
      const b0 = readTiming(pairTimingB0.value, 'B0 ')
      const b4 = readTiming(pairTimingB4.value, 'B4 ')
      if (timingComplete(b0) && timingComplete(b4)) {
        const meta = { source: timingSource.value, note: timingNote.value }
        content.timing_by_baseline = { B0: { ...b0, ...meta }, B4: { ...b4, ...meta } }
        timingSubmitted = true
      }
    } else {
      const timingVals = readTiming(pairTiming.value, '')
      if (timingComplete(timingVals)) {
        content.timing = { ...timingVals, source: timingSource.value, note: timingNote.value }
        timingSubmitted = true
      }
    }
    const r = await api.post('/api/evaluation/pilot-pairs', {
      content,
      target_run_id: pairTargetRunId.value || null,
    })
    actionMsg.value = `Pair 已采集：${r.pair.pair_id}@r1（采集人 ${r.pair.collector}）` + (timingSubmitted ? '' : '；计时未采集（不齐备不提交），该 Pair 不进入正式资格')
    pairMapping.value = ''; pairCutoff.value = ''; pairB0Ref.value = ''; pairB4Ref.value = ''
    pairTaskSource.value = ''; pairTaskRef.value = ''
    for (const [k] of TIMING_FIELDS) pairTiming.value[k] = ''
    for (const [k] of TIMING_FIELDS) { pairTimingB0.value[k] = ''; pairTimingB4.value[k] = '' }
    timingNote.value = ''
    await loadPairs()
  })
}

function adjudicate() {
  safe(async () => {
    if (!adjudicateTargetRunId.value) throw new Error('请选择目标 Run（用于解析 Pair 最新修订）')
    if (!adjudicatePairId.value || !adjudicateReason.value) throw new Error('请填写 Pair ID 与裁决理由')
    // R02/UX09-I：pair_revision 按目标 Run 下该 Pair 的 latest_revision 解析，不硬编码 r1
    let target
    try {
      const pp = await api.get(`/api/evaluation/pilot-pairs?target_run_id=${encodeURIComponent(adjudicateTargetRunId.value)}`)
      target = (pp.items ?? []).find((p) => p.pair_id === adjudicatePairId.value)
    } catch (e) {
      throw new Error(`无法解析 Pair 修订（查询目标 Run 失败）：${e.message || e}`)
    }
    if (!target?.latest_revision) throw new Error(`目标 Run ${adjudicateTargetRunId.value} 下无 Pair ${adjudicatePairId.value}，无法确定修订号，已拒绝提交`)
    const r = await api.post(`/api/evaluation/pilot-pairs/${adjudicatePairId.value}/adjudications`, {
      pair_revision: target.latest_revision, decision: adjudicateDecision.value, reason: adjudicateReason.value,
    })
    actionMsg.value = adjudicationSubmittedMsg(r)
    adjudicateReason.value = ''
  })
}

// R02/UX08-F：Pair 资格查询（min_N 先参与判定：绑定已批准协议，理由码中文展示）
function viewPairQualification() {
  safe(async () => {
    if (!qualPairId.value || !qualProtocol.value) throw new Error('请选择 Pair 与已批准协议')
    const [pid, rev] = qualProtocol.value.split('@r')
    const r = await api.get(`/api/evaluation/pilot-pairs/${qualPairId.value}/qualification?protocol_id=${encodeURIComponent(pid)}&protocol_revision=${rev}`)
    pairQual.value = r
    actionMsg.value = pairQualificationMsg(r)
  })
}

function createProtocol() {
  safe(async () => {
    if (!protoId.value || !protoTrial.value) throw new Error('请填写协议 ID 与 trial ID')
    const content = {
      protocol_id: protoId.value, revision: 1, trial_id: protoTrial.value, initiator: auth.principal?.username,
      scope: { run_ids: [], task_suites: [], domains: [], populations: [] },
      comparison: { baselines: ['B0', 'B4'], primary_metrics: ['quality'] },
      statistics: { independent_unit: 'client', min_n: Number(protoMinN.value) },
    }
    const r = await api.post('/api/evaluation/protocols', { protocol: content })
    actionMsg.value = `协议已创建：${r.protocol.protocol_id}@r${r.protocol.revision}（待批准）`
    await loadProtocols()
  })
}

function approveProtocol() {
  safe(async () => {
    const r = await api.post(`/api/evaluation/protocols/${protoActionId.value}/approve`, { revision: Number(protoActionRev.value) })
    actionMsg.value = `协议已批准：${r.protocol.protocol_id}@r${r.protocol.revision}`
    await loadProtocols()
  })
}

function revokeProtocol() {
  safe(async () => {
    const r = await api.post(`/api/evaluation/protocols/${protoActionId.value}/revoke`, { revision: Number(protoActionRev.value) })
    actionMsg.value = `协议已撤销：${r.protocol.protocol_id}@r${r.protocol.revision}`
    await loadProtocols()
  })
}

onMounted(loadAll)
</script>

<template>
  <div class="pba-page">
    <!-- 页头（REQ-0037@r2：业务标题主，目标数量与当前数量视觉分层在概况卡） -->
    <header class="page-head">
      <div>
        <div class="pba-eyebrow">Evaluation Governance · 评测治理</div>
        <h1 class="pba-h1">评测治理</h1>
        <p class="pba-sub">案例建设、专家确认、运行执行、配对试验与协议资格的完整工作台；全部计数为真实数据，目标仅为覆盖目标。</p>
      </div>
    </header>

    <section v-if="state === 'loading'" class="pba-card"><StateBox state="loading" /></section>
    <section v-else-if="state === 'forbidden'" class="pba-card">
      <StateBox state="forbidden" detail="当前角色无权查看评测（需 reviewer/expert/admin）" />
    </section>
    <section v-else-if="state === 'error'" class="pba-card"><StateBox state="error" :detail="errorText" /></section>

    <template v-else-if="summary">
      <!-- FEAT-37（R26 §4.3）：专家工作台首屏任务优先——统计折叠为次级（默认收起，
           aria 可达），不把技术导航置于判断任务之前 -->
      <section class="pba-card">
        <details class="stats-fold" data-testid="episode-stats">
          <summary>Episode 概况（真实计数，不冒充目标）· 点开查看 {{ summary.cases_total }} Case / {{ summary.pairs_total }} Pair</summary>
          <div class="stats">
            <div class="stat"><b>{{ summary.cases_total }}</b><span>Case 总数</span></div>
            <div class="stat"><b>{{ summary.confirmed }}</b><span>专家确认</span></div>
            <div class="stat"><b>{{ summary.synthetic }}</b><span>合成待确认</span></div>
            <div class="stat"><b>{{ summary.variants }}</b><span>变体</span></div>
            <div class="stat"><b>{{ summary.development }}</b><span>开发集</span></div>
            <div class="stat"><b>{{ summary.closed }}</b><span>闭集（受限）</span></div>
            <div class="stat"><b>{{ summary.pairs_total }}</b><span>Pair 总数</span></div>
            <div class="stat"><b>{{ summary.protocols_total }}</b><span>评测协议</span></div>
          </div>
          <p class="target-bar">覆盖目标：母案例 {{ summary.targets.mother_cases ?? '—' }}、候选 {{ summary.targets.candidates ?? '—' }}、变体 {{ summary.targets.variants ?? '—' }}、闭集占比 {{ ((summary.targets.closed_ratio ?? 0) * 100).toFixed(0) }}%<span class="dim">（目标为覆盖目标，上方为真实计数，两者分层呈现）</span></p>
          <StateBox
            v-if="!summary.confirmed"
            state="not_established"
            title="专家确认案例尚未建立"
            :detail="summary.cases_total
              ? `已入库 ${summary.cases_total} 例合成候选（未获双人独立确认）；确认流转在定义池完成，不以合成数据冒充专家确认`
              : '尚无任何案例入库：先用「案例建设」组导入演示与 12 母案例种子包，或批量入库新候选，再走双人确认'" />
        </details>
      </section>

      <!-- 六组分组导航（REQ-0037@r2） -->
      <nav class="tabs" role="tablist">
        <button v-for="t in TABS" :key="t[0]" role="tab" :aria-selected="tab === t[0]" :class="{ active: tab === t[0] }" @click="tab = t[0]">{{ t[1] }}</button>
      </nav>

      <p v-if="actionMsg" class="okmsg">{{ actionMsg }}</p>
      <p v-if="actionErr" class="errmsg">{{ actionErr }}</p>

      <!-- 组1：案例建设（清单 + 导入 + 勾选） -->
      <section v-if="tab === 'cases'" class="pba-card">
        <h3 class="pba-h3">案例建设（清单与入库）</h3>
        <div v-if="canCaseWrite" class="mypending">
          <button class="pba-btn pba-btn-primary pba-btn-sm" :disabled="busy" @click="importDemoCase">导入待审种子包（1 演示 + 12 母案例）</button>
          <span class="dim">共 13 例内置候选以 synthetic_pending_expert 入库（幂等，已存在跳过），由专家判断流转，不预填通过</span>
        </div>
        <div class="formrow">
          <select v-model="caseStatusFilter">
            <option value="all">全部状态</option>
            <option v-for="(label, s) in CASE_STATUS_ZH" :key="s" :value="s">{{ label }}</option>
          </select>
          <input v-model="caseSearch" placeholder="搜索 case_id / 套件 / 事实描述" />
          <span class="dim">已勾选 {{ selectedCaseIds.length }} 例（供「执行与回放」组创建 Run）</span>
        </div>
        <StateBox v-if="casesError" state="error" :detail="casesError" />
        <div v-else-if="pagedCases.length" class="pba-table-wrap">
          <table class="tbl">
            <thead><tr><th></th><th>业务名称</th><th>事实描述</th><th>套件</th><th>分区</th><th>状态</th><th>必须做/禁止</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="c in pagedCases" :key="c.case_id">
                <td><input type="checkbox" :value="c.case_id" v-model="selectedCaseIds" /></td>
                <td class="biz-name">
                  <b>{{ caseBizName(c) }}</b>
                  <span class="case-id-short mono" :title="`完整 case_id：${c.case_id}`">{{ shortCaseId(c.case_id) }}</span>
                </td>
                <td class="obj" :title="c.task?.objective">{{ c.task?.objective || '—' }}</td>
                <td>{{ c.suite }}</td>
                <td>{{ c.partition }}</td>
                <td>{{ CASE_STATUS_ZH[c.truth_status] || c.truth_status || '—' }}</td>
                <td>{{ c.must_do_count }} / {{ c.must_not_count }}</td>
                <td class="ops">
                  <button class="pba-link" @click="viewCaseAndGo(c)">详情</button>
                  <template v-if="isExpert && !c.restricted && c.truth_status === 'synthetic_pending_expert'">
                    <!-- R03/F07：逐案例独立草稿，行间互不覆盖 -->
                    <select v-model="draftFor(c).decision" title="确认结论（技术枚举值在专家工作台详情保留）"><option value="approved">{{ DECISION_ZH.approved }}</option><option value="rejected">{{ DECISION_ZH.rejected }}</option><option value="second_review">{{ DECISION_ZH.second_review }}</option></select>
                    <input v-model="draftFor(c).reason" placeholder="本案例确认理由" class="mini" @keydown.enter="submitConfirm(c)" />
                    <button class="pba-link" @click="submitConfirm(c)">提交确认</button>
                  </template>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <StateBox v-else state="empty" title="暂无案例" detail="无符合条件的案例（或尚未入库）。" />
        <div v-if="!casesError && filteredCases.length" class="formrow">
          <button class="pba-btn pba-btn-secondary pba-btn-sm" :disabled="casePage <= 1" @click="casePage -= 1">上一页</button>
          <span class="dim">第 {{ Math.min(casePage, caseTotalPages) }} / {{ caseTotalPages }} 页，共 {{ filteredCases.length }} 条</span>
          <button class="pba-btn pba-btn-secondary pba-btn-sm" :disabled="casePage >= caseTotalPages" @click="casePage += 1">下一页</button>
        </div>
        <p class="dim">定义池双人独立复核：≥2 个不同 reviewer approved → expert_confirmed；任一 rejected → 终态。admin 仅为演示标记。定义池（案例设计）与产物池（Run 评分）分离；开放（开发集）与闭集（受限）分区标注。</p>
      </section>

      <!-- 组2：专家工作台（以可判断的 Case 为中心） -->
      <section v-if="tab === 'workbench'" class="pba-card">
        <h3 class="pba-h3">专家工作台（以可判断的 Case 为中心）</h3>
        <!-- R03/F07：我的待评首屏——专家登录后第一眼看到待处理项与入口 -->
        <div class="mypending" data-testid="my-pending">
          <span><b>{{ myPending.length }}</b> 例合成候选待专家确认</span>
          <button class="pba-link" @click="caseStatusFilter = 'synthetic_pending_expert'; tab = 'cases'">只看待确认</button>
          <button class="pba-link" @click="caseStatusFilter = 'all'; tab = 'cases'">查看全部</button>
        </div>
        <div class="formrow">
          <select v-model="casePick" @change="casePick && viewCase(casePick)">
            <option value="" disabled>选择 Case 查看详情</option>
            <!-- FEAT-37（R26 §4.3）：业务名称+风险点+状态为主，ID 次级 -->
            <option v-for="c in cases" :key="c.case_id" :value="c">{{ caseBizName(c) }}｜{{ caseRiskBrief(c) }}｜{{ CASE_STATUS_ZH[c.truth_status] || c.truth_status }}（{{ c.case_id }}）</option>
          </select>
        </div>

        <div v-if="caseDetail" class="case-bench">
          <div class="cb-head">
            <b class="cb-title">{{ caseDetail.case_id }}</b>
            <span class="pba-chip pba-chip-purple">r{{ caseDetail.case_revision }}</span>
            <span class="pba-chip" :class="caseDetail.partition === 'closed' ? 'pba-chip-gold' : 'pba-chip-muted'">{{ caseDetail.partition === 'closed' ? '闭集（受限）' : '开发集（开放）' }}</span>
            <span class="pba-chip pba-chip-blue">{{ CASE_STATUS_ZH[caseDetail.truth_status] || caseDetail.truth_status }}</span>
          </div>
          <div class="cb-grid">
            <div class="cb-block">
              <h4 class="pba-h4">任务（事实描述）</h4>
              <p>{{ caseDetail.episode?.task?.objective || '—' }}</p>
              <p class="dim">信息截止：{{ caseDetail.episode?.task?.info_cutoff || '—' }}</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">允许解域（可接受终态）</h4>
              <p>{{ (caseDetail.episode?.acceptable_terminal_states ?? []).join('；') || '—' }}</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">必须做</h4>
              <ul v-if="caseDetail.episode?.must_do?.length"><li v-for="(m, i) in caseDetail.episode.must_do" :key="i">{{ m }}</li></ul>
              <p v-else class="dim">—</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">禁止</h4>
              <ul v-if="caseDetail.episode?.must_not?.length"><li v-for="(m, i) in caseDetail.episode.must_not" :key="i">{{ m }}</li></ul>
              <p v-else class="dim">—</p>
            </div>
          </div>
          <!-- R22 §5 工作包1：专家可判断材料（事实/工具快照/候选样例/独立参考/处置边界） -->
          <div v-if="hasMaterials" class="cb-materials" data-testid="episode-materials">
            <div class="cb-block">
              <h4 class="pba-h4">事实清单（{{ caseDetail.episode.facts.length }} 条）</h4>
              <ul v-if="caseDetail.episode?.facts?.length">
                <li v-for="f in caseDetail.episode.facts" :key="f.fact_id">
                  [{{ f.kind }}] {{ f.statement }}<span v-if="f.amount !== null && f.amount !== undefined">（{{ f.amount }} 万元{{ f.month ? `，第 ${f.month} 月` : '' }}{{ f.certainty ? `，${f.certainty === 'confirmed' ? '已确定' : '概率 ' + (f.probability ?? '—')}` : '' }}）</span>
                </li>
              </ul>
              <p v-else class="dim">—</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">工具快照（{{ caseDetail.episode?.tool_snapshots?.length || 0 }} 份）</h4>
              <details v-for="t in caseDetail.episode?.tool_snapshots || []" :key="t.snapshot_id" class="cb-sub">
                <summary>{{ t.snapshot_id }} · {{ t.tool }}{{ t.engine_version ? ` @${t.engine_version}` : '' }}{{ t.note ? `：${t.note}` : '' }}</summary>
                <pre class="json">输入：{{ JSON.stringify(t.inputs, null, 2) }}
输出：{{ JSON.stringify(t.result, null, 2) }}</pre>
              </details>
              <p v-if="!caseDetail.episode?.tool_snapshots?.length" class="dim">—</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">候选判断样例（{{ caseDetail.episode?.candidate_samples?.length || 0 }} 份，正确/错误成对）</h4>
              <div v-for="s in caseDetail.episode?.candidate_samples || []" :key="s.sample_id" class="cand-sample" :class="s.verdict === 'correct' ? 'cand-correct' : 'cand-wrong'">
                <b>{{ s.verdict === 'correct' ? '✓ 正确样例' : '✕ 错误样例' }}（{{ s.sample_id }}）</b>
                <p>{{ s.conclusion }}</p>
                <p class="dim">{{ s.rationale }}</p>
                <p class="dim">数值声明：{{ JSON.stringify(s.numeric_claims) }}</p>
              </div>
              <p v-if="!caseDetail.episode?.candidate_samples?.length" class="dim">—</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">独立参考与容差（分项裁决金标）</h4>
              <template v-if="caseDetail.episode?.independent_reference">
                <p class="dim">推导：{{ caseDetail.episode.independent_reference.derivation }}</p>
                <p class="dim" v-if="caseDetail.episode.independent_reference.source">来源：{{ caseDetail.episode.independent_reference.source }}</p>
                <div v-if="caseDetail.episode.independent_reference.items?.length" class="pba-table-wrap">
                  <table class="tbl">
                    <thead><tr><th>指标</th><th>参考值</th><th>容差</th><th>单位</th></tr></thead>
                    <tbody>
                      <tr v-for="i in caseDetail.episode.independent_reference.items" :key="i.metric">
                        <td class="mono">{{ i.metric }}</td><td class="num">{{ i.value }}</td><td class="num">{{ i.tolerance }}</td><td>{{ i.unit || '—' }}</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </template>
              <p v-else class="dim">—</p>
            </div>
            <div class="cb-block">
              <h4 class="pba-h4">处置边界（禁止/需人工确认）</h4>
              <template v-if="caseDetail.episode?.disposition_boundary">
                <p v-if="caseDetail.episode.disposition_boundary.forbidden_actions?.length"><b>禁止：</b>{{ caseDetail.episode.disposition_boundary.forbidden_actions.join('；') }}</p>
                <p v-if="caseDetail.episode.disposition_boundary.human_confirmation_required?.length"><b>需人工确认：</b>{{ caseDetail.episode.disposition_boundary.human_confirmation_required.join('；') }}</p>
                <p v-if="caseDetail.episode.disposition_boundary.note" class="dim">{{ caseDetail.episode.disposition_boundary.note }}</p>
              </template>
              <p v-else class="dim">—</p>
            </div>
          </div>
          <!-- 候选产物：诚实空态——定义池阶段无候选产物，产物池在 Run 执行后形成 -->
          <p class="dim">候选产物：定义池阶段无候选产物；Run 执行后的产物池评分见「执行与回放」组。</p>

          <!-- 确认入口：文案映射现有 decision 枚举（approved/rejected/second_review），不新增后台枚举 -->
          <div v-if="isExpert && !caseDetail.restricted && caseDetail.truth_status === 'synthetic_pending_expert'" class="cb-confirm">
            <h4 class="pba-h4">本案裁决（定义池确认）</h4>
            <div class="formrow">
              <select v-model="draftFor(caseDetail).decision">
                <option value="approved">{{ DECISION_ZH.approved }}（approved）</option>
                <option value="rejected">{{ DECISION_ZH.rejected }}（rejected）</option>
                <option value="second_review">{{ DECISION_ZH.second_review }}（second_review）</option>
              </select>
              <input v-model="draftFor(caseDetail).reason" placeholder="裁决理由（必填：正确性判断依据或资料缺口）" />
              <button class="pba-btn pba-btn-primary" :disabled="busy" @click="submitConfirm(caseDetail)">提交确认</button>
            </div>
            <p class="dim">裁决提交至定义池（盲审匿名）；≥2 个不同 reviewer approved 才流转为专家已确认。</p>
          </div>

          <details class="cb-raw">
            <summary>事实/工具快照（episode 全量·冻结快照 r{{ caseDetail.case_revision }}）</summary>
            <p class="dim">R15 口径说明：以下为案例提交时的原始冻结内容，其中的 truth_status 为提交时状态，不代表当前治理状态；当前状态以本页头部为准，两者不一致属正常流转（如提交时待确认、现已专家确认）。折叠仅为界面整洁，不构成访问隔离；受限案例可见性以后端 RBAC 为准。</p>
            <p v-if="caseDetail.episode?.truth_status && caseDetail.episode.truth_status !== caseDetail.truth_status" class="dim warn">口径差异：原始提交时状态“{{ CASE_STATUS_ZH[caseDetail.episode.truth_status] || caseDetail.episode.truth_status }}” → 当前状态“{{ CASE_STATUS_ZH[caseDetail.truth_status] || caseDetail.truth_status }}”（经定义池双人复核流转）。</p>
            <pre class="json">{{ JSON.stringify(caseDetail.episode, null, 2) }}</pre>
          </details>
        </div>
        <StateBox v-else state="empty" title="未选择 Case" detail="从上方选择一个 Case，以 Case 为中心查看任务、允许解域、必须/禁止与冻结快照，并给出裁决。" />

        <!-- 双池评审记录（盲审匿名） -->
        <details class="cb-reviews">
          <summary>专家双池评审记录（最近，盲审匿名）</summary>
          <div v-if="reviews.length" class="pba-table-wrap">
            <table class="tbl">
              <thead><tr><th>池</th><th>对象</th><th>决策</th><th>评审人</th></tr></thead>
              <tbody>
                <tr v-for="r in reviews" :key="r.id">
                  <td>{{ r.pool === 'definition_pool' ? '定义池' : '产物池' }}</td>
                  <td class="mono">{{ r.case_id || r.run_id || '—' }}</td>
                  <td>{{ r.decision }}</td>
                  <td>{{ r.reviewer }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <StateBox v-else-if="reviewsError" state="error" :detail="reviewsError" />
          <p v-else class="dim">暂无评审记录。定义池（案例设计/金标）与产物池（Run 评分）分离；裁决人不满足采集责任分离时被 403 拒绝。</p>
        </details>
      </section>

      <!-- 组3：执行与回放（Run 创建/清单/执行网格） -->
      <section v-if="tab === 'runs'" class="pba-card">
        <h3 class="pba-h3">执行与回放（Run 创建/执行/回放）</h3>
        <div class="formrow">
          <button class="pba-btn pba-btn-secondary" :disabled="!selectedCaseIds.length" @click="fillRunFromSelection">用勾选案例填充（{{ selectedCaseIds.length }}）</button>
          <input v-model="runCaseIds" placeholder="case_id 逗号分隔（可手填）" />
          <input v-model="runBaselines" placeholder="B1,B2" class="mini" />
          <button class="pba-btn pba-btn-primary" :disabled="busy" @click="createRun">创建 Run</button>
        </div>
        <StateBox v-if="runsError" state="error" :detail="runsError" />
        <div v-else-if="runs.length" class="pba-table-wrap">
          <table class="tbl">
            <thead><tr><th>Run</th><th>状态</th><th>发布</th><th>创建</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="r in runs" :key="r.id">
                <td class="mono">{{ r.id }}</td>
                <td>{{ r.status }}</td>
                <td>{{ r.publish_state || '—' }}</td>
                <td>{{ fmtDateTime(r.created_at) }}</td>
                <td class="ops">
                  <button class="pba-link" @click="viewRun(r.id)">详情</button>
                  <button class="pba-link" @click="viewQualificationAndGo(r.id)">资格</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <StateBox v-else state="empty" title="暂无 Run" detail="创建时冻结 case 快照与 (case×baseline×run_index) 计划网格；执行格与覆盖缺口在 Run 详情查看。" />
        <details v-if="runDetail" class="detail">
          <summary>Run 详情：{{ runDetail.id }}（{{ runDetail.status }}）——执行格与覆盖缺口</summary>
          <pre class="json">{{ JSON.stringify({ plan: runDetail.plan, qualification: runDetail.qualification }, null, 2)?.slice(0, 2400) }}</pre>
          <div v-if="runDetail.status && !['frozen', 'archived'].includes(runDetail.status)" class="formrow">
            <button class="pba-btn pba-btn-primary" :disabled="busy" @click="submitExecutionUnits(runDetail.id)">执行计划网格（服务端断言）</button>
          </div>
        </details>
        <p v-if="execUnitsResult" class="okmsg">执行结果：{{ execUnitsResult.units.map(u => `${u.unit_key.split('|')[1]}:${u.passed ? '通过' : '失败'}(${u.assertions_passed}/${u.assertions_total})`).join('；') }}</p>
      </section>

      <!-- 组4：效果试验（Pair 采集/资格/裁决） -->
      <section v-if="tab === 'pairs'" class="pba-card">
        <h3 class="pba-h3">效果试验（Pair 采集与独立裁决）</h3>
        <p class="dim warn">{{ pairsScopeNote }}</p>
        <StateBox v-if="runsError" state="error" title="运行清单加载失败" :detail="runsError" />
        <StateBox v-else-if="!runs.length" state="empty" title="尚无运行" detail="先在「执行与回放」组创建 Run；Pair 采集目标与裁决修订解析均需绑定 Run。" />
        <div class="formrow">
          <select v-model="pairTargetRunId" :disabled="!runs.length">
            <option value="" disabled>选择目标 Run</option>
            <option v-for="r in runs" :key="r.id" :value="r.id">{{ r.id }}（{{ r.status }}）</option>
          </select>
          <input v-model="pairMapping" placeholder="客户映射 ref" class="mini" />
          <input v-model="pairCutoff" placeholder="信息截止（如 2026-10-01）" class="mini" />
          <input v-model="pairB0Ref" placeholder="B0 产物 ref" class="mini" />
          <input v-model="pairB4Ref" placeholder="B4 产物 ref" class="mini" />
        </div>
        <div class="formrow">
          <select v-model="pairTaskSource">
            <option value="">任务来源（未指定）</option>
            <option value="manual_entry">手工录入</option>
            <option value="engine_task">引擎任务</option>
            <option value="other">其他</option>
          </select>
          <input v-model="pairTaskRef" placeholder="任务引用（可空）" class="mini" />
          <!-- R03/F08：计时模式——单套共用 / B0 与 B4 分别计时 -->
          <select v-model="timingMode" title="B0=人工原流程，B4=AI 辅助人工+复核；分别计时不可互相替代">
            <option value="single">计时：单套（两流程共用）</option>
            <option value="split">计时：B0/B4 分别计量</option>
          </select>
          <select v-model="timingSource" title="测量来源留痕；人工估算必须填说明">
            <option value="stopwatch">{{ TIMING_SOURCE_LABEL.stopwatch }}</option>
            <option value="external_import">{{ TIMING_SOURCE_LABEL.external_import }}</option>
            <option value="manual_estimate">{{ TIMING_SOURCE_LABEL.manual_estimate }}</option>
          </select>
          <input v-model="timingNote" placeholder="计时说明（manual_estimate 必填依据）" class="mini" />
          <button class="pba-btn pba-btn-primary" :disabled="busy" @click="collectPair">采集</button>
        </div>
        <!-- F08：计时五分项输入——split 模式渲染 B0/B4 两组 -->
        <div v-if="timingMode === 'single'" class="formrow">
          <input v-for="tf in TIMING_FIELDS" :key="tf[0]" v-model.number="pairTiming[tf[0]]" type="number" min="0" step="0.1" :placeholder="tf[1] + '（分钟）'" class="mini" />
        </div>
        <div v-else class="timing-split" data-testid="timing-by-baseline">
          <div class="ts-group">
            <b>B0（人工原流程）</b>
            <div class="formrow">
              <input v-for="tf in TIMING_FIELDS" :key="'b0-' + tf[0]" v-model.number="pairTimingB0[tf[0]]" type="number" min="0" step="0.1" :placeholder="'B0 ' + tf[1] + '（分钟）'" class="mini" />
            </div>
          </div>
          <div class="ts-group">
            <b>B4（AI 辅助人工+复核）</b>
            <div class="formrow">
              <input v-for="tf in TIMING_FIELDS" :key="'b4-' + tf[0]" v-model.number="pairTimingB4[tf[0]]" type="number" min="0" step="0.1" :placeholder="'B4 ' + tf[1] + '（分钟）'" class="mini" />
            </div>
          </div>
        </div>
        <p class="dim">计时五分项（分钟）全部填写才随 Pair 提交；任一留空即计时未采集（timing=null），不进入正式资格。任务来源与引用均空时 task_binding 为空 dict。</p>
        <p class="dim warn" v-if="timingMode === 'split'">B0/B4 分别计时：两套五分项都齐备才提交 timing_by_baseline；缺任一侧按未采集阻断正式资格（人工与 AI 流程不能互相替代测量）。</p>
        <h4 class="pba-h4">已采集 Pair</h4>
        <StateBox v-if="pairsError" state="error" :detail="pairsError" />
        <div v-else-if="pairs && pairs.length" class="pba-table-wrap">
          <table class="tbl">
            <thead><tr><th>Pair</th><th>目标 Run</th><th>采集人</th><th>最新修订</th><th>计时</th><th>创建时间</th></tr></thead>
            <tbody>
              <tr v-for="p in pairs" :key="p.pair_id">
                <td class="mono">{{ p.pair_id }}</td>
                <td class="mono">{{ p.target_run_id || '—' }}</td>
                <td>{{ p.collector }}</td>
                <td>r{{ p.latest_revision ?? '—' }}</td>
                <td>{{ p.timing_collected ? '已采集' : '未采集' }}</td>
                <td>{{ fmtDateTime(p.created_at) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <StateBox v-else state="empty" title="暂无 Pair" detail="采集对象与统计对象分离：报告门禁只统计目标 run 绑定的 Pair；真实独立 N 与缺项在资格查询呈现。" />
        <h4 class="pba-h4">Pair 资格（按已批准协议，min_N 先参与判定）</h4>
        <div class="formrow">
          <select v-model="qualPairId">
            <option value="" disabled>选择 Pair</option>
            <option v-for="p in pairs" :key="p.pair_id" :value="p.pair_id">{{ p.pair_id }}@r{{ p.latest_revision }}</option>
          </select>
          <select v-model="qualProtocol">
            <option value="" disabled>选择已批准协议</option>
            <option v-for="p in approvedProtocols" :key="p.protocol_id + '@r' + p.revision" :value="p.protocol_id + '@r' + p.revision">{{ p.protocol_id }}@r{{ p.revision }}</option>
          </select>
          <button class="pba-btn pba-btn-secondary" :disabled="busy || !qualPairId || !qualProtocol" @click="viewPairQualification">查询资格</button>
        </div>
        <p v-if="protocolsError" class="errmsg">{{ protocolsError }}</p>
        <p v-else-if="!approvedProtocols.length" class="dim">尚无已批准协议：资格判定需先在「协议」组创建并批准（min_N 不做默认回退）。</p>
        <div v-if="pairQual" class="detail">
          <p><b>{{ pairQual.pair_id }}@r{{ pairQual.revision }}</b> → {{ pairQual.qualification.status === 'qualified' ? '具备正式资格' : '未建立（not_established）' }}（min_N={{ pairQual.qualification.checked_min_n }}）</p>
          <ul v-if="pairQual.qualification.reasons?.length">
            <li v-for="r in pairQual.qualification.reasons" :key="r.code">【{{ r.severity }}】{{ reasonLabel(r.code) }}：{{ r.detail }}</li>
          </ul>
          <p v-else class="dim">无阻断理由。</p>
        </div>
        <h4 class="pba-h4">独立裁决（裁决人 ≠ 采集者）</h4>
        <div class="formrow">
          <select v-model="adjudicateTargetRunId" :disabled="!runs.length">
            <option value="" disabled>选择目标 Run</option>
            <option v-for="r in runs" :key="r.id" :value="r.id">{{ r.id }}</option>
          </select>
          <input v-model="adjudicatePairId" placeholder="pair_xxx" class="mini" />
          <select v-model="adjudicateDecision">
            <option value="yes">yes</option><option value="no">no</option><option value="disputed">disputed</option>
            <option value="arbitrated_yes">arbitrated_yes</option><option value="arbitrated_no">arbitrated_no</option>
          </select>
          <input v-model="adjudicateReason" placeholder="裁决理由（必填）" />
          <button class="pba-btn pba-btn-primary" :disabled="busy || !adjudicateTargetRunId || !adjudicatePairId || !adjudicateReason" @click="adjudicate">提交裁决</button>
        </div>
        <p class="dim">提交时按目标 Run 解析该 Pair 最新修订（pair_revision 取 latest_revision，不硬编码）；目标 Run 无该 Pair 或查询失败将拒绝提交并提示原因。</p>
      </section>

      <!-- 组5：协议（版本化，审批 append-only） -->
      <section v-if="tab === 'protocols'" class="pba-card">
        <h3 class="pba-h3">协议（版本化，审批 append-only）</h3>
        <div class="formrow">
          <input v-model="protoId" placeholder="protocol_id（如 proto-2026-001）" class="mini" />
          <input v-model="protoTrial" placeholder="trial_id" class="mini" />
          <input v-model.number="protoMinN" type="number" min="1" placeholder="min_N" class="mini" />
          <button class="pba-btn pba-btn-primary" :disabled="busy" @click="createProtocol">创建协议</button>
        </div>
        <StateBox v-if="protocolsError" state="error" :detail="protocolsError" />
        <div v-else-if="protocols.length" class="pba-table-wrap">
          <table class="tbl">
            <thead><tr><th>协议</th><th>修订</th><th>状态</th><th>事件</th></tr></thead>
            <tbody>
              <tr v-for="p in protocols" :key="`${p.protocol_id}@r${p.revision}`">
                <td class="mono">{{ p.protocol_id }}</td>
                <td>r{{ p.revision }}</td>
                <td>
                  <span class="pba-chip" :class="p.revoked ? 'pba-chip-muted' : p.approved ? 'pba-chip-stable' : 'pba-chip-gold'">
                    {{ p.revoked ? '已撤销' : (p.approved ? '已批准' : '待批准') }}
                  </span>
                </td>
                <td>{{ (p.events ?? []).map(e => e.type).join(', ') || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <StateBox v-else state="empty" title="暂无协议" detail="协议绑定 run/域/人群范围交集；AnalysisPolicyRef 固定绑定后新批准不抢占旧分析。" />
        <div class="formrow">
          <input v-model="protoActionId" placeholder="protocol_id" class="mini" />
          <input v-model.number="protoActionRev" type="number" min="1" placeholder="revision" class="mini" />
          <button class="pba-btn pba-btn-primary" :disabled="busy" @click="approveProtocol">批准</button>
          <button class="pba-btn pba-btn-danger" :disabled="busy" @click="revokeProtocol">撤销</button>
        </div>
      </section>

      <!-- 组6：发布资格（Run 资格按服务端结果呈现） -->
      <section v-if="tab === 'qualification'" class="pba-card">
        <h3 class="pba-h3">发布资格（按服务端结果呈现）</h3>
        <p class="dim">Run 资格按服务端整体/行级结果显示；unsupported/unknown/failed 不显示绿勾，业务效果未建立不因技术通过变绿。本组不做前端推断。</p>
        <StateBox v-if="runsError" state="error" :detail="runsError" />
        <StateBox v-else-if="!runs.length" state="empty" title="尚无运行" detail="先在「执行与回放」组创建 Run，再查询其发布资格。" />
        <div v-else class="pba-table-wrap">
          <table class="tbl">
            <thead><tr><th>Run</th><th>状态</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="r in runs" :key="r.id">
                <td class="mono">{{ r.id }}</td>
                <td>{{ r.status }}</td>
                <td class="ops">
                  <button class="pba-link" @click="viewQualification(r.id)">查询资格</button>
                  <button class="pba-link" @click="viewRun(r.id); tab = 'runs'">查看执行格</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="runDetail?.qualification" class="detail">
          <p><b>Run {{ runDetail.id }} 资格结果（服务端返回）：</b></p>
          <pre class="json">{{ JSON.stringify(runDetail.qualification, null, 2) }}</pre>
        </div>
        <StateBox v-else-if="runs.length" state="not_established" title="尚未查询任何 Run 资格" detail="点击上方「查询资格」获取服务端资格结果；结果整体/行级以服务端为准，前端不推断。" />
      </section>
    </template>
  </div>
</template>

<style scoped>
/* FEAT-20261023-24（REQ-0031@r2 / REQ-0037@r2）：品牌 Token 对齐，能力与语义不变 */
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.dim { color: var(--pba-muted); font-size: 12px; margin: 0; }
.warn { color: var(--pba-orange); }
.mono { font-family: var(--pba-font-mono); font-size: 12px; }
.biz-name b { display: block; }
.case-id-short { display: block; color: var(--pba-muted); font-size: 11px; }

/* 概况：当前计数主层 + 覆盖目标次层 */
.stats { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin-bottom: 12px; }
.stat {
  border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 14px;
  text-align: center; display: flex; flex-direction: column; gap: 4px; background: #FAFBF9; min-width: 0;
}
.stat b { font-size: 24px; color: var(--pba-ink); font-variant-numeric: tabular-nums; }
.stat span { font-size: 12px; color: var(--pba-muted); }
.target-bar {
  margin: 0 0 12px; padding: 8px 12px; border-radius: var(--pba-radius-sm);
  background: var(--pba-gold-soft); color: #8A6D2A; font-size: 12px;
}

/* 六组分组导航 */
.tabs { display: flex; gap: 8px; flex-wrap: wrap; }
.tabs button {
  padding: 8px 16px; border: 1px solid var(--pba-line); background: var(--pba-panel);
  border-radius: 10px; cursor: pointer; font-size: 13px; font-weight: 700; color: var(--pba-muted);
  transition: .18s ease;
}
.tabs button:hover { border-color: var(--pba-emerald); color: var(--pba-emerald); }
.tabs button.active { background: var(--pba-navy); color: #fff; border-color: var(--pba-navy); }

.okmsg { color: var(--pba-emerald); font-size: 13px; margin: 0; font-weight: 600; }
.errmsg { color: var(--pba-red); font-size: 13px; margin: 0; font-weight: 600; }

/* 表单行 */
.formrow { display: flex; gap: 8px; margin: 10px 0; flex-wrap: wrap; align-items: center; }
.formrow input, .formrow select {
  padding: 7px 9px; border: 1px solid var(--pba-line); border-radius: 7px; font-size: 13px;
  background: var(--pba-panel); color: var(--pba-ink);
}
.formrow input { flex: 1; min-width: 120px; }
.formrow input.mini { flex: 0 1 150px; }

/* 表格 */
.tbl { width: 100%; border-collapse: collapse; font-size: 13px; }
.tbl th, .tbl td { text-align: left; padding: 7px 10px; border-bottom: 1px solid var(--pba-line); }
.tbl th { color: var(--pba-muted); font-weight: 700; font-size: 12px; background: #FAFBF9; }
.tbl tr:hover td { background: #F8FAF7; }
td.obj { max-width: 240px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ops { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.ops select, .ops input.mini { padding: 4px 7px; border: 1px solid var(--pba-line); border-radius: 6px; font-size: 12px; }

/* 我的待评横幅 */
.mypending {
  display: flex; align-items: center; gap: 12px; flex-wrap: wrap;
  background: var(--pba-gold-soft); border: 1px solid #E8D8A0; border-radius: var(--pba-radius-sm);
  padding: 10px 14px; margin-bottom: 10px; font-size: 13px; color: var(--pba-ink);
}
.mypending b { font-size: 16px; color: #8A6D2A; }
.pba-btn-sm { height: 30px; padding: 0 12px; font-size: 12px; }

/* 专家工作台：Case 为中心 */
.case-bench { margin-top: 10px; display: flex; flex-direction: column; gap: 12px; }
.cb-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.cb-title { font-family: var(--pba-font-mono); font-size: 16px; color: var(--pba-ink); }
.cb-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.cb-block {
  border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm);
  padding: 12px 14px; background: #FAFBF9; min-width: 0;
}
.cb-block p { margin: 2px 0; font-size: 13px; color: var(--pba-ink); line-height: 1.6; }
.cb-block ul { margin: 4px 0; padding-left: 18px; }
.cb-block li { font-size: 13px; color: var(--pba-ink); }
.cb-confirm {
  border: 1px solid #E8D8A0; border-radius: var(--pba-radius-sm); background: var(--pba-gold-soft);
  padding: 12px 14px;
}
.cb-raw, .cb-reviews { border-top: 1px dashed var(--pba-line); padding-top: 10px; }
.cb-raw summary, .cb-reviews summary { cursor: pointer; font-size: 13px; font-weight: 700; color: var(--pba-emerald); }

/* FEAT-20261024-28：专家可判断材料区块 */
.cb-materials { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.cb-sub { border: 1px dashed #C7D6CF; border-radius: var(--pba-radius-sm); padding: 8px 10px; margin-top: 6px; background: #FBFCFA; }
.cb-sub summary { cursor: pointer; font-size: 12px; font-weight: 700; color: var(--pba-emerald); font-family: var(--pba-font-mono); }
.cand-sample { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 8px 10px; margin-top: 6px; }
.cand-sample.cand-correct { border-color: #9CC5A1; background: #F2F8F3; }
.cand-sample.cand-wrong { border-color: #D8A79A; background: #FBF3F0; }
.cand-sample p { margin: 2px 0; font-size: 12px; color: var(--pba-ink); line-height: 1.5; }

/* 详情折叠 */
.detail { margin-top: 10px; border: 1px dashed #C7D6CF; border-radius: var(--pba-radius-sm); padding: 10px 12px; }
.detail summary { cursor: pointer; font-size: 13px; color: var(--pba-ink); font-weight: 700; }
.detail p { margin: 4px 0; font-size: 13px; color: var(--pba-ink); }
.detail ul { margin: 4px 0 8px; padding-left: 20px; }
.detail li { font-size: 13px; color: var(--pba-ink); }
.json {
  font-size: 11px; color: var(--pba-muted); max-height: 260px; overflow: auto; white-space: pre-wrap;
  background: #F4F6F2; border: 1px solid var(--pba-line); border-radius: 8px; padding: 8px;
  font-family: var(--pba-font-mono);
}

/* B0/B4 分别计时 */
.timing-split { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin: 6px 0; }
.ts-group { border: 1px dashed #C7D6CF; border-radius: var(--pba-radius-sm); padding: 10px 12px; min-width: 0; background: #FBFCFA; }
.ts-group b { font-size: 12px; color: var(--pba-ink); display: block; margin-bottom: 4px; }
.ts-group .formrow { margin: 0; }

@media (max-width: 1000px) { .stats { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 900px) { .timing-split, .cb-grid, .cb-materials { grid-template-columns: 1fr; } }
</style>
