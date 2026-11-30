import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api, subscribeCaseEvents, getWorkspace } from '@/api'

/** 当前登录账号（部署身份）：代码不硬编码人名，未登录/请求失败时用角色ID */
export function useOperator(fallback = 'RM-001') {
  const operator = ref(fallback)
  api.get('/api/auth/me').then((me) => {
    if (me && me.username) operator.value = me.username
  }).catch(() => {})
  return operator
}

/** G03 九段结构 → 视图扁平兼容层（保留 snapshot/versions/recentEvents 原始引用） */
export function normalizeState(raw) {
  if (!raw || !raw.snapshot) return raw
  const snap = raw.snapshot
  const s = { ...raw }
  s.case = { ...snap.case, timeline: raw.recentEvents }
  s.risk = snap.risk
  s.evidence = snap.evidence.items
  s.hypotheses = snap.risk.hypotheses
  s.anomalies = snap.anomalies.items
  s.findings = snap.findings.items
  s.decisions = snap.decisions.items
  s.conditions = snap.approvalConditions.items
  s.investigationPlans = snap.investigationPlans.items
  s.investigationCycles = snap.investigationCycles.items
  s.pendingInboxCount = snap.case.pendingInboxCount
  s.activeTask = snap.case.activeTask
  return s
}

/** 案件九段状态加载 + 案件事件总线自动刷新
 *
 * R18/B6 请求代际守卫：workspace + caseId + 自增代数共同构成视图数据
 * 身份。每次 load 前登记当前身份，响应返回时身份已变（切空间/切案/
 * caseId 清空）则丢弃，晚到响应不可回写当前视图。
 */
export function useCaseState(caseId) {
  const state = ref(null)
  const loading = ref(false)
  let unsub = null
  let timer = null
  let generation = 0

  function currentKey() {
    return `${getWorkspace()}::${caseId.value || ''}`
  }

  async function load() {
    // R17/B6：caseId 为空（空演示空间/切换中）→ 清空状态显示空态，
    // 不保留上一空间的缓存快照
    if (!caseId.value) {
      generation += 1 // 使在途旧请求全部失效
      state.value = null
      return
    }
    const gen = ++generation
    const key = currentKey()
    loading.value = true
    try {
      const data = await api.get(`/api/cases/${caseId.value}/state`)
      if (gen !== generation || key !== currentKey()) return // 过期响应丢弃
      state.value = normalizeState(data)
    } catch (e) {
      if (gen !== generation || key !== currentKey()) return
      state.value = null
    } finally {
      if (gen === generation) loading.value = false
    }
  }

  function bind() {
    if (unsub) unsub()
    if (!caseId.value) return
    unsub = subscribeCaseEvents(caseId.value, (msg) => {
      if (msg.topic && msg.topic !== 'heartbeat') load()
    })
  }

  watch(caseId, () => {
    load()
    bind()
  })

  onMounted(() => {
    load()
    bind()
    timer = setInterval(load, 15000)
  })
  onBeforeUnmount(() => {
    if (unsub) unsub()
    clearInterval(timer)
  })

  return { state, loading, reload: load }
}

export function riskText(level) {
  return { high: '高风险', medium: '中风险', low: '低风险', unknown: '未评估' }[level] || level
}
export function riskTagType(level) {
  return { high: 'danger', medium: 'warning', low: 'success' }[level] || 'info'
}
export function stageText(stage) {
  return {
    intake: '受理',
    investigating: '调查中',
    awaiting_materials: '待补充材料',
    approved: '已批复',
    rejected: '已拒贷',
    post_loan: '贷后',
    watchlist: '关注名单',
    closed: '已关闭',
  }[stage] || stage
}
export function fmtAmount(v) {
  if (v == null) return '—'
  if (v >= 10000) return `${(v / 10000).toFixed(v % 10000 ? 1 : 0)} 万元`
  return `${v} 元`
}

/** G11/R3：工具名中文化（周期轨迹/聊天气泡/证据表共用同一映射） */
export function toolText(t) {
  return {
    financial_analysis: '财务分析', account_flow: '流水核查', supply_chain_mapping: '供应链映射',
    supply_chain: '供应链映射', cashflow_analysis: '现金流分析', collateral_check: '担保核查',
    repayment_capacity: '偿债能力评估', related_party: '关联方核查', related_party_transfer: '关联方转账',
    contract_read: '合同要素读取', litigation_check: '涉诉核查', policy_check: '政策检查',
    list_cases: '案件列表', memory_save: '记忆保存', memory_recall: '记忆召回',
    run_skill_script: '技能脚本执行',
    credit_report: '征信查询', court_records: '涉诉查询', industry_news: '行业舆情',
    tax_records: '税务核验', field_visit_records: '实地走访', cross_case_grep: '跨案检索',
    query_case_brief: '案件摘要', search_evidence: '证据检索',
    submit_anomaly: '提交异常', submit_hypothesis: '提交假设', record_finding: '记录发现',
  }[t] || '业务工具'
}

/** 任务类型中文化（顶栏/驾驶舱/调查页共用） */
export function taskKindText(k) {
  return {
    initial: '初始调查', targeted: '定向核实', incremental: '增量调查', chat: '问答',
  }[k] || '调查任务'
}

/** 外部事件类型中文化 */
export function eventTypeText(t) {
  return {
    lawsuit: '重大诉讼', transaction_anomaly: '交易异常',
    financial_report_update: '财报更新', guarantor_downgrade: '担保人评级下调',
    environmental_penalty: '环保处罚',
  }[t] || '外部事件'
}

/** 七因子中文化（因子键兜底） */
export function factorText(key) {
  return {
    repayment_capacity: '偿债能力', cashflow: '经营现金流',
    collateral_coverage: '担保覆盖', related_party_contagion: '关联方传染',
    litigation: '司法涉诉', policy_compliance: '政策合规', data_quality: '数据质量',
  }[key] || '风险因子'
}

/** 候选对象类型中文化 */
export function candidateKindText(k) {
  return {
    anomaly: '异常', hypothesis: '假设', finding: '发现',
    hypothesis_verdict: '核验结论', verdict_support: '支持证据',
    verdict_opposing: '反证证据', submit_hypothesis: '假设提交',
    factor_assessment: '风险因子评估',
  }[k] || '候选对象'
}

/** 候选拒绝/审计原因码中文化 */
export function rejectReasonText(r) {
  return {
    level_mismatch: '风险等级与依据分值不一致',
    invalid_format: '提交格式不合法',
    no_valid_evidence_refs: '未引用有效证据',
    declared_growth_basis_missing: '申报增速缺少口径依据',
    ref_existing: '引用既有证据',
    new_independent_with_background_ref: '新证据仅含背景引用',
    factor_key_unknown: '因子不在七因子范围内',
    factor_merge_no_accept: '因子合并不予受理',
    invalid_evidence_refs: '证据引用无效',
    amount_scale_mismatch: '金额量级不一致',
    amount_unverified: '金额未核验（格式/口径无法绑定）',
    amount_gate_error: '金额校验异常',
  }[r] || '未通过确定性校验'
}

/** 审计事件类型中文化（审计记录页事件列） */
export function auditEventText(t) {
  return {
    'case.created': '案件建档', 'case.stage_changed': '阶段变更', 'case.event': '案件事件',
    'task.created': '任务创建', 'task.started': '任务开始', 'task.completed': '任务完成',
    'task.failed': '任务失败', 'task.paused': '任务暂停', 'task.resumed': '任务恢复',
    'task.cancelled': '任务取消', 'task.interrupted': '任务中断',
    'evidence.added': '新增证据', 'evidence.status_changed': '证据状态变更',
    'anomaly.found': '发现异常', 'hypothesis.raised': '提出假设',
    'hypothesis.updated': '更新假设', 'hypothesis.inconclusive': '假设暂无结论',
    'plan.saved': '保存调查计划', 'tool.trace': '工具调用', 'finding.recorded': '记录发现',
    'version.landed': '风险版本落版', 'candidate.rejected': '候选未受理',
    'candidate.dedup': '候选去重', 'candidate.dedup_skip': '候选重复跳过',
    'cycle.no_objects': '周期无新增对象',
    'event.received': '接收外部事件', 'event.suppressed': '事件抑制',
    'event.dismissed': '事件仅留痕', 'inbox.verified': '事件人工确认',
    'disposition.suggested': '生成处置建议',
    'policy.checked': '政策检查', 'policy.replayed': '政策模拟重放',
    'policy.published': '政策包发布', 'policy.exception_granted': '政策例外登记',
    'decision.made': '人工审批决定', 'decision.corrected': '决定更正',
    'condition.waived': '审批条件豁免',
    'contract.revised': '合同修订', 'contract.checked': '合同一致性检查',
    'disbursement.blocked': '放款阻断', 'disbursement.executed': '放款执行',
    'postloan.plan_created': '贷后监测计划创建',
    'playbook.distilled': 'Playbook 沉淀', 'playbook.applied': 'Playbook 采用',
    'playbook.experience_noted': 'Playbook 经验记录',
    'report.generated': '审查报告生成', 'report.declared_growth_mismatch': '申报增速口径异常',
    'recheck.started': '历史重查发起',
    'memory.mirrored': '记忆镜像', 'memory.rebuilt': '记忆重建',
    'memory.amount_mismatch': '记忆金额口径异常',
    'memory.declared_growth_mismatch': '记忆增速口径异常',
    'dashboard.disposition_updated': '驾驶舱处置登记',
    'graph.contagion_scanned': '关联传染扫描', 'contagion.scanned': '关联传染扫描',
    'portfolio.scanned': '组合扫描', 'portfolio.industry_scanned': '行业组合扫描',
    'seed.reset': '演示场景装载', 'seed.case_reset': '案件重置',
  }[t] || '系统操作'
}

/** 政策事实字段中文化（DSL fact → 业务字段） */
export function policyFactText(fact) {
  return {
    'policyFacts.blacklist': '失信黑名单标志',
    'policyFacts.industryCategory': '行业大类',
    'policyFacts.environmentalCompliance': '环评结论',
    'policyFacts.taxStatus': '纳税状态',
    'policyFacts.socialSecurityArrears': '社保欠缴情况',
    'policyFacts.fixedAssetCollateral': '固定资产抵押物',
  }[fact] || '政策事实'
}

/** 政策 DSL 运算符中文化 */
export function policyOpText(op) {
  return {
    equals: '等于', in: '属于', not_empty: '已提供', prefix: '以…开头',
  }[op] || '满足条件'
}

/** 通用取值中文化（null/布尔/空串/对象不直接暴露机器值） */
export function valueText(v) {
  if (v === null || v === undefined || v === '') return '未获取'
  if (v === true) return '是'
  if (v === false) return '否'
  if (Array.isArray(v)) {
    if (!v.length) return '未返回记录'
    if (v.some((x) => x && typeof x === 'object')) {
      const brief = v.slice(0, 2).map(objectBrief).filter(Boolean)
      return brief.length ? `${brief.join('；')}${v.length > 2 ? ` 等 ${v.length} 项` : ''}` : '未返回可读字段'
    }
    return v.map(valueText).join(' / ')
  }
  if (typeof v === 'object') return objectBrief(v)
  return String(v)
}

/** 对象 → 「字段 值」短摘要（不显示“结构化信息 N 项”这类空壳） */
function objectBrief(v) {
  if (!v || typeof v !== 'object') return ''
  const entries = Object.entries(v).filter(([k]) => !TECH_ONLY_KEYS.has(k))
  if (!entries.length) return ''
  return entries.slice(0, 3)
    .map(([k, val]) => `${fieldLabel(k)} ${scalarBrief(val)}`)
    .join('，')
}

const TECH_ONLY_KEYS = new Set([
  'evidenceId', 'evidenceDeduped', 'hash', 'fieldGlossary', 'metrics',
  'computability', 'definition', 'usage', 'reason',
])

function scalarBrief(v) {
  if (v === null || v === undefined || v === '') return '未获取'
  if (typeof v === 'boolean') return v ? '是' : '否'
  if (typeof v === 'object') return objectBrief(v) || '未获取'
  if (typeof v === 'number' && Number.isFinite(v)) return String(v)
  return String(v)
}

/** 监管处罚：对象按日期/机构/原因/金额/状态展开，字符串原样（R57/A2） */
function penaltyBrief(p) {
  if (p === null || p === undefined || p === '') return '未获取'
  if (typeof p !== 'object') return String(p)
  const head = [p.date || p.penaltyDate || '', p.authority || '', p.reason || '']
    .filter(Boolean).join(' ')
  const tail = [
    p.amount != null ? amountText(p.amount) : '',
    p.status || '',
  ].filter(Boolean).join('，')
  if (head) return tail ? `${head}（${tail}）` : head
  return tail || '未获取处罚详情'
}

/** 金额（元）→ 万元 / 亿元；非数值原样返回 */
export function amountText(v) {
  if (v === null || v === undefined || v === '') return '未获取'
  const n = Number(v)
  if (!Number.isFinite(n)) return String(v)
  const fmt = (x, digits) => x.toLocaleString('zh-CN', { maximumFractionDigits: digits })
  const abs = Math.abs(n)
  if (abs >= 1e8) return `${fmt(n / 1e8, 2)} 亿元`
  if (abs >= 1e4) return `${fmt(n / 1e4, 1)} 万元`
  return `${fmt(n, 0)} 元`
}

/** 比率（0.132）→ 百分比文本 */
export function percentText(v, digits = 2) {
  if (v === null || v === undefined || v === '') return '未获取'
  const n = Number(v)
  if (!Number.isFinite(n)) return String(v)
  return `${(n * 100).toLocaleString('zh-CN', { maximumFractionDigits: digits })}%`
}


/** 任务执行步骤中文化（后端步骤含工具英文名时转中文） */
export function stepText(s) {
  if (!s) return ''
  return mdToPlain(bizRaw(String(s).replace(/调用工具\s+([A-Za-z_][A-Za-z0-9_]*)/g,
    (_, name) => `调用工具 ${toolText(name)}`)))
}

/** 摘要类短文本：去掉 Markdown 标记并把英文风险等级转中文 */
export function plainText(s) {
  return String(s ?? '')
    .replace(/^\s*(?:[-*+]|\d+[.)、])\s+/, '')
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/__(.+?)__/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/^#{1,6}\s+/gm, '')
    .replace(/\s+/g, ' ')
    .trim()
    .replace(/\b(high|medium|low|unknown)\b/g, (m) => riskText(m))
}

/** Markdown 标记降级为纯文本（用于表格单元/单行摘要等非 Markdown 渲染位置）
 *
 * R56-UI-READABILITY：模型正文含 **粗体**、### 标题、列表与表格语法时，
 * 单行位置只保留文字本身，避免把原始标记直接显示给业务人员。
 */
export function mdToPlain(s) {
  return String(s ?? '')
    .replace(/^\s*```[\s\S]*?```\s*$/gm, '（技术内容见技术详情）')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/(^|[\s（(])__(.+?)__(?=[\s）)，。；:]|$)/g, '$1$2')
    .replace(/~~(.+?)~~/g, '$1')
    .replace(/^#{1,6}\s+/gm, '')
    .replace(/^\s*>\s?/gm, '')
    .replace(/^\s*[-*+]\s+/gm, '')
    .replace(/^\s*\d+[.)、]\s+/gm, '')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/^\s*\|(.*)\|\s*$/gm, (m, inner) => inner.replace(/\|/g, ' · ').replace(/-{2,}/g, '').trim())
    .replace(/[ \t]{2,}/g, ' ')
    .trim()
}

/** 业务枚举中文化（同一段文案里拼接的机器码） */
const ENUM_TEXT = {
  approve: '通过', conditional_approve: '有条件通过', reject: '拒绝',
  high: '高风险', medium: '中风险', low: '低风险', unknown: '未评估',
  verified: '已证实', falsified: '已证伪', inconclusive: '暂无结论',
  investigating: '调查中', awaiting_materials: '待补充材料', approved: '已批复',
  post_loan: '贷后', watchlist: '关注名单', intake: '受理', rejected: '已拒贷',
  matched: '一致', mismatch: '不一致', waived: '已豁免', missing: '合同缺失',
  hit: '命中', pass: '通过', fail: '不通过', skip: '不适用', manual_review: '转人工',
  active: '有效', superseded: '已覆盖', invalidated: '已作废',
  suppressed: '已抑制', quick: '快捷操作', dedupeKey: '去重键',
}
const ENUM_RE = /\b(conditional_approve|approve|reject|high|medium|low|unknown|verified|falsified|inconclusive|investigating|awaiting_materials|approved|post_loan|watchlist|intake|rejected|matched|mismatch|waived|missing|hit|pass|fail|skip|manual_review|superseded|invalidated|suppressed|quick|dedupeKey)\b/g
export function enumText(s) {
  return String(s ?? '').replace(ENUM_RE, (m) => ENUM_TEXT[m] || m)
}

/** 业务数据字段中文名（工具输出中的英文键） */
const DATA_KEY_TEXT = {
  cash_balance: '现金余额', cash_balance_end: '期末现金余额',
  operating_cash_flow: '经营现金流', ocf_2025: '2025年经营现金流', ocf_trend: '经营现金流趋势',
  net_profit: '净利润', total_assets: '总资产', total_liabilities: '总负债',
  covenant_breaches: '合同违约事项', relatedPartyRatio: '关联方交易占比',
  revenue_2023: '2023年营业收入', revenue_2024: '2024年营业收入', revenue_2025: '2025年营业收入',
  revenue_yoy_2025: '2025年营收同比', revenue_growth_total_3y: '三年累计增长',
  revenue_cagr_3y: '三年复合增速', debt_ratio: '资产负债率',
  core_team_ratio: '核心团队占比', ebitda: 'EBITDA', interest_coverage: '利息保障倍数',
  short_term_debt: '短期债务', cash_to_short_debt: '现金短债比',
  next_payment_due: '下次还款日', next_payment_amount: '下次还款金额',
  related_transactions: '关联交易', guarantees_out: '对外担保',
  mutual_guarantee_circle: '互保圈', top_suppliers: '主要供应商',
  top_customers: '主要客户', collaterals: '抵押物', note: '备注',
  key_clauses: '关键条款', total_clauses: '条款总数', truncated: '是否截断',
  partial: '是否部分', coverage: '覆盖率', tax_cross_check: '税务交叉核对',
  evidenceId: '证据编号', declaredRevenueGrowth: '申报收入增速',
  ar_turnover_days: '应收周转天数', ar_turnover_prev: '上年应收周转天数',
  inventory_turnover_days: '存货周转天数', inventory_turnover_prev: '上年存货周转天数',
  gross_margin: '毛利率', gross_margin_prev: '上年毛利率',
  vat_declared_2025: '增值税申报税额', vat_declared_prev: '上年增值税申报税额',
  declared_revenue_2025: '申报口径收入', book_revenue_2025: '账面营业收入',
  gap_ratio: '申报与账面差异率', period: '数据期间', monthCount: '覆盖月数',
  inflow_total: '流入合计', outflow_total: '流出合计',
  related_party_transfer: '关联方往来金额', top_counterparty_share: '最大对手方占比',
  rapid_round_trips: '快进快出记录', flags: '风险标记',
  rating: '外部评级', overdue_24m: '24个月内逾期次数', overdue_max_days: '最长逾期天数',
  query_count_3m: '近3个月查询次数', contract_no: '合同编号',
  industry_policy: '行业政策', regulatory_penalties: '监管处罚', green_finance: '绿色金融要求',
  compliance_flags: '合规提示', appraised_value: '评估值', lien_status: '他项权证状态',
  duplicate_lien: '重复抵押', counterparty: '对手方', amount: '金额', nature: '交易性质',
  caseNo: '案号', role: '诉讼角色', status: '状态', filingDate: '立案日期',
  summary: '摘要', eventType: '事件类型', detail: '事件详情', creditLine: '授信额度',
  growth_quality: '收入增长质量', debt_structure: '债务结构',
}
export function fieldLabel(k) {
  return DATA_KEY_TEXT[k] || k
}
const TOOL_CODE_RE = /\b(financial_analysis|account_flow|supply_chain_mapping|supply_chain|cashflow_analysis|collateral_check|repayment_capacity|related_party|related_party_transfer|contract_read|litigation_check|policy_check|list_cases|memory_save|memory_recall|run_skill_script|credit_report|court_records|industry_news|tax_records|field_visit_records|cross_case_grep|query_case_brief|search_evidence|submit_anomaly|submit_hypothesis|record_finding)\b/g
const FACTOR_CODE_RE = /\b(repayment_capacity|related_party_contagion|collateral_coverage|policy_compliance|data_quality)\b/g
// 仅替换明确的机器码键名；status/summary/note 等普通英文词不参与行内替换
const INLINE_KEY_TEXT = { ...DATA_KEY_TEXT }
delete INLINE_KEY_TEXT.status
delete INLINE_KEY_TEXT.summary
delete INLINE_KEY_TEXT.note
delete INLINE_KEY_TEXT.amount
delete INLINE_KEY_TEXT.detail
delete INLINE_KEY_TEXT.role
delete INLINE_KEY_TEXT.period
delete INLINE_KEY_TEXT.coverage
const DATA_KEY_RE = new RegExp(`\\b(${Object.keys(INLINE_KEY_TEXT).join('|')})\\b`, 'g')

/** 业务文本中文化（保留 Markdown 结构）：工具码/因子键/数据键/枚举转中文 */
export function bizRaw(s) {
  let out = String(s ?? '')
  // R56-UI-SEMANTICS/B1：空列表只说明“未返回”，完整性未知时不得写成
  // “无违约/已确认无违约”；保留原始未知限定（未评估/未查询等）。
  out = out.replace(/\bcovenant_breaches=\[\]/g,
    '合同违约事项：未返回违约事项（是否完整尚未确认）')
  out = out.replace(/\{\s*"error"\s*:\s*"no tax records"\s*\}/g, '（税务系统无记录）')
  out = out.replace(/\bisNew=false\b/g, '非新事件')
  out = out.replace(/\bisNew=true\b/g, '新事件')
  out = out.replace(/\bvat_declared_([a-z_]+)/g, (_, k) => `增值税申报_${k}`)
  out = out.replace(/\.computable\b/g, '.是否可计算')
  out = out.replace(TOOL_CODE_RE, (m) => toolText(m))
  out = out.replace(FACTOR_CODE_RE, (m) => factorText(m))
  out = out.replace(DATA_KEY_RE, (m) => DATA_KEY_TEXT[m])
  return enumText(out)
}

/** 业务文本中文化（单行/表格位置）：代码转中文并去掉 Markdown 标记 */
export function bizText(s) {
  return mdToPlain(bizRaw(s))
}

/** 证据类型中文化（页面与审计共用；未知类型给中性名称） */
export function evidenceTypeText(t) {
  return {
    financial: '财报分析', account_flow: '账户流水', court: '司法记录',
    news: '行业舆情', credit_report: '征信报告', tax: '税务数据',
    field_visit: '实地走访', material: '信贷材料', cross_case: '跨案线索',
    repayment: '偿债能力', related_party: '关联方', collateral: '担保物',
    policy: '政策合规', contract: '合同要素', external: '外部事件',
    supply_chain: '供应链', '': '业务证据',
  }[t] || '其他证据'
}

/** 贷后处置类型中文化 */
export function dispositionTypeText(t) {
  return {
    monitor: '监测', alert: '预警', disposition: '处置', field_visit: '走访',
    report: '报告', disposition_suggestion: '处置建议',
  }[t] || '其他处置'
}

function parseJsonValue(v) {
  if (typeof v !== 'string') return v
  const s = v.trim()
  if (!/^[\[{]/.test(s)) return null
  try { return JSON.parse(s) } catch { return null }
}

const TREND_TEXT = { down: '下降', up: '上升', flat: '基本持平' }

/** R56-UI-READABILITY/A2：结构化证据 → 业务字段（缺失如实显示“未获取”） */
export function evidenceFacts(content, type, dataPeriod = '') {
  const data = parseJsonValue(content)
  if (data === null || typeof data !== 'object') return []
  const facts = []
  const add = (label, value) => facts.push({
    label,
    value: (value === null || value === undefined || value === '') ? '未获取' : String(value),
  })

  if (type === 'court') {
    const rows = Array.isArray(data) ? data : (data.records || [])
    if (!rows.length) {
      add('核查结果', (data && data.note)
        || '未检索到涉诉记录（核查已执行；是否完整尚未确认）')
      return facts
    }
    rows.forEach((r, i) => {
      add(`诉讼 ${i + 1}`, [
        `案号 ${r.caseNo || '未获取'}`,
        `角色 ${r.role || '未获取'}`,
        `标的 ${amountText(r.amount)}`,
        `状态 ${r.status || '未获取'}`,
        r.filingDate ? `立案 ${r.filingDate}` : '',
        r.summary || '',
      ].filter(Boolean).join(' · '))
    })
    return facts
  }

  if (type === 'financial') {
    if (dataPeriod) add('数据期间', dataPeriod)
    const revKeys = ['revenue_2023', 'revenue_2024', 'revenue_2025'].filter((k) => data[k] != null)
    if (revKeys.length) {
      add('营业收入', revKeys.map((k) => `${k.slice(-4)} 年 ${amountText(data[k])}`).join(' → '))
    }
    if (data.revenue_yoy_2025 != null) add('2025 年营收同比', percentText(data.revenue_yoy_2025))
    if (data.revenue_growth_total_3y != null) add('三年累计增长', percentText(data.revenue_growth_total_3y))
    if (data.revenue_cagr_3y != null) add('三年复合增速', percentText(data.revenue_cagr_3y))
    if (data.ocf_2025 != null) {
      add('2025 年经营现金流',
        `${amountText(data.ocf_2025)}${data.ocf_trend ? `（趋势${TREND_TEXT[data.ocf_trend] || data.ocf_trend}）` : ''}`)
    }
    if (data.ar_turnover_days != null) {
      add('应收周转', `${data.ar_turnover_days} 天${data.ar_turnover_prev != null ? `（上年 ${data.ar_turnover_prev} 天）` : ''}`)
    }
    if (data.inventory_turnover_days != null) {
      add('存货周转', `${data.inventory_turnover_days} 天${data.inventory_turnover_prev != null ? `（上年 ${data.inventory_turnover_prev} 天）` : ''}`)
    }
    if (data.debt_ratio != null) add('资产负债率', percentText(data.debt_ratio))
    if (data.gross_margin != null) {
      add('毛利率', `${percentText(data.gross_margin)}${data.gross_margin_prev != null ? `（上年 ${percentText(data.gross_margin_prev)}）` : ''}`)
    }
    return facts
  }

  if (type === 'tax') {
    add('数据期间', dataPeriod || '2025 年度')
    if (data.declared_revenue_2025 != null) add('申报口径收入', amountText(data.declared_revenue_2025))
    if (data.book_revenue_2025 != null) add('账面营业收入', amountText(data.book_revenue_2025))
    const gap = data.metrics?.declaredVsBookGap
    const gapAmount = gap?.amount
      ?? (data.book_revenue_2025 != null && data.declared_revenue_2025 != null
        ? data.book_revenue_2025 - data.declared_revenue_2025 : null)
    if (gapAmount != null) add('本期差额', amountText(gapAmount))
    if (data.gap_ratio != null || gap?.ratio != null) {
      add('差异率', percentText(data.gap_ratio ?? gap.ratio))
    }
    const growth = data.metrics?.declaredRevenueGrowth
    if (growth) {
      add('申报收入增速', growth.computable
        ? percentText(growth.value)
        : `无法计算（${growth.reason || '缺少上期同口径申报收入'}）`)
    } else {
      add('申报收入增速', '无法计算（未返回上期同口径申报收入）')
    }
    const vat = data.metrics?.vatNamedFieldChange
    if (vat && vat.computable) {
      add('增值税字段变动', `${percentText(vat.value)}（增值税字段口径，不是销售收入增速）`)
    }
    if (data.vat_declared_2025 != null) add('增值税申报税额', amountText(data.vat_declared_2025))
    if (data.vat_declared_prev != null) add('上年增值税申报税额', amountText(data.vat_declared_prev))
    return facts
  }

  if (type === 'account_flow') {
    add('数据期间', data.period
      ? `${data.period}${data.monthCount ? `（${data.monthCount} 个月）` : ''}` : (dataPeriod || '未获取'))
    const inflow = data.inflow_total
    const outflow = data.outflow_total
    if (inflow != null || outflow != null) {
      const net = (inflow != null && outflow != null) ? inflow - outflow : null
      add('流入 / 流出', [
        `流入 ${amountText(inflow)}`,
        `流出 ${amountText(outflow)}`,
        net == null ? '' : `净${net < 0 ? '流出' : '流入'} ${amountText(Math.abs(net))}`,
      ].filter(Boolean).join(' · '))
    }
    if (data.related_party_transfer != null) {
      const ratio = data.relatedPartyRatio != null ? `（占流入 ${percentText(data.relatedPartyRatio)}）` : ''
      add('关联方往来', `${amountText(data.related_party_transfer)}${ratio}`)
    }
    if (data.top_counterparty_share != null) add('最大单一对手方占比', percentText(data.top_counterparty_share))
    if (data.cash_balance_end != null) add('期末现金余额', amountText(data.cash_balance_end))
    const trips = data.rapid_round_trips || []
    if (trips.length) {
      add('快进快出', `${trips.length} 笔：` + trips.slice(0, 2).map((t) =>
        `${t.month || '—'} 转入 ${amountText(t.inflow)}、${t.outflow_within_days ?? '—'} 日内转出 ${amountText(t.outflow)}`).join('；'))
    }
    const flags = data.flags || []
    if (flags.length) add('风险标记', flags.slice(0, 2).join('；'))
    return facts
  }

  if (type === 'repayment') {
    if (data.ebitda != null) add('EBITDA', amountText(data.ebitda))
    if (data.interest_coverage != null) add('利息保障倍数', `${data.interest_coverage} 倍`)
    if (data.short_term_debt != null) add('短期债务', amountText(data.short_term_debt))
    if (data.cash_balance != null) add('现金余额', amountText(data.cash_balance))
    if (data.cash_to_short_debt != null) add('现金短债比', Number(data.cash_to_short_debt).toFixed(3))
    if (data.next_payment_due) {
      add('下一期还款', `${data.next_payment_due}${data.next_payment_amount != null ? ` · ${amountText(data.next_payment_amount)}` : ''}`)
    }
    return facts
  }

  if (type === 'related_party') {
    const rel = data.related_transactions || []
    if (rel.length) {
      add('关联交易', rel.slice(0, 3).map((r) =>
        `${r.counterparty || '未获取'} ${amountText(r.amount)}${r.nature ? `（${r.nature}）` : ''}`).join('；'))
    }
    if (data.guarantees_out != null) add('对外担保余额', amountText(data.guarantees_out))
    const circle = data.mutual_guarantee_circle || []
    if (circle.length) add('互保圈', circle.join('、'))
    const sup = data.top_suppliers || []
    if (sup.length) {
      add('主要供应商', sup.slice(0, 3).map((s) =>
        `${s.name || '—'} ${percentText(s.share)}`).join('、'))
    }
    const cus = data.top_customers || []
    if (cus.length) {
      add('主要客户', cus.slice(0, 3).map((s) =>
        `${s.name || '—'} ${percentText(s.share)}`).join('、'))
    }
    return facts
  }

  if (type === 'collateral') {
    const items = data.collaterals || []
    items.forEach((c, i) => {
      add(`抵押物 ${i + 1}`, [
        c.type || '未获取',
        `评估值 ${amountText(c.appraised_value)}`,
        c.lien_status || '',
        c.duplicate_lien === true ? '存在重复抵押' : c.duplicate_lien === false ? '无重复抵押' : '',
      ].filter(Boolean).join(' · '))
    })
    if (!items.length) add('抵押物', '未返回抵押物记录（是否完整尚未确认）')
    if (data.note) add('评估说明', data.note)
    return facts
  }

  if (type === 'credit_report') {
    if (data.rating) add('外部评级', data.rating)
    if (data.overdue_24m != null) {
      add('24 个月内逾期', `${data.overdue_24m} 次${data.overdue_max_days != null ? `（最长 ${data.overdue_max_days} 天）` : ''}`)
    }
    if (data.total_liabilities != null) add('总负债', amountText(data.total_liabilities))
    if (data.guarantees_out != null) add('对外担保余额', amountText(data.guarantees_out))
    if (data.query_count_3m != null) add('近 3 个月查询次数', `${data.query_count_3m} 次`)
    return facts
  }

  if (type === 'contract') {
    if (data.contract_no) add('合同编号', data.contract_no)
    const clauses = data.key_clauses || []
    clauses.slice(0, 3).forEach((c, i) => add(`关键条款 ${i + 1}`, c))
    if (data.total_clauses != null) add('条款总数', `${data.total_clauses} 条`)
    if ('covenant_breaches' in data) {
      const br = Array.isArray(data.covenant_breaches) ? data.covenant_breaches : []
      // R56/B1：空列表不等于“已确认无违约”
      add('合同违约事项', br.length
        ? br.join('；')
        : '未返回违约事项（是否完整尚未确认）')
    }
    return facts
  }

  if (type === 'policy') {
    if (data.industry_policy) add('行业政策', data.industry_policy)
    const penalties = data.regulatory_penalties || []
    add('监管处罚', penalties.length
      ? penalties.map(penaltyBrief).join('；')
      : '未返回处罚记录')
    if (data.green_finance) add('绿色金融要求', data.green_finance)
    const flags = data.compliance_flags || []
    if (flags.length) add('合规提示', flags.join('；'))
    return facts
  }

  if (type === 'external') {
    if (data.eventType) add('事件类型', eventTypeText(data.eventType))
    if (data.detail) add('事件详情', bizText(String(data.detail)))
    if (data.amount != null) add('涉及金额', amountText(data.amount))
    if (data.creditLine != null) add('授信额度', amountText(data.creditLine))
    return facts
  }

  // 通用结构化投影：逐字段转「字段 值」，嵌套对象不再压成“结构化信息 N 项”
  Object.entries(data).forEach(([k, v]) => {
    if (TECH_ONLY_KEYS.has(k)) return
    if (v && typeof v === 'object') {
      const inner = Array.isArray(v) ? v : [v]
      if (!inner.length) { add(fieldLabel(k), '未返回记录'); return }
      inner.slice(0, 3).forEach((item, i) => {
        add(Array.isArray(v) ? `${fieldLabel(k)} ${i + 1}` : fieldLabel(k), scalarBrief(item))
      })
    } else {
      add(fieldLabel(k), scalarBrief(v))
    }
  })
  return facts
}

/** 结构化证据 → 单行业务摘要（列表列用） */
export function evidenceSummaryText(content, type, dataPeriod = '', max = 62) {
  const facts = evidenceFacts(content, type, dataPeriod)
  if (facts.length) {
    const text = facts.slice(0, 3).map((f) => `${f.label} ${f.value}`).join('；')
    return text.length > max ? `${text.slice(0, max)}…` : text
  }
  return contentText(content, max)
}

/** 证据内容预览：结构化内容转业务摘要，普通文本按长度截断 */
export function contentText(v, max = 60) {
  const raw = String(v ?? '')
  if (/^\s*[\[{]/.test(raw)) {
    const facts = evidenceFacts(raw)
    if (facts.length) {
      const text = facts.slice(0, 3).map((f) => `${f.label} ${f.value}`).join('；')
      return text.length > max ? `${text.slice(0, max)}…` : text
    }
  }
  const text = bizText(raw)
  return text.length > max ? `${text.slice(0, max)}…` : text
}

