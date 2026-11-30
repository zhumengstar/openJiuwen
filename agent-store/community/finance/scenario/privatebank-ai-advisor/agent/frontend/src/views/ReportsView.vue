<script setup>
// FEAT-20261017-10 R02/UX10：报告与发布工作台。
// reviewer→技术复核、expert→专家复核/冻结、publisher→发布与撤销，admin 全链演示。
// 门禁说明：按钮可用性按角色镜像预判（与后端 TRANSITION_ROLES 同步）；
// 后端证据门禁（pilot 证据、demo 水印、formal not_established）如实以 forbidden 态显示，不伪造发布成功。
// FEAT-20261023-24（REQ-0031@r2 / CR §5.7）：品牌化改版——列表业务名称
// （类型中文+客户）为主、ID/hash 次级可复制；详情主区材料预览（原值/专家改值
// 差异）+ 侧区发布预检与缺失项分列；结论面板明确 report_id/修订。业务数据流、
// selectionEpoch 代际守卫、行状态消费 qualification_status 全部不变。
// 探针约束（probe_r17_qual_consumer.mjs）：本 script 仅用 ref/computed/onMounted，
// open/loadQualification 句柄与模板行状态字面量不得移除。
import { computed, onMounted, ref } from 'vue'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'
import StateBox from '../components/StateBox.vue'
import { fmtDateTime } from '../lib/format'

const auth = useAuthStore()
const items = ref([])
const loadState = ref('loading')
const loadError = ref('')
const selected = ref(null) // 详情
const detailError = ref('')
const actionMsg = ref('')
const actionErr = ref('')
const reason = ref('')

const STATE_LABEL = {
  draft: '草稿（待技术复核）',
  tech_review: '技术复核中',
  expert_review: '专家复核中',
  frozen: '已冻结（待发布）',
  published: '已发布',
  retracted: '已撤销',
}
const NEXT = { draft: ['tech_review'], tech_review: ['draft', 'expert_review'], expert_review: ['draft', 'frozen'], frozen: ['published', 'retracted'], published: ['retracted'], retracted: [] }
const EDGE_ROLES = {
  'draft->tech_review': ['admin', 'reviewer'],
  'tech_review->draft': ['admin', 'reviewer'],
  'tech_review->expert_review': ['admin', 'expert'],
  'expert_review->draft': ['admin', 'expert'],
  'expert_review->frozen': ['admin', 'expert'],
  'frozen->published': ['publisher'],
  'frozen->retracted': ['admin', 'publisher'],
  'published->retracted': ['admin', 'publisher'],
}
const NEXT_LABEL = { tech_review: '提交技术复核', draft: '退回草稿', expert_review: '提交专家复核', frozen: '冻结（固化 hash）', published: '发布', retracted: '撤销' }
const ROLE_GUIDE = {
  publisher: '发布员工作台：冻结（frozen）报告在此预览、发布或撤销；发布 demo 报告必须带非正式水印。',
  reviewer: '复核员工作台：草稿报告可提交技术复核或退回。',
  expert: '专家工作台：技术复核通过的报告可提交专家复核、退回或冻结固化。',
  admin: '管理员可走全链演示；正式效果报告发布受证据门禁（not_established）限制。',
}

// FEAT-20261023-24（REQ-0031@r2 / CR §5.7）：类型中文——列表行业务名称
// FEAT-37（R26 §4.4a）：优先服务端补列 business_title（绑定复核标题），
// 无绑定回退类型+客户组合，不虚构业务标题
const TYPE_ZH = { demo: '演示报告', tech_eval: '技术评估报告', pilot: '试点效果报告', formal: '正式效果报告' }
function reportTitle(r) {
  if (r?.business_title) return r.business_title
  const t = TYPE_ZH[r?.report_type] || r?.report_type || '报告'
  return r?.client_id ? `${t} · 客户 ${r.client_id}` : t
}
// ID/hash 次级可复制：点击复制（剪贴板不可用时静默忽略，不阻塞浏览）
async function copyText(text) {
  try { await navigator.clipboard.writeText(text); actionMsg.value = `已复制：${text}` } catch { /* 忽略 */ }
}

const stateFilter = ref('')
// 各角色默认聚焦自己可操作的阶段（不隐藏其他状态，可自行切换）
const DEFAULT_FILTER = { publisher: 'frozen', reviewer: 'draft', expert: 'tech_review', admin: '' }
const filtered = computed(() => (stateFilter.value === '' ? items.value : items.value.filter((r) => r.state === stateFilter.value)))

async function load() {
  loadState.value = 'loading'
  loadError.value = ''
  try {
    const r = await api.get('/api/reports')
    items.value = r.items || []
    loadState.value = items.value.length ? 'ok' : 'empty'
  } catch (e) {
    loadError.value = e.message || '报告清单加载失败'
    loadState.value = 'error'
  }
}

// R17 §4：详情与资格预检绑定同一 selectionEpoch——报告切换递增代际，
// 旧请求（详情/资格/异常/finally）一律不得回写当前投影，防止迟到的
// 旧报告资格结果覆盖新选中报告（错误绿灯/错误缺项）。
let selectionEpoch = 0
const qualError = ref('')

async function open(id) {
  const epoch = ++selectionEpoch
  detailError.value = ''
  actionMsg.value = ''
  actionErr.value = ''
  qualification.value = null
  qualLoading.value = false
  qualError.value = ''
  try {
    const r = await api.get(`/api/reports/${id}`)
    if (epoch !== selectionEpoch) return // 已切换到其他报告，丢弃迟到详情
    selected.value = r
    // R16 §4.3-5/§6.2：发布前只读资格预检——pilot/formal 打开详情即拉取服务端
    // 逐指标资格（与发布守卫同一判定），缺项逐条可见，不点发布才发现门禁细节
    if (selected.value.report_type === 'pilot' || selected.value.report_type === 'formal') {
      loadQualification(id, epoch)
    }
  } catch (e) {
    if (epoch !== selectionEpoch) return
    detailError.value = e.message || '报告详情加载失败'
  }
}

// ---- R16 §4.3-5：只读发布资格预检（pilot/formal 详情共用）----
const qualification = ref(null)
const qualLoading = ref(false)
const RULE_STATUS_CN = {
  supported_threshold: '结构化阈值（可机读执行）',
  unsupported_text_criteria: '无结构化阈值（文本准则不可机读 → unsupported）',
  legacy_default_direction: '旧协议缺省方向规则（版本化兼容）',
}
async function loadQualification(id, epoch = selectionEpoch) {
  qualLoading.value = true
  qualError.value = ''
  try {
    const r = await api.get(`/api/reports/${id}/qualification`)
    // R17 §4：双重校验——代际一致 + report_id 一致，旧请求结果不回写
    if (epoch !== selectionEpoch || r?.report_id !== id) return
    qualification.value = r
  } catch (e) {
    if (epoch !== selectionEpoch) return
    qualification.value = null // 预检失败不阻塞详情查看；发布仍以后端 403 为权威
    qualError.value = e.message || '发布资格预检加载失败'
  } finally {
    if (epoch === selectionEpoch) qualLoading.value = false
  }
}

function canEdge(edge) {
  return (EDGE_ROLES[edge] || []).includes(auth.role)
}

// R17 §5：行样式消费服务端行状态——failed/unknown/unsupported 均非 passed，
// 不再以 failure 字段缺失推定通过
function qualRowClass(m) {
  const s = m.qualification_status
  if (s === 'passed') return ''
  if (s === 'unsupported') return 'warn'
  return 'bad'
}

function edgeDisabledNote(r, to) {
  const edge = `${r.state}->${to}`
  if (!canEdge(edge)) return `需要角色：${(EDGE_ROLES[edge] || []).join('/') || '无'}`
  if (to === 'published') {
    // FEAT-37（R26 §4.4b）：预检已知缺项 → 发布按钮禁用并说明——UI 禁用是引导，
    // 服务端 403 门禁仍是权威；预检失败（qualError）不冒充"可发布"
    if (r.report_type === 'formal') return '正式效果报告发布需批准协议+真实Pair+统计判定（当前 not_established）'
    if (r.report_type === 'pilot') {
      if (qualBlocked.value) return `发布资格预检已知缺项（${qualification.value?.gate_errors?.length || 0} 条，见右侧预检面板），发布将被服务端拒绝`
      if (qualError.value) return `发布资格预检加载失败：${qualError.value}（可重试预检；服务端 403 门禁为权威）`
      return '试点报告发布需批准协议+真实有效配对+独立统计判定'
    }
    if (r.report_type === 'demo' && !(r.payload && r.payload.non_official_watermark)) return 'demo 报告 payload 缺少 non_official_watermark 非正式水印'
  }
  return ''
}

// FEAT-37（R26 §4.4b）：预检已知缺项判定——pilot/formal 且 publish_gate=blocked
const qualBlocked = computed(() => qualification.value?.publish_gate === 'blocked')
const publishBlocked = computed(() => qualBlocked.value || !!qualError.value)

async function transition(to) {
  if (!selected.value) return
  actionMsg.value = ''
  actionErr.value = ''
  try {
    await api.post(`/api/reports/${selected.value.id}/transitions`, { to_state: to, reason: reason.value || '' })
    actionMsg.value = `已执行：${STATE_LABEL[selected.value.state]} → ${STATE_LABEL[to]}`
    reason.value = ''
    await load()
    await open(selected.value.id)
  } catch (e) {
    actionErr.value = e.message || '操作失败'
  }
}

const createType = ref('demo')
const createWatermark = ref(true)
const createMsg = ref('')
const createErr = ref('')

async function createDemo() {
  createMsg.value = ''
  createErr.value = ''
  const payload = createType.value === 'demo' && createWatermark.value ? { non_official_watermark: true, note: '演示报告（受控演示，不冒充正式效果）' } : {}
  try {
    const r = await api.post('/api/reports', { report_type: createType.value, payload })
    createMsg.value = `已创建 ${r.report.id}（${r.report.state}）`
    await load()
  } catch (e) {
    createErr.value = e.message || '创建失败'
  }
}

// ---- R03/F09：结构化预览（不再只 JSON.stringify）与从冻结材料创建 ----
// R06 §4.3：预览消费 effective_outputs（服务端生成的有效采用值合同）——
// 引擎原值 → 专家调整后最终值；accept 显式展示"专家已原样确认"；
// 不再读旧 revision.revised_value（该字段已不再生产，读取会静默吞专家意见）
// FEAT-20261024-29（R22 §5 工作包2 / REQ-0033）：SAA 报告字段中文标签
const SAA_ASSET_CN = { cash: '现金', bond: '固收', equity: '权益', alternatives: '另类' }
const SAA_METRIC_CN = { expected_return: '预期收益', volatility: '波动率', cvar: 'CVaR', turnover: '换手率', transaction_cost: '交易成本' }
function saaFieldLabel(path) {
  // outputs.candidate_1.weights.cash → 候选 1 · 现金 权重
  const m = String(path || '').match(/^outputs\.candidate_(\d+)\.weights\.(.+)$/)
  if (m) return `候选 ${m[1]} · ${SAA_ASSET_CN[m[2]] || m[2]} 权重`
  const m2 = String(path || '').match(/^outputs\.candidate_(\d+)\.(.+)$/)
  if (m2) return `候选 ${m2[1]} · ${SAA_METRIC_CN[m2[2]] || m2[2]}`
  return path
}
const fmtPctOf = (v) => (v == null || !Number.isFinite(Number(v)) ? '—' : `${(Number(v) * 100).toFixed(2)}%`)
const payloadView = computed(() => {
  const p = selected.value?.payload
  if (!p || typeof p !== 'object') return []
  const rows = []
  const push = (label, value, cls = '') => rows.push({ label, value, cls })
  if (p.non_official_watermark) push('非正式水印', '携带（受控演示，不冒充正式效果）', 'wm')
  if (p.source === 'business_review') {
    push('材料来源', `业务复核 ${p.review_id}`)
    push('材料哈希', p.material_hash || '—', 'hash')
    const eo = p.effective_outputs || {}
    const dec = eo._decision || {}
    if (dec.decision === 'accept') push('专家决策', '原样确认（accept）：专家核验引擎结果无误，未调整数值', 'rev')
    else if (dec.decision === 'adjust') push('专家决策', `调整（adjust）：${dec.reason || '—'}`, 'rev')
    else if (dec.decision) push('专家决策', dec.decision, 'rev')
    const FIELD_CN = { weighted_central: '加权中心估值', range_low: '区间下界', range_high: '区间上界' }
    for (const [k, v] of Object.entries(eo)) {
      if (k === '_decision' || k === 'adopted_allocation' || !v || typeof v !== 'object') continue
      const label = FIELD_CN[k] || k
      if (v.adjusted) push(label, `引擎 ${v.engine} → 专家调整后 ${v.adopted}（最终采用值）`, 'rev')
      else push(label, String(v.adopted ?? v.engine))
    }
    // FEAT-20261024-30（R23/SAA-ADOPTED-OUTPUT）：SAA 最终采用方案——报告消费者
    // 统一读取服务端权威解析的 adopted_allocation（完整采用向量 + 复算指标 +
    // 约束校验状态），置顶"最终采用方案"区；引擎原始候选移入对照区（分区显示，
    // 不再在旧摘要旁加一行"最终采用"）。
    const adopted = eo.adopted_allocation
    if (adopted) {
      const wTxt = Object.entries(adopted.adopted_weights || {})
        .map(([a, v]) => `${SAA_ASSET_CN[a] || a} ${fmtPctOf(v)}`).join(' · ')
      const total = Object.values(adopted.adopted_weights || {}).reduce((s, v) => s + Number(v || 0), 0)
      push('最终采用方案', `${wTxt}（合计 ${fmtPctOf(total)}；选中 ${adopted.selected_candidate_id}）`, 'rev')
      const mt = adopted.metrics || {}
      const mtParts = []
      if (mt.expected_return != null) mtParts.push(`预期收益 ${fmtPctOf(mt.expected_return)}`)
      if (mt.volatility != null) mtParts.push(`波动率 ${fmtPctOf(mt.volatility)}`)
      if (mt.cvar != null) mtParts.push(`CVaR ${fmtPctOf(mt.cvar)}`)
      if (mt.turnover != null) mtParts.push(`换手 ${fmtPctOf(mt.turnover)}`)
      if (mt.transaction_cost != null) mtParts.push(`成本 ${fmtPctOf(mt.transaction_cost)}`)
      if (mtParts.length) push('采用方案指标（复算）', `${mtParts.join(' · ')}${adopted.metrics_status === 'partial_not_recomputed' ? '（部分指标未复算，未复算项不冒充调整后结果）' : ''}`, 'rev')
      if (adopted.constraint_check) {
        push('硬约束校验', adopted.constraint_check.passed ? '通过（引擎同口径校验）' : '未通过（不应出现在已冻结材料）', adopted.constraint_check.passed ? '' : 'rev')
      }
    }
    // FEAT-20261024-29：SAA 报告——候选方案摘要（同客户同截止可追溯链的落点）。
    // FEAT-30：作为"引擎原始候选（对照）"区显示，选中候选标注被采用。
    const sOut = p.snapshot?.outputs || {}
    const candIds = Object.keys(sOut).filter((k) => k.startsWith('candidate_')).sort((a, b) => Number(a.replace('candidate_', '')) - Number(b.replace('candidate_', '')))
    for (const cid of candIds) {
      const c = sOut[cid] || {}
      const w = c.weights || {}
      const wTxt = Object.entries(w).map(([a, v]) => `${SAA_ASSET_CN[a] || a} ${(Number(v) * 100).toFixed(1)}%`).join(' · ')
      const isAdopted = adopted?.selected_candidate_id === cid
      const adjTxt = adopted && isAdopted && !adopted.adjusted_assets?.length ? '' : adopted && isAdopted ? '（调整前）' : ''
      push(`引擎原始候选 ${cid.replace('candidate_', '')}${isAdopted ? '·已采用' : ''}`, `${wTxt}${adjTxt}（预期收益 ${fmtPctOf(c.expected_return)} · 波动率 ${fmtPctOf(c.volatility)} · CVaR ${fmtPctOf(c.cvar)}）`)
    }
    if (p.revision?.evidence_refs?.length) push('决策证据', p.revision.evidence_refs.join('；'))
    // 兼容旧数据（无 effective_outputs）：回退 snapshot 原值展示，不虚构调整
    if (!Object.keys(eo).length) {
      const o = p.snapshot?.outputs || {}
      if (o.weighted_central != null) push('加权中心估值', String(o.weighted_central))
      if (o.range_low != null && o.range_high != null) push('估值区间', `${o.range_low} – ${o.range_high}`)
    }
    if (dec.expert) push('审核专家', dec.expert)
    if (dec.at) push('决策时间', fmtDateTime(dec.at))
    if (p.snapshot?.engine_version) push('引擎版本', p.snapshot.engine_version)
  }
  if (p.note) push('备注', p.note)
  // 其余键原样平铺（不吞字段）
  const known = new Set(['non_official_watermark', 'source', 'review_id', 'material_hash', 'snapshot', 'revision', 'effective_outputs', 'note'])
  for (const [k, v] of Object.entries(p)) {
    if (!known.has(k)) push(k, typeof v === 'object' ? JSON.stringify(v) : String(v))
  }
  return rows
})

// 从冻结业务复核创建报告草稿（publisher/admin 可见入口；payload 引用冻结材料）
const frozenReviews = ref([])
const frozenLoaded = ref(false)
const pickReviewId = ref('')

async function loadFrozenReviews() {
  if (frozenLoaded.value) return
  try {
    const r = await api.get('/api/business-reviews?state=frozen')
    frozenReviews.value = r.items || []
    frozenLoaded.value = true
  } catch {
    frozenReviews.value = []
  }
}

async function createFromReview() {
  createMsg.value = ''
  createErr.value = ''
  const rv = frozenReviews.value.find((x) => x.id === pickReviewId.value)
  if (!rv) {
    createErr.value = '请先选择一份已冻结的业务复核材料'
    return
  }
  try {
    // payload 引用冻结材料快照与修订（material_hash 可对账）；demo 类型带非正式水印
    const payload = {
      source: 'business_review',
      review_id: rv.id,
      material_hash: rv.material_hash,
      snapshot: rv.material,
      revision: rv.revision,
      non_official_watermark: true,
      note: `基于业务复核 ${rv.id}（${rv.title}）`,
    }
    const r = await api.post('/api/reports', { report_type: 'demo', payload })
    createMsg.value = `已从冻结材料创建报告草稿 ${r.report.id}（payload 引用 material_hash=${rv.material_hash?.slice(0, 14)}…）`
    await load()
  } catch (e) {
    createErr.value = e.message || '创建失败'
  }
}

onMounted(() => {
  stateFilter.value = DEFAULT_FILTER[auth.role] ?? ''
  load()
})
</script>

<template>
  <div class="pba-page">
    <!-- 页头（REQ-0031@r2：业务标题主；角色工作台说明） -->
    <header class="page-head">
      <div>
        <div class="pba-eyebrow">Publication · 报告与发布</div>
        <h1 class="pba-h1">报告与发布</h1>
        <p class="pba-sub">{{ ROLE_GUIDE[auth.role] || '报告评审与发布工作台' }}</p>
      </div>
    </header>

    <div class="toolbar">
      <label>状态筛选
        <select v-model="stateFilter">
          <option value="">全部状态</option>
          <option v-for="(label, s) in STATE_LABEL" :key="s" :value="s">{{ label }}</option>
        </select>
      </label>
      <span class="count">{{ filtered.length }} 份</span>
      <button class="pba-btn pba-btn-secondary pba-btn-sm" @click="load">刷新</button>
    </div>

    <StateBox v-if="loadState === 'loading'" state="loading" />
    <StateBox v-else-if="loadState === 'error'" state="error" :detail="loadError" />
    <StateBox v-else-if="loadState === 'empty'" state="empty" detail="暂无报告；可先创建演示报告（demo，带非正式水印）走评审链" />

    <div v-if="items.length" class="cols">
      <!-- 列表：业务身份主——FEAT-37（R26 §4.4a）服务端补列 business_title/data_cutoff，
           绑定复核的行显示真实业务标题，无绑定回退类型+客户组合（不虚构）；ID/hash 次级可复制 -->
      <div class="list">
        <button
          v-for="r in filtered" :key="r.id" :class="['row', { sel: selected && selected.id === r.id }]"
          @click="open(r.id)"
        >
          <div class="rowhead">
            <b class="row-title">{{ reportTitle(r) }}</b>
            <span :class="['state', r.state]">{{ STATE_LABEL[r.state] || r.state }}</span>
          </div>
          <div class="rowmeta">
            <span v-if="r.business_title" class="biz">业务：{{ r.business_title }}</span>
            <span v-if="r.client_id">客户 {{ r.client_id }}</span>
            <span v-if="r.data_cutoff">数据截止 {{ r.data_cutoff }}</span>
            <span class="copyable" title="点击复制 ID" @click.stop="copyText(r.id)">ID {{ r.id }} ⧉</span>
            <span>修订 r{{ r.revision }}</span>
            <span v-if="r.payload_hash" class="copyable mono" title="点击复制完整 hash" @click.stop="copyText(r.payload_hash)">hash {{ r.payload_hash.slice(0, 14) }}… ⧉</span>
            <span>建 {{ fmtDateTime(r.created_at) }}</span>
          </div>
        </button>
      </div>

      <div v-if="selected" class="detail">
        <!-- 结论面板：业务名称主，report_id/修订明确标注（CR §5.7） -->
        <div class="d-head">
          <div class="d-title-group">
            <b class="d-title">{{ reportTitle(selected) }}</b>
            <span :class="['state', selected.state]">{{ STATE_LABEL[selected.state] || selected.state }}</span>
          </div>
          <div class="d-id-row">
            <button class="copyable mono" title="点击复制 report_id" @click="copyText(selected.id)">report_id {{ selected.id }} ⧉</button>
            <span>修订 r{{ selected.revision }}</span>
            <span v-if="selected.client_id">客户 {{ selected.client_id }}</span>
          </div>
        </div>
        <div class="meta">
          <span>类型：{{ TYPE_ZH[selected.report_type] || selected.report_type }}</span>
          <!-- FEAT-20261026-45（R30 §5 建议3）：新报告业务身份四要素——
               业务标题/客户/数据截止在详情 meta 区服务端权威展示（采用摘要见预览"最终采用方案"区） -->
          <span v-if="selected.business_title" class="biz">业务：{{ selected.business_title }}</span>
          <span v-if="selected.data_cutoff">数据截止 {{ selected.data_cutoff }}</span>
          <button v-if="selected.payload_hash" class="copyable mono" title="点击复制完整内容指纹" @click="copyText(selected.payload_hash)">内容指纹 {{ selected.payload_hash }} ⧉</button>
          <span v-if="selected.frozen_at">冻结：{{ fmtDateTime(selected.frozen_at) }}</span>
          <span v-if="selected.published_at">发布：{{ fmtDateTime(selected.published_at) }}</span>
          <span v-if="selected.retracted_at">撤销：{{ fmtDateTime(selected.retracted_at) }}</span>
        </div>

        <!-- 主区/侧区分列：主区材料预览（原值/专家改值差异）；侧区发布预检（CR §5.7） -->
        <div class="d-body">
          <div class="d-main">
            <!-- R03/F09：结构化预览——关键字段卡片化，不再只给一坨 JSON -->
            <div class="pv" data-testid="report-structured-preview">
              <div v-if="!payloadView.length" class="pv-empty">payload 为空（演示空报告）</div>
              <div v-for="(row, i) in payloadView" :key="i" class="pv-row" :class="row.cls">
                <span class="pv-label">{{ row.label }}</span>
                <span class="pv-value">{{ row.value }}</span>
              </div>
            </div>

            <details>
              <summary>原始 payload（JSON）</summary>
              <pre class="payload">{{ JSON.stringify(selected.payload, null, 2) }}</pre>
            </details>
          </div>

          <!-- R16 §6.2：发布资格预检——状态与资格分列；发布前只读展示逐项缺项 -->
          <!-- R17 §4/§5：预检分态（加载/失败/就绪）+ 身份标注 + 代际守卫结果消费；
               行状态消费服务端 qualification_status，不再以 failure 缺失推定通过 -->
          <div v-if="selected.report_type === 'pilot' || selected.report_type === 'formal'" class="qual d-side" data-testid="publish-qualification">
            <h4>
              发布资格预检（服务端判定，与发布门禁同一口径）
              <span v-if="qualification" :class="['qual-gate', qualification.publish_gate]">
                {{ qualification.publish_gate === 'pass' ? '✓ 具备发布资格' : qualification.publish_gate === 'not_applicable' ? '— 不适用证据门禁' : '⛔ 缺项（发布将被拒）' }}
              </span>
              <span v-if="qualification" class="dim qual-identity">（{{ qualification.report_id }}）</span>
            </h4>
            <p v-if="qualLoading" class="dim">资格计算中…</p>
            <div v-else-if="qualError" class="qual-error" data-testid="qual-error">
              <span>预检加载失败：{{ qualError }}（发布仍以后端 403 门禁为权威）</span>
              <button class="pba-link" @click="loadQualification(selected.id)">重试预检</button>
            </div>
            <template v-else-if="qualification">
              <template v-if="qualification.publish_gate === 'blocked'">
                <div class="qual-err-head">具体缺项（{{ qualification.gate_errors.length }} 条）：</div>
                <ul class="qual-errs">
                  <li v-for="(e, i) in qualification.gate_errors" :key="i">{{ e }}</li>
                </ul>
              </template>
              <table v-if="qualification.metrics?.length" class="qual-table">
                <thead>
                  <tr><th>指标</th><th>规则资格</th><th>重算值</th><th>应判</th><th>声明</th><th>状态</th></tr>
                </thead>
                <tbody>
                  <tr v-for="m in qualification.metrics" :key="m.metric" :class="qualRowClass(m)">
                    <td>{{ m.metric }}</td>
                    <td>
                      {{ RULE_STATUS_CN[m.rule_status] || m.rule_status }}
                      <span v-if="m.rule" class="dim">（{{ m.rule.direction }} ≥{{ m.rule.min_abs_change }}）</span>
                    </td>
                    <td>{{ m.computed_value ?? '—' }}</td>
                    <td>
                      {{ m.expected_verdict || '—' }}
                      <span v-if="m.diagnostic_default_verdict" class="dim">（诊断方向：{{ m.diagnostic_default_verdict }}，非批准结论）</span>
                    </td>
                    <td>{{ m.reported_verdict }}</td>
                    <td>
                      <template v-if="m.qualification_status === 'passed'">✓</template>
                      <template v-else-if="m.qualification_status === 'unsupported'">⚠ 不支持（规则不可机读执行，待建立结构化阈值）</template>
                      <template v-else-if="m.qualification_status === 'unknown'">? 来源缺失（无可复算数值）</template>
                      <template v-else-if="m.qualification_status === 'failed'">✕ 不合格</template>
                      <template v-else>— 未提供行状态（旧版后端）</template>
                      <div v-for="(rs, ri) in m.reasons || []" :key="ri" class="dim qual-reason">· {{ rs }}</div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </template>
            <p v-if="selected.report_type === 'formal'" class="dim">正式效果报告：业务效果 not_established（真实 B0/B4 配对试点为 M3 范围），本地一律不可发布。</p>
          </div>
        </div>

        <!-- 主要操作条：按当前状态/权限展示并说明禁用原因（CR §5.7） -->
        <div v-if="NEXT[selected.state].length" class="actions">
          <h4>可用流转</h4>
          <div v-for="to in NEXT[selected.state]" :key="to" class="action">
            <button class="pba-btn pba-btn-primary pba-btn-sm" :disabled="!canEdge(`${selected.state}->${to}`) || (to === 'published' && (selected.report_type === 'pilot' || selected.report_type === 'formal') && publishBlocked)" @click="transition(to)">{{ NEXT_LABEL[to] || to }}</button>
            <small v-if="edgeDisabledNote(selected, to)" class="why">⛔ {{ edgeDisabledNote(selected, to) }}</small>
          </div>
          <label class="reason">流转理由（退回/撤销建议填写，供审计留痕）
            <input v-model="reason" placeholder="如：数据缺失退回补充" />
          </label>
        </div>
        <StateBox v-else state="empty" title="终态" detail="已撤销的报告不再有可用流转" />
        <p v-if="actionMsg" class="okmsg">{{ actionMsg }}</p>
        <StateBox v-if="actionErr" state="error" :detail="actionErr" style="padding: 10px 14px" />
      </div>
      <StateBox v-else state="empty" detail="选择左侧报告查看内容预览与可用流转" style="margin: 0" />
    </div>

    <!-- R05 §5：空模板降级为开发工具，主入口为从冻结材料创建（见下） -->
    <div class="createbox" data-testid="create-from-review">
      <h4>从冻结复核材料创建 <span class="main-chip">主入口</span></h4>
      <template v-if="auth.role === 'admin' || auth.role === 'publisher' || auth.role === 'expert'">
        <button class="pba-btn pba-btn-secondary pba-btn-sm" @click="loadFrozenReviews">加载已冻结材料</button>
        <select v-if="frozenReviews.length" v-model="pickReviewId">
          <option value="" disabled>选择业务复核（frozen）</option>
          <option v-for="rv in frozenReviews" :key="rv.id" :value="rv.id">{{ rv.title }} · {{ rv.id }}（{{ rv.material_hash?.slice(0, 14) }}…）</option>
        </select>
        <button class="pba-btn pba-btn-primary pba-btn-sm" :disabled="!pickReviewId" @click="createFromReview">创建报告草稿（带水印，可对账）</button>
        <!-- FEAT-20261026-45（R30 §4 页面写链路）：主入口操作反馈——成功/失败
             消息在主入口区直接呈现（原先仅在 admin 空模板区渲染，publisher/expert
             创建后页面无任何反馈，属页面写链路缺口） -->
        <span v-if="createMsg" class="okmsg">{{ createMsg }}</span>
        <span v-if="createErr" class="errmsg">{{ createErr }}</span>
      </template>
      <span v-else class="dim">需 admin/publisher/expert 角色</span>
      <span v-if="frozenLoaded && !frozenReviews.length" class="dim">当前无已冻结的业务复核材料</span>
    </div>

    <!-- R05 §5：空模板降级为开发工具，主入口为从冻结材料创建（见上） -->
    <!-- R17 §6.3：空模板开发工具限管理员区，仅 admin 可见可用，避免误建空报告 -->
    <div v-if="auth.role === 'admin'" class="createbox dev">
      <h4>创建空模板 <span class="dev-chip">开发工具（仅管理员）</span></h4>
      <span class="dim">产出空内容报告，仅用于开发/联调；正式报告请从上方冻结材料创建</span>
      <label>类型
        <select v-model="createType">
          <option value="demo">demo（演示）</option>
          <option value="tech_eval">tech_eval（技术评估）</option>
        </select>
      </label>
      <label v-if="createType === 'demo'" class="wm"><input v-model="createWatermark" type="checkbox" /> 携带 non_official_watermark 非正式水印（demo 发布必需）</label>
      <button class="pba-btn pba-btn-secondary pba-btn-sm" @click="createDemo">创建空模板</button>
      <span v-if="createMsg" class="okmsg">{{ createMsg }}</span>
      <span v-if="createErr" class="errmsg">{{ createErr }}</span>
    </div>
  </div>
</template>

<style scoped>
/* FEAT-20261023-24（REQ-0031@r2 / CR §5.7）：品牌 Token 对齐，门禁语义不变 */
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.toolbar { display: flex; align-items: center; gap: 12px; font-size: 13px; }
.toolbar select { padding: 5px 8px; border: 1px solid var(--pba-line); border-radius: 7px; background: var(--pba-panel); }
.count { color: var(--pba-muted); }
.pba-btn-sm { height: 30px; padding: 0 12px; font-size: 12px; }

/* 主从：列表 5 / 详情 7；中窄单列（REQ-0039@r2 宽表/两栏不重叠） */
.cols { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 7fr); gap: var(--pba-card-gap); align-items: start; }
.list { display: flex; flex-direction: column; gap: 8px; }
.row {
  text-align: left; padding: 12px 14px; border-radius: var(--pba-radius-sm);
  border: 1px solid var(--pba-line); background: var(--pba-panel); cursor: pointer;
  box-shadow: var(--pba-shadow-sm);
}
.row:hover { border-color: var(--pba-emerald); }
.row.sel { border-color: var(--pba-emerald); background: var(--pba-emerald-soft); }
.rowhead { display: flex; justify-content: space-between; gap: 8px; align-items: center; font-size: 13px; }
.row-title { color: var(--pba-ink); font-size: 13px; }
.state { font-size: 11px; font-weight: 700; padding: 2px 9px; border-radius: 10px; background: #EEF1EE; color: var(--pba-muted); white-space: nowrap; }
.state.frozen { background: var(--pba-blue-soft); color: var(--pba-blue); }
.state.published { background: var(--pba-emerald-soft); color: var(--pba-emerald); }
.state.retracted { background: var(--pba-red-soft); color: var(--pba-red); }
.rowmeta { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 6px; font-size: 11px; color: var(--pba-muted); }
.rowmeta .biz { color: var(--pba-ink, #22302B); font-weight: 600; } /* FEAT-37：业务标题主层 */
.meta .biz { color: var(--pba-ink, #22302B); font-weight: 600; } /* FEAT-45：详情 meta 业务身份 */

/* ID/hash 次级可复制 */
.copyable {
  background: none; border: 0; padding: 0; color: var(--pba-muted); cursor: copy;
  font-size: 11px; font-family: var(--pba-font-mono); word-break: break-all; text-align: left;
}
.copyable:hover { color: var(--pba-emerald); text-decoration: underline; }

/* 详情卡 */
.detail {
  border: 1px solid var(--pba-line); border-radius: var(--pba-radius);
  padding: 18px; background: var(--pba-panel); box-shadow: var(--pba-shadow); min-width: 0;
}
.d-head { display: flex; flex-direction: column; gap: 6px; margin-bottom: 10px; }
.d-title-group { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.d-title { font-family: var(--pba-font-title); font-size: 17px; color: var(--pba-ink); }
.d-id-row { display: flex; gap: 12px; flex-wrap: wrap; font-size: 11px; color: var(--pba-muted); }
.meta { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--pba-muted); margin-bottom: 12px; align-items: center; }

/* 主区/侧区：宽屏两列（材料预览 + 发布预检），窄屏单列 */
.d-body { display: grid; grid-template-columns: minmax(0, 7fr) minmax(0, 5fr); gap: 12px; align-items: start; }
.d-main { min-width: 0; }
.d-side { min-width: 0; }
@media (max-width: 1280px) { .d-body { grid-template-columns: minmax(0, 1fr); } }

.payload {
  background: #F4F6F2; border: 1px solid var(--pba-line); border-radius: 8px; padding: 10px;
  font-size: 12px; max-height: 260px; overflow: auto; white-space: pre-wrap; word-break: break-all;
  font-family: var(--pba-font-mono);
}
/* R03/F09：结构化预览 */
.pv { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); margin-bottom: 10px; overflow: hidden; background: #FAFBF9; }
.pv-empty { padding: 10px 12px; font-size: 12px; color: var(--pba-muted); }
.pv-row { display: grid; grid-template-columns: 130px minmax(0, 1fr); gap: 10px; padding: 7px 12px; font-size: 12px; border-bottom: 1px solid #EEF1EE; }
.pv-row:last-child { border-bottom: none; }
.pv-label { color: var(--pba-muted); }
.pv-value { color: var(--pba-ink); word-break: break-all; }
.pv-row.wm .pv-value { color: #8A6D2A; font-weight: 700; }
.pv-row.rev .pv-value { color: var(--pba-emerald); }
.pv-row.hash .pv-value { font-family: var(--pba-font-mono); font-size: 11px; }

/* R16 §6.2：发布资格预检面板 */
.qual { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 10px 12px; background: #FAFBF9; }
.qual h4 { margin: 0 0 6px; display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 13px; color: var(--pba-ink); }
.qual-gate { font-size: 12px; padding: 2px 9px; border-radius: 10px; font-weight: 700; }
.qual-gate.pass { background: var(--pba-emerald-soft); color: var(--pba-emerald); border: 1px solid #BFE0D3; }
.qual-gate.blocked { background: var(--pba-red-soft); color: var(--pba-red); border: 1px solid #E2C1BC; }
.qual-gate.not_applicable { background: #EEF1EE; color: var(--pba-muted); border: 1px solid #D6DDD8; }
.qual-err-head { font-size: 12px; color: var(--pba-red); margin: 4px 0; font-weight: 700; }
.qual-errs { margin: 0 0 6px 18px; padding: 0; font-size: 12px; color: var(--pba-red); }
.qual-errs li { margin: 2px 0; }
.qual-table { border-collapse: collapse; width: 100%; font-size: 12px; background: var(--pba-panel); }
.qual-table th { border: 1px solid var(--pba-line); background: var(--pba-emerald-soft); color: var(--pba-ink); padding: 4px 8px; text-align: left; }
.qual-table td { border: 1px solid var(--pba-line); padding: 4px 8px; }
.qual-table tr.bad td { background: var(--pba-red-soft); }
.qual-table tr.warn td { background: var(--pba-gold-soft); }
.qual-identity { font-size: 12px; font-weight: 400; }
.qual-error { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 12px; color: var(--pba-red); margin: 6px 0; }
.qual-reason { font-size: 11px; margin-top: 2px; }
.dim { color: var(--pba-muted); font-size: 12px; }

summary { cursor: pointer; font-size: 13px; margin-bottom: 6px; color: var(--pba-emerald); font-weight: 700; }
.actions { margin-top: 12px; }
.actions h4 { margin: 0 0 8px; font-size: 13px; color: var(--pba-ink); }
.action { display: flex; align-items: center; gap: 10px; margin-bottom: 6px; flex-wrap: wrap; }
.why { font-size: 12px; color: var(--pba-orange); }
.reason { display: block; margin-top: 8px; font-size: 12px; color: var(--pba-muted); }
.reason input { display: block; margin-top: 4px; width: 100%; max-width: 420px; padding: 7px 9px; border: 1px solid var(--pba-line); border-radius: 7px; background: var(--pba-panel); color: var(--pba-ink); }
.okmsg { color: var(--pba-emerald); font-size: 13px; font-weight: 600; }
.errmsg { color: var(--pba-red); font-size: 13px; font-weight: 600; }
.createbox {
  margin-top: 4px; border: 1px dashed #C7D6CF; border-radius: var(--pba-radius-sm);
  padding: 12px 14px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap; font-size: 13px;
  background: #FBFCFA;
}
.createbox h4 { margin: 0; font-size: 13px; color: var(--pba-ink); }
.createbox select { padding: 5px 8px; border: 1px solid var(--pba-line); border-radius: 7px; background: var(--pba-panel); }
/* R05 §5：空模板降级为开发工具（灰化），冻结材料创建为主入口 */
.createbox.dev { border-color: var(--pba-line); background: #FAFBF9; color: var(--pba-muted); }
.main-chip { font-size: 10px; color: var(--pba-emerald); background: var(--pba-emerald-soft); border: 1px solid #BFE0D3; border-radius: 8px; padding: 0 6px; vertical-align: middle; }
.dev-chip { font-size: 10px; color: #8A6D2A; background: var(--pba-gold-soft); border: 1px solid #E8D8A0; border-radius: 8px; padding: 0 6px; vertical-align: middle; }
.wm { display: flex; align-items: center; gap: 6px; color: var(--pba-muted); }
@media (max-width: 1279.98px) { .cols { grid-template-columns: minmax(0, 1fr); } }
</style>
