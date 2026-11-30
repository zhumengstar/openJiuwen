<script setup>
// R02/UX04：总览重构为"决策驾驶舱"——当前客户决策摘要 + 待办风险预警 + 业务证据空态 + 次要场景入口
// 修复：StateBox 显式导入（此前未注册导致运行时 "Failed to resolve component" 告警）
// FEAT-20261023-24（REQ-0032@r2 / CR §5.1）：恢复历史布局——客户事实条 → 三块指标卡（配置偏离/
// 估值资料/现金缺口）→ 本次决策卡（主）+ 优先待办（次）→ 四块业务证据。无来源显示"—"、
// 无 B0/B4/专家/计时显示 N/A+缺项+采集入口，不造数。数据流与状态机（signals/alerts/epoch）不变。
import { computed, onMounted, ref, watch } from 'vue'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import { fmtWan, fmtPct, fmtMonth, fmtDateTime, negCls, fmtSignedWan } from '../lib/format.js'
import { useWorkspaceStore } from '../stores/workspace'
import { useAuthStore } from '../stores/auth'

const ws = useWorkspaceStore()
const auth = useAuthStore()

// ---------- 客户上下文（UX03：客户在顶栏选择，本页按当前客户汇总） ----------
const hasClient = computed(() => ws.currentId !== '')
const client = computed(() => ws.current)
const profile = computed(() => ws.current?.profile || null)

const DATA_MODE_LABEL = { reference: '合成参考' }
const dataModeLabel = computed(() => {
  const m = client.value?.data_mode
  return m ? DATA_MODE_LABEL[m] || m : ''
})

// ---------- 决策摘要：字段与状态徽章均来自 /api/clients 画像，不派生任何评分 ----------
const STATUS_LABEL = { confirmed: '已确认', user_stated: '客户自述（未核验）' }
function statusLabel(s) {
  return STATUS_LABEL[s] || s || ''
}

// goal.value 可能是字符串，或 {amount, currency, unit} 金额对象（unit: wan_yuan）
function goalText(g) {
  const v = g?.value
  if (v && typeof v === 'object') return `${fmtWan(v.amount)} 万元`
  return v ?? '—'
}

// ---------- 待办风险预警（GET /api/alerts?client_id=…；失败与空态分开呈现，不伪装） ----------
const alerts = ref([])
const alertsState = ref('idle') // idle / loading / ok / empty / error / forbidden
const alertsError = ref('')
let alertsSeq = 0 // 切换客户后丢弃迟到响应，避免串客户

async function loadAlerts() {
  const clientId = ws.currentId
  const seq = ++alertsSeq
  if (!clientId) {
    alerts.value = []
    alertsState.value = 'idle'
    return
  }
  alertsState.value = 'loading'
  alertsError.value = ''
  try {
    const r = await api.get(`/api/alerts?client_id=${encodeURIComponent(clientId)}`)
    if (seq !== alertsSeq) return
    alerts.value = r.items || []
    alertsState.value = alerts.value.length ? 'ok' : 'empty'
  } catch (e) {
    if (seq !== alertsSeq) return
    alerts.value = []
    alertsState.value = e.status === 403 ? 'forbidden' : 'error'
    alertsError.value = e.message
  }
}

const SEVERITY_LABEL = { high: '高', medium: '中', low: '低' }
function severityLabel(s) {
  return SEVERITY_LABEL[s] || s || '—'
}

// 与后端预警状态机（engines/liquidity.py ALLOWED_TRANSITIONS）一致的状态中文化
const ALERT_STATE_LABEL = {
  open: '未处置',
  acknowledged: '已确认',
  assigned: '已指派',
  action_in_progress: '处置中',
  pending_verification: '待验证',
  closed: '已关闭',
  reopened: '已重开',
}
function alertStateLabel(s) {
  return ALERT_STATE_LABEL[s] || s || '—'
}

// R05 §5：内部 key 中文化词典（画像目标/限制条款键、预警类别）；
// 未收录的 key 原样显示，不猜测业务含义
const KEY_CN = {
  wealth_preservation: '财富保值',
  target_amount: '目标金额',
  growth: '长期增值',
  income: '收益',
  concentration_limit: '类别集中度上限',
  illiquid_limit: '非流动上限',
  cash_floor: '现金下限',
  existing_illiquid: '存量非流动说明',
  risk_preference: '风险偏好',
  risk_capacity: '风险承受',
  liquidity_needs: '流动性需求',
  liquidity_gap: '流动性缺口',
}
function keyLabel(k) {
  return KEY_CN[k] || k
}
const CLASS_CN = { cash: '现金', bond: '固收', equity: '权益', alternatives: '另类' }

// ---------- 场景入口（UX04：降为次级，一行紧凑链接） ----------
const ENTRIES = [
  { path: '/allocation', label: '战略配置' },
  { path: '/alternatives', label: '另类估值' },
  { path: '/liquidity', label: '流动性' },
  { path: '/agents', label: '智能体' },
  { path: '/evaluation', label: '评测治理' },
  { path: '/reports', label: '报告与发布' },
]

onMounted(() => {
  ws.loadClients() // 幂等：Shell 已加载则直接返回
  if (ws.currentId) loadAlerts()
})
watch(() => ws.currentId, () => loadAlerts())

// ---------- R03/F04：三类信号 + 优先待办 + 四块证据 ----------
const snapshot = ref(null)
const reviews = ref([])
const reviewsState = ref('idle') // idle/loading/ok/error/forbidden
const reviewsError = ref('')
const reports = ref([])
const reportsState = ref('idle') // R20/OVERVIEW-UNKNOWN：报告取数状态（失败不得显示"未建立"冒充空态）
let signalsSeq = 0

// R20/OVERVIEW-UNKNOWN：约束快照独立状态与错误（403=无权限；5xx=失败）
const snapshotState = ref('idle') // idle/loading/ok/error/forbidden
const snapshotError = ref('')

async function loadSignals() {
  const clientId = ws.currentId
  const seq = ++signalsSeq
  snapshot.value = null
  reviews.value = []
  reports.value = []
  reviewsState.value = 'idle'
  reportsState.value = 'idle'
  snapshotState.value = 'idle'
  snapshotError.value = ''
  reviewsError.value = ''
  if (!clientId) return
  snapshotState.value = 'loading'
  reviewsState.value = 'loading'
  reportsState.value = 'loading'
  const jobs = [
    api.get(`/api/clients/${encodeURIComponent(clientId)}/constraint-snapshot`)
      .then((r) => { if (seq === signalsSeq) { snapshot.value = r; snapshotState.value = 'ok' } })
      .catch((e) => { if (seq === signalsSeq) { snapshotState.value = e.status === 403 ? 'forbidden' : 'error'; snapshotError.value = e.message } }),
    api.get(`/api/business-reviews?client_id=${encodeURIComponent(clientId)}`)
      // FEAT-20261025-37（R26 §4.1）：缺省即业务口径（后端排除 technical_test）——
      // 总览计数/优先待办/证据块与本页所有消费点同一过滤口径，不只在前端隐藏几条。
      .then((r) => { if (seq === signalsSeq) { reviews.value = r.items || []; reviewsState.value = 'ok' } })
      .catch((e) => { if (seq === signalsSeq) { reviewsState.value = e.status === 403 ? 'forbidden' : 'error'; reviewsError.value = e.message } }),
    api.get('/api/reports')
      .then((r) => { if (seq === signalsSeq) { reports.value = (r.items || []).filter((x) => x.client_id === clientId); reportsState.value = 'ok' } })
      .catch(() => { if (seq === signalsSeq) reportsState.value = 'error' }),
  ]
  await Promise.all(jobs)
}

watch(() => ws.currentId, () => { loadSignals() })
onMounted(() => { if (ws.currentId) loadSignals() })

// 三类信号：约束冲突 / 流动性缺口 / 估值待复核（只报告已核验事实，不派生评分）
const signals = computed(() => {
  const list = []
  const snap = snapshot.value
  if (snap) {
    const cap = snap.constraints?.illiquid_cap ?? 1
    const locked = snap.fixed_illiquid_weights || {}
    const lockedTotal = Object.values(locked).reduce((s, v) => s + (Number(v) || 0), 0)
    const cashFloor = snap.constraints?.cash_floor ?? 0
    const cashW = snap.current_weights?.cash ?? 0
    if (lockedTotal > cap + 1e-9) {
      list.push({ kind: 'conflict', level: 'high', text: `不可售非流动锁定 ${(lockedTotal * 100).toFixed(1)}% 超过画像上限 ${(cap * 100).toFixed(0)}%` })
    }
    if (cashFloor > 0 && cashW < cashFloor - 1e-9) {
      list.push({ kind: 'conflict', level: 'medium', text: `现金占比 ${(cashW * 100).toFixed(1)}% 低于下限 ${(cashFloor * 100).toFixed(0)}%` })
    }
    // R05 §5：按类别计算当前敞口 vs 上限（如固收 40.5% 超过 40% 类别上限）
    for (const [cls, clsCap] of Object.entries(snap.constraints?.asset_class_limits || {})) {
      const w = snap.current_weights?.[cls]
      if (w != null && w > clsCap + 1e-9) {
        list.push({ kind: 'conflict', level: 'medium', text: `${CLASS_CN[cls] || cls} 当前占比 ${(w * 100).toFixed(1)}% 超过类别上限 ${(clsCap * 100).toFixed(0)}%` })
      }
    }
  }
  const openGapAlerts = alerts.value.filter((a) => a.state !== 'closed' && a.category === 'liquidity_gap')
  if (openGapAlerts.length) {
    list.push({ kind: 'liquidity', level: openGapAlerts.some((a) => a.severity === 'high') ? 'high' : 'medium', text: `${openGapAlerts.length} 条流动性缺口预警未关闭` })
  }
  const pendingReviews = reviews.value.filter((r) => r.state === 'pending')
  if (pendingReviews.length) {
    // FEAT-20261024-30（R23 §6.2）：SAA 与估值业务口径区分（复核池含两类来源）
    const pendingSaa = pendingReviews.filter((r) => r.source_type === 'saa').length
    const pendingVal = pendingReviews.length - pendingSaa
    const parts = []
    if (pendingVal) parts.push(`估值 ${pendingVal}`)
    if (pendingSaa) parts.push(`配置 ${pendingSaa}`)
    list.push({ kind: 'valuation', level: 'medium', text: `${parts.join(' + ')} 项业务复核待专家处理（估值/战略配置）` })
  }
  return list
})

// R20/OVERVIEW-UNKNOWN：信号区状态机——聚合投影只消费三个依赖源的独立状态；
// "取数结束"不等于"核验成功"，任何必需来源失败/无权限/未完成都不得给安全结论。
// ready 仅在约束快照、预警、复核三源全部成功（含合法空清单）时成立。
const signalsState = computed(() => {
  if (!hasClient.value) return 'not_selected'
  const anyLoading = snapshotState.value === 'loading' || alertsState.value === 'loading' || reviewsState.value === 'loading' || snapshotState.value === 'idle' || reviewsState.value === 'idle'
  if (anyLoading) return 'loading'
  if (snapshotState.value === 'forbidden' || alertsState.value === 'forbidden' || reviewsState.value === 'forbidden') return 'forbidden'
  if (snapshotState.value === 'error' || alertsState.value === 'error' || reviewsState.value === 'error') return 'partial_error'
  return 'ready'
})

// 各源就绪标签：用于主决策区/证据区的"部分完成说明"（哪个源未核验、原因）
const sourceIssues = computed(() => {
  const items = []
  if (snapshotState.value === 'error') items.push({ key: 'snapshot', text: `约束快照加载失败（${snapshotError.value || '服务异常'}）` })
  if (snapshotState.value === 'forbidden') items.push({ key: 'snapshot', text: '约束快照无权限读取' })
  if (alertsState.value === 'error') items.push({ key: 'alerts', text: `预警加载失败（${alertsError.value || '服务异常'}）` })
  if (alertsState.value === 'forbidden') items.push({ key: 'alerts', text: '预警无权限读取（alert:read）' })
  if (reviewsState.value === 'error') items.push({ key: 'reviews', text: `复核清单加载失败（${reviewsError.value || '服务异常'}）` })
  if (reviewsState.value === 'forbidden') items.push({ key: 'reviews', text: '复核清单无权限读取' })
  return items
})

// 可见重试（R20 §4.3.5）
const retrying = ref(false)
async function retrySignals() {
  retrying.value = true
  try {
    await Promise.all([loadSignals(), loadAlerts()])
  } finally {
    retrying.value = false
  }
}

// 优先待办：未关闭预警 + 待复核（按优先级排序）
const todos = computed(() => {
  const items = []
  for (const a of alerts.value) {
    if (a.state === 'closed') continue
    items.push({ id: a.id, prio: a.severity === 'high' ? 1 : 2, text: `[预警·${severityLabel(a.severity)}] ${a.summary}`, to: '/liquidity' })
  }
  for (const r of reviews.value) {
    if (r.state !== 'pending') continue
    items.push({ id: r.id, prio: 2, text: `[复核] ${r.title}`, to: '/reviews' })
  }
  return items.sort((x, y) => x.prio - y.prio).slice(0, 8)
})

// REQ-0032@r2 三块指标卡（配置偏离 / 业务复核待办 / 现金缺口/月份）——R20/OVERVIEW-UNKNOWN：
// 每张卡只依据各自依赖源的请求状态判定（快照/复核清单/预警），取数失败/无权限/加载中
// 一律中性"未核验/无权限"呈现（level=unknown/forbidden），不以数组空等同请求成功，
// 不冒充复核质量正常（业务复核待办≠材料已核验）。
const metricCards = computed(() => {
  const snapReady = snapshotState.value === 'ok'
  const conflictCount = signals.value.filter((s) => s.kind === 'conflict').length
  const reviewsReady = reviewsState.value === 'ok'
  const pendingReviews = reviews.value.filter((r) => r.state === 'pending')
  const alertsReady = alertsState.value === 'ok' || alertsState.value === 'empty'
  const openGap = alerts.value.filter((a) => a.state !== 'closed' && a.category === 'liquidity_gap')
  return [
    {
      key: 'deviation', name: '配置偏离', to: '/allocation',
      main: !snapReady ? '—' : conflictCount ? `${conflictCount} 项` : '无冲突',
      note: snapshotState.value === 'loading' ? '约束快照读取中…'
        : snapshotState.value === 'forbidden' ? '无权限读取约束快照，暂不能评估'
          : snapshotState.value === 'error' ? `约束快照加载失败，暂不能评估（${snapshotError.value || '服务异常'}）`
            : conflictCount ? signals.value.filter((s) => s.kind === 'conflict')[0].text : '约束快照已核验：当前组合无超限',
      level: !snapReady ? (snapshotState.value === 'forbidden' ? 'forbidden' : 'unknown')
        : conflictCount ? 'risk' : 'stable',
    },
    {
      key: 'valuation', name: '业务复核待办', to: '/reviews',
      main: reviewsState.value === 'loading' ? '—'
        : !reviewsReady ? '未核验'
          : pendingReviews.length ? `${pendingReviews.length} 待复核` : '暂无待办',
      note: reviewsState.value === 'loading' ? '复核清单读取中…'
        : reviewsState.value === 'forbidden' ? '无权限读取复核清单'
          : reviewsState.value === 'error' ? `复核清单加载失败（${reviewsError.value || '服务异常'}）`
            : pendingReviews.length
              ? `${reviews.value.filter((r) => r.state === 'frozen').length} 已冻结 · 共 ${reviews.value.length} 项`
              : '无待办复核记录（空清单=无待办，非复核质量结论）；从另类估值页或战略配置页发起',
      level: !reviewsReady ? (reviewsState.value === 'forbidden' ? 'forbidden' : 'unknown')
        : pendingReviews.length ? 'warn' : 'stable',
    },
    {
      key: 'gap', name: '现金缺口/月份', to: '/liquidity',
      main: !hasClient.value ? '—' : !alertsReady ? '未核验' : openGap.length ? `${openGap.length} 未关闭` : '无预警',
      note: !hasClient.value ? '选择客户后按其预警汇总'
        : alertsState.value === 'loading' ? '预警读取中…'
          : alertsState.value === 'forbidden' ? '预警无权限读取（alert:read）'
            : alertsState.value === 'error' ? `预警加载失败（${alertsError.value || '服务异常'}）`
              : openGap.length
                ? `最严重 ${severityLabel(openGap[0].severity)} · ${openGap[0].summary.slice(0, 40)}`
                : '数据截止时点无未关闭预警',
      level: !alertsReady ? (alertsState.value === 'forbidden' ? 'forbidden' : 'unknown')
        : openGap.some((a) => a.severity === 'high') ? 'risk' : openGap.length ? 'warn' : 'stable',
    },
  ]
})

const REVIEW_STATE_LABEL = { pending: '待决策', revised: '已决策待冻结', frozen: '已冻结', rejected: '已拒绝' }
// 四块证据状态：估值复核 / 战略配置 / 流动性 / 报告发布——R20/OVERVIEW-UNKNOWN：
// 各块按各自来源状态呈现（失败/无权限→未核验说明，不冒充"未建立"空态或"已核验"）
const evidenceBlocks = computed(() => [
  {
    key: 'valuation', name: '业务复核（估值+配置）', to: '/reviews',
    main: reviewsState.value !== 'ok' ? '未核验' : reviews.value.length ? `${reviews.value.filter((r) => r.state === 'frozen').length}/${reviews.value.length} 已冻结` : '未建立',
    note: reviewsState.value === 'loading' ? '复核清单读取中…'
      : reviewsState.value === 'forbidden' ? '无权限读取复核清单'
        : reviewsState.value === 'error' ? `复核清单加载失败（${reviewsError.value || '服务异常'}）`
          : reviews.value.length
            ? Object.entries(REVIEW_STATE_LABEL).filter(([k]) => reviews.value.some((r) => r.state === k)).map(([k, v]) => `${v} ${reviews.value.filter((r) => r.state === k).length}`).join(' · ')
            : '无复核记录；从另类估值页（估值）或战略配置页（配置候选送审）发起',
  },
  // R05 §5：接口可用不等于业务证据——SAA 未产出方案时显示未建立，不说"引擎就绪"
  { key: 'saa', name: '战略配置', to: '/allocation', main: '未产出方案', note: '尚未为该客户运行求解；到战略配置页运行（结果身份随客户绑定）' },
  {
    key: 'liquidity', name: '流动性', to: '/liquidity',
    main: !hasClient.value ? '未选择客户' : alertsState.value !== 'ok' && alertsState.value !== 'empty' ? '未核验' : alerts.value.length ? `${alerts.value.filter((a) => a.state !== 'closed').length} 未关闭` : '无预警',
    note: !hasClient.value ? '选择客户后按其预警汇总'
      : alertsState.value === 'loading' ? '预警读取中…'
        : alertsState.value === 'forbidden' ? '预警无权限读取（alert:read）'
          : alertsState.value === 'error' ? `预警加载失败（${alertsError.value || '服务异常'}）`
            : alerts.value.length ? `共 ${alerts.value.length} 条记录` : '数据截止时点无预警',
  },
  {
    key: 'reports', name: '报告发布', to: '/reports',
    main: reportsState.value !== 'ok' ? '未核验' : reports.value.length ? `${reports.value.filter((r) => r.state === 'published').length}/${reports.value.length} 已发布` : '未建立',
    note: reportsState.value === 'loading' ? '报告清单读取中…'
      : reportsState.value === 'error' ? '报告清单加载失败，暂不能汇总'
        : reports.value.length ? `共 ${reports.value.length} 份（含草稿）` : '从报告页创建',
  },
])
</script>

<template>
  <div class="pba-page">
    <!-- 页标题：eyebrow + 衬线标题 + 一句业务问题（REQ-0032@r2） -->
    <header class="page-heading">
      <div>
        <div class="pba-eyebrow">DECISION COCKPIT</div>
        <h1 class="pba-h1">决策驾驶舱</h1>
        <p class="pba-sub">当前客户需要什么决定、依据是什么、下一步做什么——按事实汇总，不派生评分。</p>
      </div>
      <span class="pba-chip pba-chip-gold">{{ auth.role || '—' }}</span>
    </header>

    <!-- 未选客户：显式空态（各分析页仍可独立试算） -->
    <section v-if="!hasClient" class="pba-card">
      <StateBox v-if="ws.loadError" state="error" title="客户清单加载失败" :detail="ws.loadError" />
      <StateBox v-else state="empty" detail="从顶部选择客户开始工作；未选择时各分析页为独立试算" />
    </section>

    <template v-else>
      <!-- 1. 客户事实条（REQ-0032@r2：客户名称/合成或真实/截止时点 + 资产与画像事实） -->
      <div class="pba-facts">
        <div>
          <small>客户</small>
          <strong>{{ client?.display_name || ws.currentId }}</strong>
        </div>
        <div>
          <small>数据模式</small>
          <strong>{{ dataModeLabel || '—' }}</strong>
        </div>
        <div>
          <small>信息截止</small>
          <strong>{{ ws.cutoff ? fmtDateTime(ws.cutoff) : '—' }}</strong>
        </div>
        <div>
          <small>投资期限</small>
          <strong>{{ profile?.horizon_months != null ? `${profile.horizon_months} 个月` : '—' }}</strong>
        </div>
        <div>
          <small>风险偏好</small>
          <strong>{{ profile?.risk_preferences?.value || '—' }}</strong>
        </div>
        <div>
          <small>现金需求</small>
          <strong>{{ profile?.liquidity_needs?.value || '—' }}</strong>
        </div>
        <div>
          <small>待确认项</small>
          <strong>{{ profile ? (profile.goals || []).filter((g) => g.status === 'user_stated').length + (profile.restrictions || []).filter((r) => r.status === 'user_stated').length || 0 : '—' }}</strong>
        </div>
      </div>

      <!-- 2. 三块指标卡（配置偏离 / 业务复核待办 / 现金缺口/月份） -->
      <div class="metrics-grid">
        <router-link v-for="m in metricCards" :key="m.key" :to="m.to" class="metric-card">
          <div class="metric-top">
            <span>{{ m.name }}</span>
            <span class="pba-chip" :class="m.level === 'risk' ? 'pba-chip-risk' : m.level === 'warn' ? 'pba-chip-warn' : m.level === 'forbidden' ? 'pba-chip-muted' : m.level === 'unknown' ? 'pba-chip-muted' : 'pba-chip-stable'">
              {{ m.level === 'risk' ? '需处理' : m.level === 'warn' ? '关注' : m.level === 'forbidden' ? '无权限' : m.level === 'unknown' ? '未核验' : '正常' }}
            </span>
          </div>
          <strong class="num">{{ m.main }}</strong>
          <small>{{ m.note }}</small>
        </router-link>
      </div>

      <!-- 3. 本次决策卡（主） + 优先待办（次）——左右主次布局 -->
      <div class="hero-grid">
        <section class="pba-decision decision-panel" data-testid="decision-line">
          <div class="pba-eyebrow">本次决策</div>
          <template v-if="signalsState === 'loading'">
            <h2 class="pba-h2">信号核验中…</h2>
            <p class="decision-copy">约束快照/预警/复核取数未完成，完成后给出当前状态与最优先行动。</p>
          </template>
          <template v-else-if="signalsState === 'forbidden'">
            <h2 class="pba-h2">部分信号无权限核验</h2>
            <p class="decision-copy">当前角色对部分数据源无读取权限，不能给出完整安全结论；可核验部分已在各卡片单独标注。</p>
            <div class="action-chips">
              <span v-for="s in sourceIssues" :key="s.key"><i class="down">●</i>{{ s.text }}</span>
            </div>
          </template>
          <template v-else-if="signalsState === 'partial_error'">
            <h2 class="pba-h2">信号核验未完成</h2>
            <p class="decision-copy">部分数据源加载失败，不能给出完整安全结论；失败来源与原因如下，可重试。</p>
            <div class="action-chips">
              <span v-for="s in sourceIssues" :key="s.key"><i class="down">●</i>{{ s.text }}</span>
            </div>
            <div class="decision-actions decision-actions-left">
              <button class="pba-btn pba-btn-gold" :disabled="retrying" @click="retrySignals">{{ retrying ? '重新核验中…' : '重新核验失败来源' }}</button>
            </div>
          </template>
          <template v-else-if="signals.length">
            <h2 class="pba-h2">{{ signals[0].text }}</h2>
            <p class="decision-copy">
              已核验约束、流动性与复核信号{{ signals.length > 1 ? `，另有 ${signals.length - 1} 项待处理` : '' }}。
              处置动作在各场景页完成，依据可追溯到客户与资料截止时点。
            </p>
            <div class="action-chips">
              <span v-for="(s, i) in signals.slice(0, 4)" :key="i"><i :class="{ down: s.level === 'high' }">●</i>{{ s.text }}</span>
            </div>
          </template>
          <!-- R20 §4.1：全清文案显式挂 ready 守卫——仅三源全部成功且无信号时出现 -->
          <template v-else-if="signalsState === 'ready'">
            <h2 class="pba-h2">无未处置信号</h2>
            <p class="decision-copy">已核验约束、流动性、复核：当前数据下无冲突、未关闭预警或待复核估值。</p>
          </template>
          <div class="decision-actions">
            <router-link v-if="signals.length" class="pba-btn pba-btn-gold" :to="todos[0]?.to || '/liquidity'">
              优先处理：{{ todos[0]?.text || '查看信号' }}
            </router-link>
          </div>
        </section>

        <section class="pba-card todo-side">
          <h3 class="pba-h3">优先待办</h3>
          <StateBox v-if="signalsState === 'loading'" state="loading" title="待办" />
          <!-- R21/partial-todo：部分数据源失败/无权限时，失败提示与成功来源的已知待办
               必须同时渲染（v-else-if 互斥会吞掉可核验待办）；成功空集的空态仅在
               三源全部成功的 ready 状态下显示，不冒充失败下的完整结论 -->
          <template v-else>
            <StateBox
              v-if="signalsState === 'partial_error' || signalsState === 'forbidden'"
              state="partial"
              title="待办未完整"
              :detail="todos.length ? '部分数据源失败/无权限，以下仅列出可核验待办（来自成功来源）' : '部分数据源失败/无权限，且成功来源暂无可核验的待办'"
            />
            <StateBox v-if="signalsState === 'ready' && !todos.length" state="empty" title="当前无待办" detail="未关闭预警与待复核均为空" />
            <ul v-if="todos.length" class="todo-list">
              <li v-for="t in todos" :key="t.id">
                <router-link :to="t.to" class="todo-link"><i>›</i>{{ t.text }}</router-link>
              </li>
            </ul>
          </template>
        </section>
      </div>

      <!-- 4. 待办风险预警：只读列表，处置动作在各场景页完成 -->
      <section class="pba-card">
        <h3 class="pba-h3">待办风险预警</h3>
        <StateBox v-if="alertsState === 'loading'" state="loading" title="预警" />
        <StateBox v-else-if="alertsState === 'error'" state="error" title="预警加载失败" :detail="alertsError" />
        <StateBox v-else-if="alertsState === 'forbidden'" state="forbidden" title="预警" detail="当前角色无预警读取权限（alert:read）" />
        <StateBox v-else-if="alertsState === 'empty'" state="empty" title="无待处理预警" detail="该客户在数据截止时点无未关闭预警" />
        <ul v-else-if="alertsState === 'ok'" class="alert-list">
          <li v-for="a in alerts" :key="a.id" class="alert" :class="a.severity === 'high' ? 'sev-high' : 'sev-other'">
            <div class="a-head">
              <span class="sev-badge" :class="a.severity === 'high' ? 'sev-high' : 'sev-other'">{{ severityLabel(a.severity) }}</span>
              <span class="a-state">{{ alertStateLabel(a.state) }}</span>
              <span class="a-cat">{{ keyLabel(a.category) }}</span>
              <span class="a-cutoff">数据截至 {{ fmtDateTime(a.data_cutoff) }}</span>
            </div>
            <div class="a-summary">{{ a.summary }}</div>
            <div class="a-meta">规则 {{ a.rule_version || '—' }}<template v-if="a.evidence_ref"> · 证据 {{ a.evidence_ref }}</template><template v-if="a.owner"> · 负责人 {{ a.owner }}</template></div>
          </li>
        </ul>
        <StateBox v-else state="loading" title="预警" />
      </section>

      <!-- 5. 客户决策摘要：全部为画像原始字段 + 核验状态（折叠，不占首屏） -->
      <details class="pba-card profile-details">
        <summary>客户决策摘要（画像原始字段）</summary>
        <StateBox v-if="!profile" state="empty" title="客户画像" detail="该客户画像资料未建立，无法展示决策要素" />
        <div v-else class="fields">
          <div class="field span-2">
            <div class="f-label">目标</div>
            <ul v-if="profile.goals?.length" class="f-list">
              <li v-for="(g, i) in profile.goals" :key="i" class="f-item">
                <span class="f-key">{{ keyLabel(g.key) }}</span>
                <span class="f-value">{{ goalText(g) }}</span>
                <span v-if="g.status" class="st-badge" :class="`st-${g.status}`">{{ statusLabel(g.status) }}</span>
              </li>
            </ul>
            <div v-else class="f-value">—</div>
          </div>
          <div class="field">
            <div class="f-label">风险承受</div>
            <div class="f-body">
              <span class="f-value">{{ profile.risk_capacity?.value || '—' }}</span>
              <span v-if="profile.risk_capacity?.status" class="st-badge" :class="`st-${profile.risk_capacity.status}`">{{ statusLabel(profile.risk_capacity.status) }}</span>
            </div>
          </div>
          <div class="field">
            <div class="f-label">流动性需求</div>
            <div class="f-body">
              <span class="f-value">{{ profile.liquidity_needs?.value || '—' }}</span>
              <span v-if="profile.liquidity_needs?.status" class="st-badge" :class="`st-${profile.liquidity_needs.status}`">{{ statusLabel(profile.liquidity_needs.status) }}</span>
            </div>
          </div>
          <div class="field span-2">
            <div class="f-label">限制条款</div>
            <ul v-if="profile.restrictions?.length" class="f-list">
              <li v-for="(r, i) in profile.restrictions" :key="i" class="f-item">
                <span class="f-key">{{ keyLabel(r.key) }}</span>
                <span class="f-value">{{ r.value ?? '—' }}</span>
                <span v-if="r.status" class="st-badge" :class="`st-${r.status}`">{{ statusLabel(r.status) }}</span>
              </li>
            </ul>
            <div v-else class="f-value">—</div>
          </div>
        </div>
      </details>
    </template>

    <!-- 6. 四块业务证据（估值复核 / 战略配置 / 流动性 / 报告发布）+ 业务增量证据 -->
    <section class="pba-card">
      <h3 class="pba-h3">业务证据</h3>
      <div class="ev-grid">
        <router-link v-for="b in evidenceBlocks" :key="b.key" :to="b.to" class="ev">
          <span class="ev-name">{{ b.name }}</span>
          <span class="ev-main num">{{ b.main }}</span>
          <span class="ev-note">{{ b.note }}</span>
        </router-link>
      </div>
      <!-- REQ-0032@r2：四类业务增量证据（配对案例/风险核验/专家前后/真实人力时间）N/A+缺项+采集入口 -->
      <div class="biz-evidence">
        <div class="biz-ev">
          <span class="ev-name">配对案例（B0/B4）</span>
          <span class="ev-main">N/A</span>
          <span class="ev-note">真实配对对比尚未建立（M3/M4 外部条件）</span>
          <router-link class="pba-link" to="/evaluation">采集入口：评测治理 →</router-link>
        </div>
        <div class="biz-ev">
          <span class="ev-name">风险核验</span>
          <span class="ev-main">{{ !hasClient ? '—' : signalsState === 'ready' ? '已核验' : signalsState === 'loading' ? '核验中' : '未完成' }}</span>
          <span class="ev-note">{{ !hasClient ? '选择客户后核验' : signalsState === 'ready' ? '基于约束快照/预警/复核实时核验' : '部分数据源失败或无权限，结论不完整' }}</span>
        </div>
        <div class="biz-ev">
          <span class="ev-name">专家前后</span>
          <span class="ev-main">{{ reviews.length ? `${reviews.filter((r) => r.state !== 'pending').length}/${reviews.length}` : 'N/A' }}</span>
          <span class="ev-note">{{ reviews.length ? '已决策/全部复核' : '无专家决策记录' }}</span>
        </div>
        <div class="biz-ev">
          <span class="ev-name">真实人力时间</span>
          <span class="ev-main">N/A</span>
          <span class="ev-note">计时五分项未采集；入口在评测治理 → 配对采集</span>
          <router-link class="pba-link" to="/evaluation">去采集 →</router-link>
        </div>
      </div>
      <StateBox state="not_established" title="B0/B4 真实配对对比"
        detail="B0/B4 效果证据尚未建立（M3/M4 外部条件）；采集入口见评测治理页" />
    </section>

    <!-- 7. 场景入口（次级）：一行紧凑链接 -->
    <nav class="pba-card entries">
      <span class="e-label">场景入口</span>
      <router-link v-for="e in ENTRIES" :key="e.path" :to="e.path" class="e-link">{{ e.label }}</router-link>
    </nav>

    <details class="tech">
      <summary>技术详情</summary>
      <div>确定性引擎版本：见各分析页输出 · 事件协议：AG-UI over SSE · 运行时：openjiuwen DeepAgent</div>
    </details>
  </div>
</template>

<style scoped>
/* REQ-0032@r2：历史布局节奏——指标卡 3 列、决策主次 1.55:1、事实条横向 */
.page-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; }

.metrics-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--pba-card-gap); }
.metric-card {
  min-height: 130px; padding: 16px; border-radius: var(--pba-radius);
  background: var(--pba-panel); border: 1px solid var(--pba-line);
  box-shadow: var(--pba-shadow-sm);
  display: flex; flex-direction: column; gap: 6px; text-decoration: none; min-width: 0;
  transition: .18s ease;
}
.metric-card:hover { border-color: #9FC7BA; transform: translateY(-1px); }
.metric-top { display: flex; justify-content: space-between; align-items: center; color: var(--pba-muted); font-size: 12px; }
.metric-card > strong { font-family: var(--pba-font-title); font-size: 28px; font-weight: 600; color: var(--pba-ink); }
.metric-card small { font-size: 11px; color: var(--pba-muted); line-height: 1.5; overflow-wrap: anywhere; }

/* 决策主次区 */
.hero-grid { display: grid; grid-template-columns: 1.55fr 1fr; gap: var(--pba-card-gap); }
.decision-panel { padding: 22px; display: flex; flex-direction: column; gap: 8px; }
.decision-copy { margin: 0; max-width: 640px; color: rgba(245, 250, 248, .75); font-size: 12px; line-height: 1.7; }
.action-chips { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 4px; }
.action-chips span { padding: 6px 10px; border-radius: 7px; background: rgba(255, 255, 255, .08); font-size: 11px; color: rgba(245, 250, 248, .85); }
.action-chips i { margin-right: 6px; color: #7DE0BC; font-style: normal; }
.action-chips i.down { color: #F0A69E; }
.decision-actions { display: flex; justify-content: flex-end; margin-top: auto; padding-top: 10px; }
.decision-actions-left { justify-content: flex-start; margin-top: 10px; padding-top: 0; }

.todo-side { display: flex; flex-direction: column; gap: 8px; }
.todo-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 5px; overflow-y: auto; max-height: 260px; }
.todo-link { display: flex; align-items: baseline; gap: 6px; font-size: 13px; color: var(--pba-emerald); text-decoration: none; border-bottom: 1px dashed #9FC7BA; padding: 3px 0; }
.todo-link:hover { border-bottom-style: solid; }
.todo-link i { font-style: normal; color: var(--pba-gold); }

/* 画像折叠摘要 */
.profile-details summary { cursor: pointer; font-size: 13px; font-weight: 700; color: var(--pba-ink); }
.fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px 12px; margin-top: 12px; }
.field { min-width: 0; background: #FAFBF9; border: 1px solid var(--pba-line); border-radius: 8px; padding: 10px 12px; }
.span-2 { grid-column: span 2; }
.f-label { font-size: 12px; color: var(--pba-muted); margin-bottom: 5px; }
.f-body { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; min-width: 0; }
.f-value { font-size: 13px; color: var(--pba-ink); word-break: break-word; }
.f-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 5px; }
.f-item { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; min-width: 0; }
.f-key { font-size: 11px; color: var(--pba-muted); white-space: nowrap; }
.st-badge { font-size: 11px; padding: 1px 7px; border-radius: 8px; background: #EEF1EE; color: var(--pba-muted); white-space: nowrap; }
.st-badge.st-confirmed { background: var(--pba-emerald-soft); color: var(--pba-emerald); }
.st-badge.st-user_stated { background: var(--pba-gold-soft); color: #8A6D2A; }

/* 待办预警：high 红边、其他黄边；只读不跳转 */
.alert-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 10px; }
.alert { border: 1px solid var(--pba-line); border-left-width: 3px; border-radius: 8px; padding: 10px 12px; min-width: 0; }
.alert.sev-high { border-left-color: var(--pba-red); background: var(--pba-red-soft); }
.alert.sev-other { border-left-color: var(--pba-gold); background: var(--pba-gold-soft); }
.a-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.sev-badge { font-size: 11px; font-weight: 700; padding: 1px 8px; border-radius: 8px; white-space: nowrap; }
.sev-badge.sev-high { background: #F7E1DE; color: var(--pba-red); }
.sev-badge.sev-other { background: #F8ECD0; color: #8A6D2A; }
.a-state { color: var(--pba-ink); font-weight: 600; font-size: 12px; white-space: nowrap; }
.a-cat { color: var(--pba-muted); font-size: 11px; }
.a-cutoff { color: var(--pba-muted); font-size: 11px; margin-left: auto; white-space: nowrap; }
.a-summary { margin-top: 6px; font-size: 13px; color: var(--pba-ink); }
.a-meta { margin-top: 4px; font-size: 11px; color: var(--pba-muted); }

/* 证据区 */
.ev-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin-bottom: 14px; }
.ev, .biz-ev { display: flex; flex-direction: column; gap: 4px; border: 1px solid var(--pba-line); border-radius: 10px; padding: 10px 12px; text-decoration: none; background: #FAFBF9; min-width: 0; }
.ev:hover { border-color: var(--pba-emerald); }
.ev-name, .biz-ev .ev-name { font-size: 12px; color: var(--pba-muted); }
.ev-main, .biz-ev .ev-main { font-size: 16px; font-weight: 700; color: var(--pba-ink); }
.ev-note, .biz-ev .ev-note { font-size: 11px; color: var(--pba-muted); overflow-wrap: anywhere; }
.biz-evidence { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin-bottom: 14px; }

/* 场景入口 */
.entries { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 14px; padding: 12px 18px; }
.e-label { font-size: 12px; color: var(--pba-muted); white-space: nowrap; }
.e-link { font-size: 13px; color: var(--pba-emerald); text-decoration: none; border-bottom: 1px dashed #9FC7BA; padding-bottom: 1px; white-space: nowrap; }
.e-link:hover { border-bottom-style: solid; }

.tech { font-size: 12px; color: var(--pba-muted); }

@media (max-width: 1180px) {
  .hero-grid { grid-template-columns: 1fr; }
  .metrics-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 900px) {
  .ev-grid, .biz-evidence { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .pba-facts { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .pba-facts > div { border-bottom: 1px solid var(--pba-line); }
}
@media (max-width: 640px) {
  .metrics-grid { grid-template-columns: 1fr; }
  .ev-grid, .biz-evidence { grid-template-columns: 1fr; }
  .fields { grid-template-columns: 1fr; }
  .span-2 { grid-column: span 1; }
}
</style>
