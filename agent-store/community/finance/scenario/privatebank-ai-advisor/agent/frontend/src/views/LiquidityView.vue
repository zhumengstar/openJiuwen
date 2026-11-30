<script setup>
// REQ-0026—0028 /liquidity：12 月现金流时间轴（已确定/含概率分列）+ 口径分离覆盖率 + 预警处置闭环。
// R02/UX07 重写要点：
// - 零轴双向余额图：删除原 Math.abs 归一化误用（负余额条也向右生长的缺陷），
//   正余额向右、负余额向左，左右半区按各自最大绝对值独立归一化；
// - 口径分离摘要卡：已确定/含概率首个缺口月、峰值缺口、可用缓冲（无现成字段者由月度序列计算并注明）；
// - 资产折价口径分子为 0 且未提供可变现资产输入时，覆盖率按 0 如实显示并旁置 not_established 说明，不默认假设；
// - 预警处置闭环：转移表与 engines/liquidity.py transition_alert 实际校验一致
//   （ALLOWED_TRANSITIONS 表中 acknowledged/assigned→closed、assigned→acknowledged、pending_verification→action_in_progress
//    会被函数拒绝，故不渲染这些按钮）；经 /api/analysis/alert-transition 携带 alert_id 持久化；
//   409（并发变更）/403（角色门禁）/404 分别显式呈现；
// - 运行按钮按 analysis:run 门禁；表单/客户变更后既有结果显示 stale 横幅（epoch 对账）。
// FEAT-20261023-24（REQ-0035@r2 / CR §5.4）：恢复历史布局——缺口摘要条置顶、
// 时间线优先（零轴图为主视觉）、输入折叠（收进 details）。业务数据流与状态机完全不变。
// FEAT-20261024-25（CR §5.4 基准/压力对照）：版本化两组情景参数差异
// （流出金额乘数/流入延迟月数/折价率上调/期初现金调整），复用现有 /api/analysis/liquidity
// 引擎分别计算，同 as_of 并排对照关键指标；certainty（已确定/含概率）维度保持独立标注，
// 不把"含概率"改名"压力"。后端零改动（对照=前端两次调用）。
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import { fmtWan, fmtMonth, negCls, fmtSignedWan, fmtPct, todayLocal } from '../lib/format.js'
import { useAuthStore } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'

const ws = useWorkspaceStore()
const auth = useAuthStore()
const canRun = computed(() => auth.can('analysis:run'))
const canAct = computed(() => auth.can('alert:action'))

// ---- 输入表单（字段与后端 analysis.py LiquidityBody 一致；revision/supersedes 用模型默认值）----
// R03/F03：业务日期统一走 lib/format.js 的 todayLocal()（本地时区），全站同源

const EVENT_CATEGORIES = {
  capital_call: '资本调用',
  expense: '刚性支出',
  loan_maturity: '贷款到期',
  dividend: '分红',
  exit: '退出分配',
  redemption: '赎回',
  other: '其他',
}

const form = reactive({
  as_of_date: todayLocal(),
  starting_cash: 100,
  horizon_months: 12,
  gap_threshold: 0,
  events: [
    { event_id: 'e1', month: 1, amount: -80, certainty: 'confirmed', probability: 1, category: 'capital_call', description: '既定资本调用' },
    { event_id: 'e2', month: 1, amount: -60, certainty: 'probable', probability: 1, category: 'capital_call', description: '潜在追加调用' },
    { event_id: 'e3', month: 4, amount: 150, certainty: 'probable', probability: 1, category: 'exit', description: '预期退出分配' },
  ],
  // 资产折价口径分子：请求模型存在 liquidatable_assets 字段，接通表单
  liquidatable_assets: [{ asset_id: 'bond-gov-cn', amount: 500, haircut: 0.05, available_month: 1, tradable: true }],
})

// ---- CR §5.4 基准/压力情景对照（FEAT-20261024-25）----
// 版本化两组情景参数差异（相对基准的增量）：四项为最小充分集
// （R20 §7"版本化两组情景/参数差异"）。任何变更 → 对照结果过期（与基准同一 epoch 对账）。
const STRESS_SCHEMA_VERSION = 'stress-v1'
const stress = reactive({
  schema_version: STRESS_SCHEMA_VERSION,
  outflow_multiplier: 1.2,       // 流出金额乘数（负向事件金额放大）
  inflow_delay_months: 1,        // 流入延迟月数（正向事件后移）
  haircut_add: 0.10,             // 折价率上调（可变现资产折价加深）
  starting_cash_adjust: -20,     // 期初现金调整（万元）
})
watch(stress, () => ws.bumpEpoch(), { deep: true })

const cmpState = ref('idle') // idle | loading | ok | error
const cmpError = ref('')
const cmpBase = ref(null)
const cmpStressed = ref(null)
const cmpBeyond = ref([]) // R21：压力侧流入延迟跨过 horizon 的窗口外事件证据（不进引擎计算，仅呈现）
const cmpEpoch = ref(-1)
const cmpAsOf = ref('')
const cmpStale = computed(() => cmpEpoch.value >= 0 && cmpEpoch.value !== ws.epoch)
// R22/COMPARE-SNAPSHOT：发起计算时复制不可变的"本次计算输入"快照（参数差异与
// 窗口外证据只读快照，不读当前编辑草稿）。表单/压力参数继续作为"待重算草稿"，
// 变更只触发 stale，不改写已计算结果的来由说明——旧结果与新草稿不混用。
const cmpSnapshot = ref(null)

// 压力情景 payload 变换：基准 form → 压力 form'（certainty 维度原样保留，不改概率语义）
// R21/STRESS-HORIZON：流入延迟不得把事件压缩回窗口内（原先的"压回第 12 月"写法使
// 第12月回款压回第12月与支出对冲、缺口误报 0）。延后跨过 horizon_months 的事件从计算
// payload 中排除（引擎 month∈[1,horizon]），但保留在 beyond_horizon 证据清单，不静默丢弃。
function stressTransform(f, s) {
  const beyond = []
  const events = []
  for (const e of f.events) {
    const ev = {
      event_id: e.event_id,
      month: e.month,
      amount: e.amount,
      certainty: e.certainty, // 已确定/含概率是事件确定性维度，不随情景改变
      probability: e.probability,
      category: e.category,
      description: e.description,
    }
    if (e.amount < 0) {
      ev.amount = e.amount * s.outflow_multiplier // 流出放大
    } else if (s.inflow_delay_months > 0) {
      const delayed = e.month + s.inflow_delay_months // 流入后移：不压缩，如实延后
      if (delayed > f.horizon_months) {
        // 窗口外：不参与计算（引擎只算 1..horizon），保留证据
        beyond.push({ event_id: e.event_id, month: delayed, original_month: e.month, amount: e.amount, certainty: e.certainty, probability: e.probability, category: e.category, description: e.description })
        continue
      }
      ev.month = delayed
    }
    events.push(ev)
  }
  return {
    as_of_date: f.as_of_date, // 同 as_of：对照两口径时点一致
    starting_cash: f.starting_cash + s.starting_cash_adjust,
    horizon_months: f.horizon_months,
    gap_threshold: f.gap_threshold,
    events,
    beyond_horizon: beyond, // 窗口外流入事件证据（不进入引擎计算，UI 单独呈现）
    liquidatable_assets: f.liquidatable_assets.map((a) => ({
      ...a,
      haircut: Math.min(1, Number(a.haircut || 0) + s.haircut_add), // 折价加深
    })),
  }
}

function basePayload(f) {
  return {
    as_of_date: f.as_of_date,
    starting_cash: f.starting_cash,
    horizon_months: f.horizon_months,
    gap_threshold: f.gap_threshold,
    events: f.events.map((e) => ({
      event_id: e.event_id, month: e.month, amount: e.amount, certainty: e.certainty,
      probability: e.probability, category: e.category, description: e.description,
    })),
    liquidatable_assets: f.liquidatable_assets.map((a) => ({
      asset_id: a.asset_id, amount: a.amount, haircut: a.haircut,
      available_month: a.available_month, tradable: a.tradable,
    })),
  }
}

async function runCompare() {
  cmpState.value = 'loading'
  cmpError.value = ''
  const epochAtRun = ws.epoch
  const asOf = form.as_of_date
  // R22/COMPARE-SNAPSHOT：本次计算的不可变输入快照——参数差异与窗口外证据
  // 只读此快照，后续表单/压力参数变更不串入旧结果说明（R22 反例：
  // 延迟1算完后改0，旧说明渲染"延迟0个月后落至第13月"的矛盾证据）。
  const snap = JSON.parse(JSON.stringify({
    schema_version: STRESS_SCHEMA_VERSION,
    outflow_multiplier: stress.outflow_multiplier,
    inflow_delay_months: stress.inflow_delay_months,
    haircut_add: stress.haircut_add,
    starting_cash_adjust: stress.starting_cash_adjust,
    horizon_months: form.horizon_months,
    as_of: asOf,
  }))
  // 同客户/同截止：两次调用 payload 完全同源（basePayload(form) 两次生成相同基准），
  // 仅压力侧经 stressTransform 增量变换；beyond_horizon（窗口外流入证据）不进入
  // 引擎请求（引擎 month∈[1,horizon]），单独保存用于 UI 证据呈现。
  const stressed = stressTransform(form, stress)
  cmpBeyond.value = stressed.beyond_horizon || []
  const calls = [api.post('/api/analysis/liquidity', basePayload(form))]
  calls.push(api.post('/api/analysis/liquidity', {
    as_of_date: stressed.as_of_date,
    starting_cash: stressed.starting_cash,
    horizon_months: stressed.horizon_months,
    gap_threshold: stressed.gap_threshold,
    events: stressed.events,
    liquidatable_assets: stressed.liquidatable_assets,
  }))
  try {
    const [b, s] = await Promise.all(calls)
    cmpBase.value = b.result
    cmpStressed.value = s.result
    cmpEpoch.value = epochAtRun
    cmpAsOf.value = asOf
    cmpSnapshot.value = snap // 计算成功后作为同一结果快照提交（失败不留半截快照）
    cmpState.value = 'ok'
  } catch (e) {
    cmpBase.value = null
    cmpStressed.value = null
    cmpState.value = 'error'
    cmpError.value = e.status === 403 ? `无分析执行权限（角色门禁）：${e.message}` : `${e.code}：${e.message}`
  }
}

// 对照行投影：确定/概率口径分列，各指标同源对比
const cmpRows = computed(() => {
  if (!cmpBase.value || !cmpStressed.value) return []
  const b = cmpBase.value, s = cmpStressed.value
  const row = (name, bv, sv, fmt) => ({ name, base: fmt(bv), stress: fmt(sv) })
  const firstGap = (r) => (r.first_gap_month !== undefined && r.first_gap_month !== null ? `第 ${r.first_gap_month} 月` : '无')
  const probableFirstGap = (r) => {
    const m = (r.months || []).find((mm) => mm.probable_balance < 0)
    return m ? `第 ${m.month} 月` : '无'
  }
  return [
    row('首个缺口月（已确定口径）', firstGap(b), firstGap(s), (v) => v),
    row('首个缺口月（含概率口径）', probableFirstGap(b), probableFirstGap(s), (v) => v),
    row('峰值缺口（万元）', b.max_gap_amount, s.max_gap_amount, (v) => fmtWan(v)),
    {
      name: '期末余额（已确定，万元）',
      base: fmtSignedWan(b.months?.[b.months.length - 1]?.confirmed_balance ?? 0),
      stress: fmtSignedWan(s.months?.[s.months.length - 1]?.confirmed_balance ?? 0),
    },
    {
      name: '期末余额（含概率，万元）',
      base: fmtSignedWan(b.months?.[b.months.length - 1]?.probable_balance ?? 0),
      stress: fmtSignedWan(s.months?.[s.months.length - 1]?.probable_balance ?? 0),
    },
    row('现金流压力覆盖率', b.cashflow_12m?.coverage, s.cashflow_12m?.coverage, (v) => (typeof v === 'number' ? fmtPct(v) : '不适用')),
    row('资产折价覆盖率', b.asset_haircut?.coverage, s.asset_haircut?.coverage, (v) => (typeof v === 'number' ? fmtPct(v) : '不适用')),
  ]
})

// 表单任何变更 → 上下文过期（既有结果转 stale，需重跑）
watch(form, () => ws.bumpEpoch(), { deep: true })

// ---- 运行与结果过期（epoch 对账）----
const state = ref('idle') // idle | loading | error | ok
const result = ref(null)
const resultEpoch = ref(-1) // 成功后 = 取数时 ws.epoch；与当前不一致即 stale
const ranAsOf = ref('') // 结果对应的 as_of（月份标签以结果口径显示）
const errorText = ref('')
const stale = computed(() => resultEpoch.value >= 0 && resultEpoch.value !== ws.epoch)

async function run() {
  state.value = 'loading'
  errorText.value = ''
  try {
    const r = await api.post('/api/analysis/liquidity', {
      as_of_date: form.as_of_date,
      starting_cash: form.starting_cash,
      horizon_months: form.horizon_months,
      gap_threshold: form.gap_threshold,
      events: form.events.map((e) => ({
        event_id: e.event_id,
        month: e.month,
        amount: e.amount,
        certainty: e.certainty,
        probability: e.probability,
        category: e.category,
        description: e.description,
      })),
      liquidatable_assets: form.liquidatable_assets.map((a) => ({
        asset_id: a.asset_id,
        amount: a.amount,
        haircut: a.haircut,
        available_month: a.available_month,
        tradable: a.tradable,
      })),
    })
    result.value = r.result
    resultEpoch.value = ws.epoch
    ranAsOf.value = form.as_of_date
    state.value = 'ok'
  } catch (e) {
    state.value = 'error'
    errorText.value = e.status === 403 ? `无分析执行权限（角色门禁）：${e.message}` : `${e.code}：${e.message}`
  }
}

// ---- 月份标签：引擎 month 为 1..12（相对 as_of 当月），转绝对年月中文显示 ----
function monthLabel(m) {
  const s = /^(\d{4})-(\d{2})/.exec(ranAsOf.value || form.as_of_date || '')
  if (!s) return `第 ${m} 月`
  const mo = Number(s[2]) - 1 + (m - 1)
  const y = Number(s[1]) + Math.floor(mo / 12)
  const mm = (mo % 12) + 1
  return fmtMonth(`${y}-${String(mm).padStart(2, '0')}`)
}

// ---- 零轴双向图（UX07 + R03/F06）：正右负左，全图统一比例尺 ----
// 左右半区共用同一最大绝对值：+100 与 -100 的条形长度相等，跨月跨符号可比。
const chart = computed(() => {
  const months = result.value?.months || []
  const vals = []
  for (const m of months) {
    vals.push(m.confirmed_balance, m.probable_balance)
  }
  const posMax = Math.max(0, ...vals) // 右半最大正值
  const negAbs = -Math.min(0, ...vals) // 左半最大负值绝对值
  const scale = Math.max(posMax, negAbs) // R03/F06：统一比例尺（共同最大绝对值）
  // 刻度：0、±scale/2、±scale（约整显示）
  const ticks = []
  if (scale > 0) {
    for (const v of [-scale, -scale / 2, 0, scale / 2, scale]) {
      ticks.push({ pos: 50 + (v / scale) * 50, label: fmtWan(Math.abs(v) < 1e-9 ? 0 : v) })
    }
  }
  return { months, posMax, negAbs, scale, ticks }
})

function barStyle(bal) {
  const { scale } = chart.value // R03/F06：统一比例尺，正负条形长度可直接比较
  if (bal >= 0) {
    return { left: '50%', width: (scale > 0 ? (bal / scale) * 50 : 0) + '%' }
  }
  return { right: '50%', width: (scale > 0 ? (-bal / scale) * 50 : 0) + '%' }
}

// ---- 口径分离摘要卡：无现成输出字段者由月度序列计算并注明 ----
const summary = computed(() => {
  const r = result.value
  if (!r) return null
  const months = r.months || []
  let firstProbableGap = null
  let peakGapMonth = null
  let buffer = null
  for (const m of months) {
    if (firstProbableGap === null && m.probable_balance < 0) firstProbableGap = m.month
    if (r.max_gap_amount > 0 && peakGapMonth === null && m.gap >= r.max_gap_amount - 1e-9) peakGapMonth = m.month
    if (buffer === null || m.confirmed_balance > buffer) buffer = m.confirmed_balance
  }
  return {
    firstConfirmedGap: r.first_gap_month !== undefined && r.first_gap_month !== null ? r.first_gap_month : null,
    firstProbableGap,
    peakGapMonth,
    peakGapAmount: r.max_gap_amount,
    buffer,
  }
})

// ---- 覆盖率（口径分离）：cashflow_12m / asset_haircut ----
const covs = computed(() => {
  const r = result.value
  if (!r) return []
  return [
    { key: 'cashflow_12m', name: '现金流压力口径', data: r.cashflow_12m || null, metric: 'cashflow_12m_coverage' },
    { key: 'asset_haircut', name: '资产折价口径', data: r.asset_haircut || null, metric: 'asset_haircut_coverage' },
  ]
})

// 分子为 0 且表单未提供可变现资产输入 → 旁置 not_established 说明（不默认假设）
const assetHaircutNotEstablished = computed(() => {
  const d = result.value?.asset_haircut
  if (!d || typeof d.coverage !== 'number') return false
  const hasInput = form.liquidatable_assets.some((a) => Number(a.amount) > 0)
  return !Number(d.numerator) && !hasInput
})
// ---- 预警列表与处置闭环（REQ-0028）----
const STATE_LABELS = {
  open: '待处理',
  acknowledged: '已确认',
  assigned: '已分派',
  action_in_progress: '处置中',
  pending_verification: '待验证',
  closed: '已关闭',
  reopened: '已重开',
}
const SEVERITY_LABELS = { high: '高', medium: '中', low: '低' }
const ALERT_CATEGORY_LABELS = { liquidity_gap: '流动性缺口' }
const CLOSE_REASONS = ['false_positive', 'resolved', 'duplicate', 'superseded']
const CLOSE_REASON_LABELS = { false_positive: '误报', resolved: '已解决', duplicate: '重复', superseded: '已被取代' }

// 与 engines/liquidity.py transition_alert 实际校验一致（函数为运行时权威）：
// - open → 确认（无条件）；open → 误报关闭（reason 固定 false_positive + 验证说明）；
// - acknowledged/assigned/reopened → assigned 需责任人；
// - assigned → action_in_progress（开始处置）；action_in_progress → pending_verification 需行动记录；
// - pending_verification → closed 需理由（枚举）+ 验证记录；closed → reopened 需理由（自由文本）。
const TRANSITIONS = {
  open: [
    { target: 'acknowledged', label: '确认' },
    { target: 'closed', label: '误报关闭', fixedReason: 'false_positive', need: ['verification_note'] },
  ],
  acknowledged: [{ target: 'assigned', label: '分派', need: ['assignee'] }],
  assigned: [{ target: 'action_in_progress', label: '开始处置' }],
  action_in_progress: [
    { target: 'pending_verification', label: '提交验证', need: ['verification_note'] },
    { target: 'assigned', label: '退回分派', need: ['assignee'] },
  ],
  pending_verification: [{ target: 'closed', label: '关闭', need: ['reason', 'verification_note'] }],
  closed: [{ target: 'reopened', label: '重开', need: ['reason'] }],
  reopened: [
    { target: 'acknowledged', label: '确认' },
    { target: 'assigned', label: '分派', need: ['assignee'] },
  ],
}

const alerts = ref([])
const alertsState = ref('idle') // idle | loading | ok | empty | error
const alertsError = ref('')
const transitionMsg = ref('')
const transitionError = ref(null) // { alertId, status, message }
const transiting = ref('') // alertId:target
const openForms = reactive({}) // key -> { assignee, verification_note, reason }

async function loadAlerts() {
  if (!ws.currentId) {
    alertsState.value = 'idle'
    return
  }
  alertsState.value = 'loading'
  alertsError.value = ''
  try {
    const r = await api.get('/api/alerts?client_id=' + encodeURIComponent(ws.currentId))
    alerts.value = r.items || []
    alertsState.value = alerts.value.length ? 'ok' : 'empty'
  } catch (e) {
    alertsState.value = 'error'
    alertsError.value = e.message || '预警列表加载失败'
  }
}

function resetTransitionUi() {
  transitionMsg.value = ''
  transitionError.value = null
  for (const k of Object.keys(openForms)) delete openForms[k]
}

// 切换客户时清空处置表单并重新加载；初次挂载在 onMounted 兜底（SSR 冒烟：setup 顶层无网络请求）
watch(
  () => ws.currentId,
  () => {
    resetTransitionUi()
    loadAlerts()
  }
)
onMounted(() => {
  if (ws.currentId) loadAlerts()
})

function toggleForm(alert, t) {
  const key = `${alert.id}:${t.target}`
  if (openForms[key]) {
    delete openForms[key]
    return
  }
  if (t.need && t.need.length) {
    openForms[key] = { assignee: '', verification_note: '', reason: '' }
  } else {
    doTransition(alert, t, {})
  }
}

async function doTransition(alert, t, f) {
  const key = `${alert.id}:${t.target}`
  transiting.value = key
  transitionError.value = null
  const body = { alert_id: alert.id, current_state: alert.state, target_state: t.target }
  if (t.need && t.need.includes('assignee')) body.assignee = f.assignee
  if (t.need && t.need.includes('verification_note')) body.verification_note = f.verification_note
  if (t.fixedReason) body.reason = t.fixedReason
  else if (t.need && t.need.includes('reason')) body.reason = f.reason
  try {
    const r = await api.post('/api/analysis/alert-transition', body)
    transitionMsg.value = `预警 ${r.alert_id || alert.id} 已更新为「${STATE_LABELS[r.new_state] || r.new_state}」`
    delete openForms[key]
    await loadAlerts()
  } catch (e) {
    const msg =
      e.status === 409
        ? '状态已被他人变更，请刷新'
        : e.status === 403
          ? '无预警处置权限（角色门禁：admin/reviewer/expert）'
          : e.status === 404
            ? '预警不存在，可能已被删除'
            : e.message || '转移失败'
    transitionError.value = { alertId: alert.id, status: e.status, message: msg }
    if (e.status === 409) await loadAlerts() // 并发变更后同步最新状态，便于按真实状态重试
  } finally {
    transiting.value = ''
  }
}
</script>
<template>
  <div class="pba-page">
    <!-- 页标题：eyebrow + 衬线标题 + 一句业务问题（REQ-0035@r2） -->
    <header class="page-heading">
      <div>
        <div class="pba-eyebrow">LIQUIDITY SURVIVAL</div>
        <h1 class="pba-h1">流动性预警（12 个月）</h1>
        <p class="pba-sub">已确定/含概率口径分列；缺口在哪个月、多大、能否被缓冲覆盖——按引擎输出如实呈现。</p>
      </div>
      <span class="pba-chip pba-chip-gold">{{ ws.currentId ? (ws.current?.display_name || ws.currentId) : '独立试算' }}</span>
    </header>

    <!-- REQ-0035@r2：缺口摘要条置顶（有结果时） -->
    <div v-if="summary" class="pba-facts gap-summary">
      <div>
        <small>已确定口径 · 首个缺口月</small>
        <strong class="num">{{ summary.firstConfirmedGap !== null ? monthLabel(summary.firstConfirmedGap) : '无' }}</strong>
      </div>
      <div>
        <small>含概率口径 · 首个缺口月</small>
        <strong class="num">{{ summary.firstProbableGap !== null ? monthLabel(summary.firstProbableGap) : '无' }}</strong>
      </div>
      <div>
        <small>峰值缺口（已确定）</small>
        <strong class="num" :class="{ 'gap-red': summary.peakGapAmount > 0 }">{{ summary.peakGapAmount > 0 ? monthLabel(summary.peakGapMonth) + ' · ' + fmtWan(summary.peakGapAmount) + ' 万元' : '无' }}</strong>
      </div>
      <div>
        <small>可用缓冲（已确定）</small>
        <strong class="num">{{ summary.buffer !== null && summary.buffer > 0 ? fmtWan(summary.buffer) + ' 万元' : '无正余额缓冲' }}</strong>
      </div>
    </div>

    <StateBox v-if="stale" state="stale" title="结果可能已过期" detail="输入参数或所选客户已变更（上下文版本不一致），请重新运行获取最新结果" />

    <!-- ============ 时间线优先：引擎结果（主视觉） ============ -->
    <section class="pba-card">
      <h3 class="pba-h3">引擎结果 <span v-if="result" class="ver">{{ result.engine_version }} · 数据截止 {{ ranAsOf }}</span></h3>

      <StateBox v-if="state === 'loading'" state="loading" title="流动性引擎计算中" />
      <StateBox v-else-if="state === 'error'" state="error" :detail="errorText" />
      <StateBox v-else-if="!result" state="empty" title="尚无结果" detail="展开下方「试算输入」填写参数后点击「运行流动性引擎」；结果生成前此处保持空态" />

      <template v-else>
        <h4 class="pba-h4">月度余额时间轴（零轴双向：正余额向右、负余额向左）</h4>
        <!-- R03/F06：统一比例尺 + 刻度——正负条形长度可直接比较 -->
        <div v-if="chart.ticks?.length" class="zscale" data-testid="liquidity-scale">
          <div class="zscale-track">
            <span v-for="(t, i) in chart.ticks" :key="i" class="ztick" :style="{ left: t.pos + '%' }" />
            <span class="zscale-zero" />
          </div>
          <div class="zscale-labels">
            <span v-for="(t, i) in chart.ticks" :key="i" class="zlab" :style="{ left: t.pos + '%' }">{{ t.label }}</span>
          </div>
        </div>
        <div class="zchart">
          <div v-for="m in chart.months" :key="m.month" class="zrow" :class="{ 'zrow-gap': m.gap > 0 }">
            <div class="zmonth">{{ monthLabel(m.month) }}</div>
            <div class="ztrack">
              <div class="zzero" />
              <div class="zbar zc" :style="barStyle(m.confirmed_balance)" />
              <div class="zbar zp" :style="barStyle(m.probable_balance)" />
            </div>
            <div class="zvals">
              <span :class="negCls(m.confirmed_balance)">已确定 {{ fmtSignedWan(m.confirmed_balance) }}</span>
              <span :class="negCls(m.probable_balance)">含概率 {{ fmtSignedWan(m.probable_balance) }}</span>
              <span v-if="m.gap > 0" class="zgap">缺口 {{ fmtSignedWan(-m.gap) }} 万元</span>
            </div>
          </div>
        </div>
        <div class="legend">
          <span><i class="lg lg-conf" /> 已确定余额（实心）</span>
          <span><i class="lg lg-prob" /> 含概率余额（斜纹，含 probable 期望）</span>
          <span><i class="lg lg-gap" /> 缺口月（淡红底，已确定口径缺口）</span>
          <span class="dim">零轴居中：全图统一比例尺（±{{ fmtWan(chart.scale) }} 万元满刻度），正负条形长度可直接比较</span>
        </div>

        <h4 class="pba-h4">覆盖率（口径分离，不混同）</h4>
        <div class="cov-grid">
          <div v-for="c in covs" :key="c.key" class="cov-card">
            <div class="cov-name">{{ c.name }} <span class="dim">（{{ c.data && c.data.metric ? c.data.metric : c.metric }}）</span></div>
            <div v-if="!c.data || c.data.coverage === 'not_applicable'" class="dim">
              不适用：{{ (c.data && c.data.reason) || '12 个月确认流出为 0，分母为 0 不输出伪数值' }}
            </div>
            <template v-else>
              <div class="cov-val num">{{ fmtPct(c.data.coverage) }}</div>
              <div class="dim">分子 {{ fmtWan(c.data.numerator) }} 万元 / 分母 {{ fmtWan(c.data.denominator) }} 万元（分母为 12 个月到期刚性支出，两口径分列）</div>
              <StateBox
                v-if="c.key === 'asset_haircut' && assetHaircutNotEstablished"
                state="not_established"
                title="分子未建立"
                detail="分母为到期刚性支出，分子需可变现资产资料；当前未提供，覆盖率按 0 如实显示，不默认假设"
              />
            </template>
          </div>
        </div>

        <div v-if="result.late_or_revised_events && result.late_or_revised_events.length" class="rev">
          修订留痕：{{ result.late_or_revised_events.length }} 条迟到/修订事件按修订后口径计算，历史不重写
        </div>
        <div v-if="result.notes && result.notes.length" class="rev-notes dim">{{ result.notes.join('；') }}</div>
      </template>
    </section>

    <!-- REQ-0035@r2：试算输入折叠（默认收起，时间线优先） -->
    <details class="pba-card input-fold">
      <summary>试算输入 <span class="fold-ver">参数或所选客户变更后，既有结果将标记为过期</span></summary>
      <div class="fold-body">
        <div class="pba-grid-inputs cols-4">
          <label class="pba-field">数据截止日（as_of）<input v-model="form.as_of_date" type="date" /></label>
          <label class="pba-field">期初现金（万元）<input v-model.number="form.starting_cash" type="number" step="0.1" /></label>
          <label class="pba-field">预测月数（1–12）<input v-model.number="form.horizon_months" type="number" min="1" max="12" /></label>
          <label class="pba-field">缺口阈值（万元，余额低于该值记缺口）<input v-model.number="form.gap_threshold" type="number" step="0.1" /></label>
        </div>

        <h4 class="pba-h4">现金流事件（已确定 / 含概率分列；含概率事件按发生概率计入期望）</h4>
        <div class="pba-table-wrap">
          <table class="pba-table">
            <thead>
              <tr><th>事件</th><th>月</th><th>金额（万元）</th><th>确定性</th><th>概率</th><th>类别</th><th>说明</th></tr>
            </thead>
            <tbody>
              <tr v-for="e in form.events" :key="e.event_id">
                <td>{{ e.event_id }}</td>
                <td><input v-model.number="e.month" type="number" min="1" max="12" /></td>
                <td><input v-model.number="e.amount" type="number" step="0.1" /></td>
                <td>
                  <select v-model="e.certainty">
                    <option value="confirmed">已确定</option>
                    <option value="probable">含概率</option>
                  </select>
                </td>
                <td>
                  <input
                    v-if="e.certainty === 'probable'"
                    v-model.number="e.probability"
                    type="number"
                    min="0"
                    max="1"
                    step="0.05"
                    title="发生概率 [0,1]"
                  />
                  <span v-else class="dim">1（确定）</span>
                </td>
                <td>
                  <select v-model="e.category">
                    <option v-for="(lbl, k) in EVENT_CATEGORIES" :key="k" :value="k">{{ lbl }}（{{ k }}）</option>
                  </select>
                </td>
                <td><input v-model="e.description" type="text" /></td>
              </tr>
            </tbody>
          </table>
        </div>

        <h4 class="pba-h4">可变现资产（资产折价口径分子；未提供则该口径覆盖率按 0 如实显示，不默认假设）</h4>
        <div class="pba-table-wrap">
          <table class="pba-table">
            <thead>
              <tr><th>资产 ID</th><th>金额（万元）</th><th>折价率（0–1）</th><th>可用月份（1–12）</th><th>可交易</th></tr>
            </thead>
            <tbody>
              <tr v-for="(a, i) in form.liquidatable_assets" :key="i">
                <td><input v-model="a.asset_id" type="text" /></td>
                <td><input v-model.number="a.amount" type="number" step="1" /></td>
                <td><input v-model.number="a.haircut" type="number" min="0" max="1" step="0.05" /></td>
                <td><input v-model.number="a.available_month" type="number" min="1" max="12" /></td>
                <td class="chk"><input v-model="a.tradable" type="checkbox" /></td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="run-row">
          <button class="pba-btn pba-btn-primary" :disabled="!canRun || state === 'loading'" @click="run">
            {{ state === 'loading' ? '计算中…' : '运行流动性引擎' }}
          </button>
          <span v-if="!canRun" class="no-perm">
            运行需分析执行权限（admin / expert）；当前角色「{{ auth.role || '未登录' }}」无此权限，按钮不可用。
          </span>
        </div>
      </div>
    </details>

    <!-- ============ CR §5.4 基准/压力情景对照（FEAT-20261024-25）============ -->
    <section class="pba-card cmp-card" data-testid="liq-compare">
      <h3 class="pba-h3">
        基准 / 压力情景对照
        <span class="ver">{{ STRESS_SCHEMA_VERSION }} · 数据截止 {{ cmpAsOf || form.as_of_date }} · 复用同一引擎分别计算</span>
      </h3>
      <p class="dim cmp-note">
        压力情景是相对基准的参数增量（版本化两组情景）：确定/含概率是事件确定性维度，不随情景改变；
        压力不是"把含概率改名"，两口径在两侧各自独立计算与标注。
      </p>

      <StateBox v-if="cmpStale" state="stale" title="对照结果可能已过期" detail="基准输入、压力参数或所选客户已变更（上下文版本不一致），请重新运行对照" />

      <div class="cmp-form">
        <label class="pba-field">流出金额乘数（负向事件放大）<input v-model.number="stress.outflow_multiplier" type="number" min="0.1" step="0.05" /></label>
        <label class="pba-field">流入延迟月数（正向事件后移）<input v-model.number="stress.inflow_delay_months" type="number" min="0" max="11" step="1" /></label>
        <label class="pba-field">折价率上调（可变现资产折价加深）<input v-model.number="stress.haircut_add" type="number" min="0" max="1" step="0.05" /></label>
        <label class="pba-field">期初现金调整（万元）<input v-model.number="stress.starting_cash_adjust" type="number" step="1" /></label>
      </div>

      <div class="run-row">
        <button class="pba-btn pba-btn-primary" :disabled="!canRun || cmpState === 'loading'" @click="runCompare">
          {{ cmpState === 'loading' ? '对照计算中…' : '运行基准/压力对照' }}
        </button>
        <span v-if="!canRun" class="no-perm">运行需分析执行权限（admin / expert）；当前角色「{{ auth.role || '未登录' }}」无此权限。</span>
      </div>

      <StateBox v-if="cmpState === 'loading'" state="loading" title="两次调用流动性引擎（基准 + 压力）" />
      <StateBox v-else-if="cmpState === 'error'" state="error" title="对照计算失败" :detail="cmpError" />
      <StateBox v-else-if="cmpState === 'idle'" state="empty" title="尚无对照结果" detail="设置压力参数差异后点击「运行基准/压力对照」；两次调用同 as_of，分别计算后并排对照" />

      <div v-else-if="cmpState === 'ok'" class="pba-table-wrap">
        <table class="pba-table cmp-table">
          <thead>
            <tr><th>指标（口径分列）</th><th>基准情景</th><th>压力情景</th></tr>
          </thead>
          <tbody>
            <tr v-for="r in cmpRows" :key="r.name" :data-cmp-row="r.name">
              <td>{{ r.name }}</td>
              <td class="num">{{ r.base }}</td>
              <td class="num">{{ r.stress }}</td>
            </tr>
          </tbody>
        </table>
        <p class="dim cmp-note" data-testid="liq-cmp-params">
          参数差异（本次已计算情景）：流出 ×{{ cmpSnapshot.outflow_multiplier }}，流入延迟 {{ cmpSnapshot.inflow_delay_months }} 个月，
          折价率 +{{ Math.round(cmpSnapshot.haircut_add * 100) }}%，期初现金 {{ fmtSignedWan(cmpSnapshot.starting_cash_adjust) }} 万元。
          引擎版本：基准 {{ cmpBase?.engine_version || '—' }} / 压力 {{ cmpStressed?.engine_version || '—' }}。
        </p>
        <!-- R21/STRESS-HORIZON：窗口外流入事件证据（压力侧）——流入延迟跨过 horizon 的
             事件不参与引擎计算（引擎 month∈[1,horizon]），但必须留痕呈现，不静默丢弃。
             R22/COMPARE-SNAPSHOT：延迟月数与窗口读本次计算快照，不读当前编辑草稿 -->
        <div v-if="cmpBeyond.length" class="beyond-box" data-testid="liq-beyond-horizon">
          <strong>窗口外流入事件（压力侧，{{ cmpBeyond.length }} 条未计入压力计算）</strong>
          <ul>
            <li v-for="b in cmpBeyond" :key="b.event_id">
              {{ b.description || b.event_id }}：原定第 {{ b.original_month }} 月流入
              {{ fmtSignedWan(b.amount) }} 万元，延迟 {{ cmpSnapshot.inflow_delay_months }} 个月后落至第
              {{ b.month }} 月（超出 {{ cmpSnapshot.horizon_months }} 个月预测窗口，未计入上方压力指标）
            </li>
          </ul>
        </div>
      </div>
    </section>

    <!-- ============ 预警处置闭环 ============ -->
    <section class="pba-card">
      <h3 class="pba-h3">
        预警处置闭环
        <span class="ver">状态机：待处理→已确认→已分派→处置中→待验证→已关闭；关闭需理由与验证记录，重开需理由</span>
      </h3>
      <!-- R17 §6.3：时点/来源分离标注——下方预警为客户档案历史记录（各自带
           data_cutoff），与上方当前试算草稿（按试算 as_of 实时计算）不是同一
           快照；两者时点不同，不能互相替代或混读 -->
      <p class="dim src-note">
        来源提示：此处预警为客户档案的历史预警记录（每条含各自数据截止月，以卡片内「数据截止」为准）；
        上方引擎结果为当前试算草稿（数据截止 {{ ranAsOf || form.as_of_date }}，参数可随时变更）。
        两者时点与来源不同，不能互相替代；预警数据截止不等于客户资料更新时间。
      </p>

      <StateBox
        v-if="!ws.currentId"
        state="empty"
        title="未选择客户"
        detail="请先在顶部工作区选择客户，再查看与处置该客户的流动性预警；未选客户时上方试算为独立试算，不关联预警"
      />
      <StateBox v-else-if="alertsState === 'loading'" state="loading" title="预警列表加载中" />
      <StateBox v-else-if="alertsState === 'error'" state="error" :detail="alertsError" />
      <StateBox v-else-if="alertsState === 'empty'" state="empty" title="暂无预警" detail="当前客户暂无预警记录" />

      <template v-else-if="alertsState === 'ok'">
        <div v-if="transitionMsg" class="ok-msg">{{ transitionMsg }}</div>
        <div v-for="a in alerts" :key="a.id" class="alert-card">
          <div class="a-head">
            <span class="sev" :class="'sev-' + (a.severity || 'low')">{{ SEVERITY_LABELS[a.severity] || a.severity || '未分级' }}</span>
            <span class="a-state">{{ STATE_LABELS[a.state] || a.state }}</span>
            <span class="dim">{{ a.id }}</span>
          </div>
          <div class="a-summary">{{ a.summary || '（无摘要）' }}</div>
          <div class="dim a-meta">
            类别：{{ ALERT_CATEGORY_LABELS[a.category] || a.category || '—' }}
            · 数据截止：{{ fmtMonth(String(a.data_cutoff || '').slice(0, 7)) }}
            · 责任人：{{ a.owner || '未分派' }}
          </div>
          <div class="a-actions">
            <template v-for="t in TRANSITIONS[a.state] || []" :key="a.id + '-' + t.target">
              <button
                class="mini-btn"
                :disabled="!canAct || transiting === a.id + ':' + t.target"
                :title="!canAct ? '需预警处置权限（admin / reviewer / expert）' : ''"
                @click="toggleForm(a, t)"
              >
                {{ t.label }}
              </button>
              <div v-if="openForms[a.id + ':' + t.target]" class="tr-form">
                <label v-if="t.need && t.need.includes('assignee')">
                  责任人
                  <input v-model="openForms[a.id + ':' + t.target].assignee" type="text" placeholder="必填：分派给谁" />
                </label>
                <label v-if="t.need && t.need.includes('verification_note')">
                  验证 / 行动记录
                  <textarea
                    v-model="openForms[a.id + ':' + t.target].verification_note"
                    rows="2"
                    placeholder="必填：行动或验证记录（无记录不能静默关单）"
                  ></textarea>
                </label>
                <label v-if="t.need && t.need.includes('reason')">
                  理由
                  <select v-if="t.target === 'closed'" v-model="openForms[a.id + ':' + t.target].reason">
                    <option v-for="cr in CLOSE_REASONS" :key="cr" :value="cr">{{ CLOSE_REASON_LABELS[cr] }}（{{ cr }}）</option>
                  </select>
                  <input v-else v-model="openForms[a.id + ':' + t.target].reason" type="text" placeholder="必填：重开理由" />
                </label>
                <div class="tr-btns">
                  <button
                    class="mini-btn primary"
                    :disabled="transiting === a.id + ':' + t.target"
                    @click="doTransition(a, t, openForms[a.id + ':' + t.target])"
                  >
                    {{ transiting === a.id + ':' + t.target ? '提交中…' : '提交' + t.label }}
                  </button>
                  <button class="mini-btn" @click="toggleForm(a, t)">取消</button>
                </div>
              </div>
            </template>
            <span v-if="!(TRANSITIONS[a.state] || []).length" class="dim">当前状态无下一步转移</span>
            <span v-if="!canAct" class="no-perm">处置需预警操作权限（admin / reviewer / expert），当前角色无此权限</span>
          </div>
          <StateBox
            v-if="transitionError && transitionError.alertId === a.id"
            :state="transitionError.status === 403 ? 'forbidden' : 'error'"
            :detail="transitionError.message"
          />
        </div>
      </template>
    </section>
  </div>
</template>
<style scoped>
/* REQ-0035@r2：缺口摘要条置顶 + 时间线优先 + 输入折叠 */
.page-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; }
.ver { font-size: 11px; color: var(--pba-muted); font-weight: 400; }
.dim { color: var(--pba-muted); font-weight: 400; }
.gap-summary strong.gap-red { color: var(--pba-red); }
.cols-4 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
label { font-size: 12px; color: var(--pba-ink); display: flex; flex-direction: column; gap: 4px; }
input:not([type='checkbox']), select, textarea { width: 100%; min-width: 0; box-sizing: border-box; }
input, select, textarea { padding: 5px 8px; border: 1px solid var(--pba-line); border-radius: 6px; font-size: 13px; font-family: inherit; background: var(--pba-panel); color: var(--pba-ink); }
.run-row { display: flex; gap: 12px; align-items: center; margin-top: 12px; flex-wrap: wrap; }
.no-perm { font-size: 11px; color: var(--pba-orange); }
.pba-table input, .pba-table select { padding: 4px 6px; font-size: 12px; }
.pba-table td.chk { text-align: center; }
/* 输入折叠 */
.input-fold summary { cursor: pointer; font-size: 14px; font-weight: 700; color: var(--pba-ink); }
.fold-ver { font-size: 11px; color: var(--pba-muted); font-weight: 400; margin-left: 8px; }
.fold-body { display: flex; flex-direction: column; gap: 12px; margin-top: 12px; }
/* 零轴图（品牌化） */
.zchart { display: flex; flex-direction: column; gap: 2px; }
.zscale { margin-bottom: 6px; padding: 0 0 14px; }
.zscale-track { position: relative; height: 8px; border-bottom: 1px solid #CAD3CF; }
.ztick { position: absolute; top: 0; bottom: 0; width: 1px; background: #CAD3CF; }
.zscale-zero { position: absolute; left: 50%; top: 0; bottom: 0; width: 1px; background: var(--pba-muted); }
.zscale-labels { position: relative; height: 12px; }
.zlab { position: absolute; transform: translateX(-50%); font-size: 10px; color: var(--pba-muted); white-space: nowrap; }
.zrow { display: grid; grid-template-columns: 92px minmax(0, 1fr) 200px; gap: 10px; align-items: center; padding: 2px 6px; border-radius: 5px; }
.zrow-gap { background: var(--pba-red-soft); }
.zmonth { font-size: 11px; color: var(--pba-ink); white-space: nowrap; }
.ztrack { position: relative; height: 34px; min-width: 0; }
.zzero { position: absolute; left: 50%; top: 0; bottom: 0; width: 1px; background: var(--pba-muted); }
.zbar { position: absolute; height: 9px; border-radius: 2px; }
.zc { top: 6px; background: var(--pba-emerald); }
.zp { top: 19px; background: repeating-linear-gradient(45deg, #9FC7BA 0 4px, #DCEAE3 4px 8px); }
.zvals { display: flex; flex-direction: column; gap: 1px; font-size: 11px; text-align: right; line-height: 1.3; }
.zgap { color: var(--pba-red); font-weight: 700; }
:deep(.neg) { color: var(--pba-red); font-weight: 700; }
.legend { display: flex; gap: 16px; font-size: 12px; color: var(--pba-ink); margin: 10px 0 4px; flex-wrap: wrap; align-items: center; }
.legend .lg { display: inline-block; width: 18px; height: 9px; border-radius: 2px; margin-right: 5px; vertical-align: middle; }
.lg-conf { background: var(--pba-emerald); }
.lg-prob { background: repeating-linear-gradient(45deg, #9FC7BA 0 4px, #DCEAE3 4px 8px); }
.lg-gap { background: var(--pba-red-soft); border: 1px solid #E2C1BC; }
.cov-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.cov-card { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 12px; min-width: 0; background: #FAFBF9; }
.cov-name { font-size: 13px; font-weight: 700; color: var(--pba-ink); margin-bottom: 8px; }
.cov-val { font-size: 20px; font-weight: 700; color: var(--pba-emerald); font-family: var(--pba-font-title); }
.cov-card .dim { font-size: 12px; margin-top: 2px; }
.rev { margin-top: 12px; font-size: 12px; color: var(--pba-orange); background: var(--pba-orange-soft); padding: 8px 10px; border-radius: 7px; }
.rev-notes { margin-top: 8px; font-size: 12px; }
.ok-msg { background: var(--pba-emerald-soft); color: var(--pba-emerald); padding: 6px 10px; border-radius: 7px; font-size: 12px; margin-bottom: 10px; }
.alert-card { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 10px 12px; margin-bottom: 10px; }
.a-head { display: flex; gap: 10px; align-items: center; margin-bottom: 6px; }
.sev { font-size: 11px; color: #fff; background: var(--pba-muted); border-radius: 10px; padding: 1px 8px; }
.sev-high { background: var(--pba-red); }
.sev-medium { background: var(--pba-gold); }
.sev-low { background: var(--pba-muted); }
.a-state { font-size: 12px; font-weight: 600; color: var(--pba-emerald); background: var(--pba-emerald-soft); border-radius: 6px; padding: 1px 8px; }
.a-summary { font-size: 13px; color: var(--pba-ink); margin-bottom: 4px; }
.a-meta { font-size: 11px; margin-bottom: 8px; }
.a-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
.mini-btn { padding: 4px 12px; font-size: 12px; border: 1px solid #CAD3CF; background: var(--pba-panel); border-radius: 6px; cursor: pointer; color: var(--pba-ink); }
.mini-btn.primary { background: var(--pba-emerald); border-color: var(--pba-emerald); color: #fff; }
.mini-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.tr-form { flex-basis: 100%; margin-top: 6px; border-top: 1px dashed #CAD3CF; padding-top: 8px; display: flex; flex-direction: column; gap: 8px; }
.tr-btns { display: flex; gap: 8px; }
@media (max-width: 1279.98px) { .cols-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
/* CR §5.4 基准/压力对照（FEAT-20261024-25） */
.cmp-card { display: flex; flex-direction: column; gap: 12px; }
.cmp-note { font-size: 12px; margin: 0; }
.cmp-form { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
@media (max-width: 1279.98px) { .cmp-form { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
.cmp-table td.num { text-align: right; }
/* R21/STRESS-HORIZON：窗口外流入事件证据区 */
.beyond-box { margin-top: 10px; border: 1px dashed var(--pba-orange); background: var(--pba-orange-soft); border-radius: var(--pba-radius-sm); padding: 10px 12px; font-size: 12px; color: var(--pba-ink); }
.beyond-box strong { display: block; margin-bottom: 6px; color: var(--pba-orange); }
.beyond-box ul { margin: 0; padding-left: 18px; display: flex; flex-direction: column; gap: 4px; }
</style>
