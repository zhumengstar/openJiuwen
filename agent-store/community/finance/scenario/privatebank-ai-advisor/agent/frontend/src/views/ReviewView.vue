<script setup>
// FEAT-20261020-11（R03/F05）：业务复核工作台——分析结果材料 → 专家决策 → 冻结固化 → 报告链。
// 与 Agent 评测双池分离：本页承载业务专家对客户资产估值的复核闭环；
// FEAT-20261020-12（R05/F05）：类型化决策（accept/adjust/reject/request_more）
// 取代文本备注式修订；冻结（material_hash）固化快照+决策。
// FEAT-20261023-24（REQ-0031@r2 / CR §5.7）：品牌化改版——业务标题（r.title）
// 为主、ID/hash 次级可复制；卡片化复核流。业务门禁、类型化决策、冻结固化语义全部不变。
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import { fmtDateTime } from '../lib/format.js'
import { useWorkspaceStore } from '../stores/workspace'
import { useAuthStore } from '../stores/auth'

const ws = useWorkspaceStore()
const auth = useAuthStore()

const STATE_LABEL = { pending: '待决策', revised: '专家已决策', frozen: '已冻结', rejected: '已拒绝' }
const STATE_CLS = { pending: 'st-pending', revised: 'st-revised', frozen: 'st-frozen', rejected: 'st-rejected' }
const SOURCE_LABEL = { valuation: '估值', saa: '配置', liquidity: '流动性' }
// R32 §7（DEMO-MATERIAL-PRESENTATION）：流动性演示材料 source_type=valuation
// 但业务情景是流动性（scenario=beyond_horizon_replay / 投影 presentation_type
// =liquidity）→ 按真实业务情景显示"流动性"，不冒充估值复核。
function sourceLabel(r) {
  if (r.output_summary?.presentation_type === 'liquidity') return SOURCE_LABEL.liquidity
  if (r.material?.scenario === 'beyond_horizon_replay') return SOURCE_LABEL.liquidity
  return SOURCE_LABEL[r.source_type] || r.source_type
}

const filter = reactive({ state: '' })
// FEAT-20261025-37（R26 §4.1）：技术样例隔离开关——默认业务口径（后端排除
// technical_test）；admin 可显式勾选查看技术冒烟行（管理视图核对历史，内容/hash 不变）
const includeTechnical = ref(false)
const reviews = ref([])
const loadState = ref('idle') // idle/loading/ok/empty/error/forbidden
const loadError = ref('')

const canSubmit = computed(() => auth.can('expert-review:submit'))
const canRead = computed(() => auth.can('analysis:read'))

// FEAT-20261026-45（R30 §5 建议1）：管理员显式合成演示入口——不靠用户猜
// seed API。带显式合成标识（purpose_tag=business_demo 行显示"合成演示"标签）；
// 幂等：已存在的演示行跳过（created=0 也算成功，如实提示）。
const seedingDemos = ref(false)

async function seedDemos() {
  seedingDemos.value = true
  actionError.value = ''
  actionMsg.value = ''
  try {
    const r = await api.post('/api/business-reviews/seed-demos', {})
    const n = r.created ?? 0
    actionMsg.value = n > 0
      ? `已加载 ${n} 个合成演示场景（带"（合成演示）"前缀与标签；pending 待专家处理，不冒充真人结论）`
      : '合成演示场景已存在（幂等跳过，未重复创建）'
    await load()
  } catch (e) {
    actionError.value = e.status === 403 ? `仅管理员可重建合成演示：${e.message}` : `${e.code || 'error'}：${e.message}`
  } finally {
    seedingDemos.value = false
  }
}

async function load() {
  if (!canRead.value) { loadState.value = 'forbidden'; return }
  loadState.value = 'loading'
  loadError.value = ''
  try {
    const params = new URLSearchParams()
    if (filter.state) params.set('state', filter.state)
    if (ws.currentId) params.set('client_id', ws.currentId)
    if (includeTechnical.value) params.set('purpose', 'all')
    const r = await api.get('/api/business-reviews' + (params.toString() ? '?' + params.toString() : ''))
    reviews.value = r.items || []
    loadState.value = reviews.value.length ? 'ok' : 'empty'
  } catch (e) {
    reviews.value = []
    loadState.value = e.status === 403 ? 'forbidden' : 'error'
    loadError.value = e.message
  }
}

onMounted(() => { load() })
watch(() => ws.currentId, () => { load() })

// 类型化决策表单：每条复核独立草稿（R05/F05）
const openForms = reactive({}) // id -> { decision, field_path, expected_original, new_value, reason, evidence, fields }
const actionMsg = ref('')
const actionError = ref('')
const acting = ref('') // `${id}:${action}`

// FEAT-20261023-24（CR §5.7）：ID/hash 次级可复制——点击复制（剪贴板不可用时静默忽略）
async function copyText(text) {
  try { await navigator.clipboard.writeText(text); actionMsg.value = `已复制：${text}` } catch { /* 忽略 */ }
}

// FEAT-20261024-29（R22 §5 工作包2 / REQ-0033）：adjust 字段清单按材料类型生成。
// 估值：outputs 顶层数值字段（weighted_central/range_low/range_high——旧行为不变）；
// FEAT-20261024-30（R23 §3.3.2/§4.2）：SAA 不再用单字段深路径拼方案——
// 表单以"选中候选 + 完整组合权重向量"为中心：专家选定候选、按资产逐行给出
// 新权重，前端实时显示合计；提交 new_weights 完整向量（服务端引擎同口径硬约束
// 校验 + 复算指标 + adopted_allocation 采用对象）。field_path 保留给估值材料。
const ASSET_CN = { cash: '现金', bond: '固收', equity: '权益', alternatives: '另类' }
const SAA_METRIC_CN = { expected_return: '预期收益', volatility: '波动率', cvar: 'CVaR', turnover: '换手率', transaction_cost: '交易成本' }

function reviewFields(r) {
  const outs = r.material?.outputs || {}
  if (r.source_type === 'saa') return [] // SAA 用完整向量表单，不用单字段清单
  // 估值（默认旧行为）：顶层数值字段
  return ['weighted_central', 'range_low', 'range_high']
    .filter((k) => outs[k] != null)
    .map((k) => ({ path: `outputs.${k}`, label: { weighted_central: '加权中心', range_low: '区间下界', range_high: '区间上界' }[k] || k, value: String(outs[k]) }))
}

// SAA 候选清单（FEAT-30：多候选必须显式选择）
function saaCandidates(r) {
  const outs = r.material?.outputs || {}
  return Object.keys(outs).filter((k) => k.startsWith('candidate_')).sort()
    .map((cid) => ({ id: cid, label: `候选 ${cid.replace('candidate_', '')}`, ...outs[cid] }))
}

function fmtPct(v) {
  return (Number(v) * 100).toFixed(2) + '%'
}

// FEAT-20261025-32（R25/UI-MISSING-METRICS）：有限性检查后才格式化，
// 缺失/非有限原始指标显示"未提供/未核验"，不显示 NaN%
function fmtPctOrMissing(v) {
  const n = Number(v)
  return v != null && Number.isFinite(n) ? (n * 100).toFixed(2) + '%' : '未提供'
}

// 已决策卡采用指标单列（R25 §5.1）：采用组合收益/波动/CVaR + 复算状态，
// 原始快照保持对照（saaSummary），不混排冒充原始值
function adoptedMetricsSummary(r) {
  const adopted = r.revision?.adopted_allocation
  if (r.source_type !== 'saa' || !adopted?.metrics) return ''
  const m = adopted.metrics
  const status = adopted.metrics_status === 'recomputed' ? '已复算' : adopted.metrics_status === 'partial_not_recomputed' ? '部分复算' : '未复算'
  return `采用指标（${status}）：收益 ${fmtPctOrMissing(m.expected_return)} · 波动 ${fmtPctOrMissing(m.volatility)} · CVaR ${fmtPctOrMissing(m.cvar)}`
}

// SAA 复核卡摘要：完整组合 + 合计 + 指标（R23 §6.2：不让专家逐字段拼方案）
function saaSummary(r) {
  const c = r.material?.outputs?.[r.revision?.selected_candidate_id || 'candidate_1']
  if (!c) return ''
  const w = c.weights || {}
  const total = Object.values(w).reduce((s, v) => s + Number(v || 0), 0)
  return `合计 ${fmtPct(total)} · 预期收益 ${fmtPctOrMissing(c.expected_return)} · 波动率 ${fmtPctOrMissing(c.volatility)}`
}

// FEAT-30：复核卡完整组合展示——已决策显示采用向量，否则显示选中/首个候选
function saaCandidateWeights(r) {
  const adopted = r.revision?.adopted_allocation
  if (adopted?.adopted_weights) return adopted.adopted_weights
  const cid = r.revision?.selected_candidate_id || 'candidate_1'
  return r.material?.outputs?.[cid]?.weights || {}
}

function fieldLabel(r, path) {
  return reviewFields(r).find((f) => f.path === path)?.label || path
}

function fieldUnit(r) {
  // SAA 权重/指标为比率小数；估值为 CNY 万元
  return r.source_type === 'saa' ? 'ratio（占比/比率小数）' : 'CNY wan_yuan'
}

function toggleForm(r) {
  if (openForms[r.id]) {
    delete openForms[r.id]
    return
  }
  if (r.source_type === 'saa') {
    // FEAT-30：SAA 完整向量表单（选中候选 + 逐资产权重编辑 + 实时合计）
    const cands = saaCandidates(r)
    const first = cands[0]
    openForms[r.id] = {
      decision: 'accept',
      selected_candidate_id: cands.length === 1 ? first.id : '', // 多候选必须显式选择
      weights: first ? { ...first.weights } : {},
      reason: '',
      evidence: '',
    }
    return
  }
  const fields = reviewFields(r)
  openForms[r.id] = {
    decision: 'accept', // 默认原样确认：结果正确时不再被迫改字符串（R05/F05）
    field_path: fields.length ? fields[0].path : '',
    expected_original: fields.length ? fields[0].value : '',
    new_value: '',
    reason: '',
    evidence: '',
    fields,
  }
}

function onFieldChange(r) {
  const f = openForms[r.id]
  const hit = (f.fields || []).find((x) => x.path === f.field_path)
  f.expected_original = hit ? hit.value : ''
}

// FEAT-30：切换 SAA 候选时重置权重编辑区为该候选原值
function onSaaCandidateChange(r) {
  const f = openForms[r.id]
  const cand = saaCandidates(r).find((c) => c.id === f.selected_candidate_id)
  f.weights = cand ? { ...cand.weights } : {}
}

// FEAT-30：编辑区权重合计（偏离 100% 时前端即时提示，服务端仍权威校验）
function saaDraftTotal(r) {
  const f = openForms[r.id]
  return Object.values(f?.weights || {}).reduce((s, v) => s + Number(v || 0), 0)
}

async function submitDecision(r) {
  const f = openForms[r.id]
  if (!f.reason.trim()) {
    actionError.value = '决策必须填写理由（留痕：谁、何时、为什么）'
    return
  }
  let payload = { decision: f.decision, reason: f.reason, evidence_refs: f.evidence?.trim() ? [f.evidence.trim()] : [] }
  if (r.source_type === 'saa') {
    // FEAT-30：SAA 类型化采用组合提交（accept/adjust 都必须明确选中候选）
    if (!f.selected_candidate_id) {
      actionError.value = '多候选材料必须先选择要采用/调整的候选'
      return
    }
    payload.selected_candidate_id = f.selected_candidate_id
    if (f.decision === 'adjust') {
      const nw = {}
      for (const [a, v] of Object.entries(f.weights || {})) {
        const n = Number(v)
        if (!Number.isFinite(n)) {
          actionError.value = `${ASSET_CN[a] || a} 权重必须是有限数值`
          return
        }
        nw[a] = n
      }
      const total = Object.values(nw).reduce((s, v) => s + v, 0)
      if (Math.abs(total - 1) > 1e-6) {
        actionError.value = `权重合计 ${(total * 100).toFixed(2)}% ≠ 100%：请给出等额补偿的原子调整（如现金 +2 个百分点、固收 −2 个百分点）`
        return
      }
      payload.new_weights = nw
      payload.unit = 'ratio'
    }
  } else if (f.decision === 'adjust') {
    if (!f.field_path || !f.expected_original || f.new_value === '') {
      actionError.value = '调整数值必须选择字段并填写新值'
      return
    }
    if (Number.isNaN(Number(f.new_value))) {
      actionError.value = '新值必须是数值（金额/区间字段不接受自由文本）'
      return
    }
    payload.field_path = f.field_path
    payload.expected_original = f.expected_original
    payload.new_value = f.new_value
    payload.unit = fieldUnit(r)
  }
  acting.value = `${r.id}:decision`
  actionError.value = ''
  try {
    await api.post(`/api/business-reviews/${r.id}/decision`, payload)
    const done = {
      accept: '已原样确认（固化选中候选与完整采用向量，可冻结）',
      adjust: r.source_type === 'saa'
        ? '已提交完整组合调整（服务端硬约束校验通过，指标已复算）'
        : `已调整 ${f.field_path}：${f.expected_original} → ${f.new_value}（留痕）`,
      request_more: '已请求补充材料（复核保持待定，不可冻结）',
      reject: '已拒绝',
    }
    actionMsg.value = `复核 ${r.id} ${done[f.decision]}`
    delete openForms[r.id]
    await load()
  } catch (e) {
    actionError.value = e.status === 403 ? `无专家复核权限：${e.message}` : `${e.code || 'error'}：${e.message}`
  } finally {
    acting.value = ''
  }
}

// R05/F05：类型化决策显示（取代旧 original_value → revised_value 文本）
// FEAT-30：SAA 决策摘要显示选中候选 + 完整采用组合（引擎原值 → 采用值 + 合计 +
// 约束校验状态），field_path 仅估值材料显示
const DECISION_LABEL = { accept: '原样确认', adjust: '调整数值', reject: '拒绝', request_more: '请求补充材料' }
function decisionSummary(r) {
  const rv = r.revision || {}
  const parts = [DECISION_LABEL[rv.decision] || rv.decision]
  const adopted = rv.adopted_allocation
  if (r.source_type === 'saa' && adopted) {
    parts.push(`选中 ${adopted.selected_candidate_id}`)
    const changed = Object.entries(adopted.adopted_weights || {})
      .filter(([a, v]) => Math.abs(Number(v) - Number(adopted.engine_weights?.[a] ?? v)) > 1e-9)
      .map(([a, v]) => `${ASSET_CN[a] || a} ${fmtPct(adopted.engine_weights[a])}→${fmtPct(v)}`)
    if (changed.length) parts.push(`调整 ${changed.join('、')}`)
    const total = Object.values(adopted.adopted_weights || {}).reduce((s, v) => s + Number(v || 0), 0)
    parts.push(`采用合计 ${fmtPct(total)}`)
    if (adopted.constraint_check?.passed === true) parts.push('硬约束校验通过')
    if (adopted.metrics_status === 'recomputed') parts.push('指标已按采用权重复算')
  } else if (rv.decision === 'adjust') {
    parts.push(`${rv.field_path}：${typeof rv.original_value === 'object' ? '完整向量' : rv.original_value} → ${typeof rv.new_value === 'object' ? '完整向量' : rv.new_value}${rv.unit ? `（${rv.unit}）` : ''}`)
  }
  parts.push(rv.reason || '')
  if (rv.evidence_refs?.length) parts.push(`证据：${rv.evidence_refs.join('；')}`)
  parts.push(`专家 ${rv.expert || r.expert || '—'}`)
  return parts.filter(Boolean).join(' · ')
}

async function freeze(r) {
  acting.value = `${r.id}:freeze`
  actionError.value = ''
  try {
    const resp = await api.post(`/api/business-reviews/${r.id}/freeze`, { note: '复核完成，固化材料' })
    actionMsg.value = `复核 ${r.id} 已冻结（material_hash=${resp.review.material_hash?.slice(0, 19)}…），可从报告页引用`
    await load()
  } catch (e) {
    actionError.value = e.status === 409 ? e.message : `${e.code || 'error'}：${e.message}`
  } finally {
    acting.value = ''
  }
}

async function reject(r) {
  const reason = window.prompt('拒绝理由（必填）：')
  if (!reason?.trim()) return
  acting.value = `${r.id}:reject`
  actionError.value = ''
  try {
    await api.post(`/api/business-reviews/${r.id}/reject`, { reason })
    actionMsg.value = `复核 ${r.id} 已拒绝（${reason}）`
    await load()
  } catch (e) {
    actionError.value = e.status === 409 ? e.message : `${e.code || 'error'}：${e.message}`
  } finally {
    acting.value = ''
  }
}

// ---------- FEAT-20261025-37（R26 §4.2）：补证 UI 贯通 ----------
// 权威约束状态：已绑定（含快照时点）/ 未绑定（升级前旧材料，可补证）/
// 历史未核验（frozen 终态不改写，只读解释）
const PURPOSE_TAG_LABEL = { business: '', business_demo: '合成演示', technical_test: '技术样例' }

function authorityStatus(r) {
  if (r.source_type !== 'saa') return null
  const sc = r.material?.server_constraints
  if (sc?.source === 'authoritative_snapshot') {
    return { key: 'bound', text: `权威约束已绑定（快照时点 ${String(sc.snapshot_as_of || '').slice(0, 10) || '—'}）` }
  }
  if (r.state === 'frozen' || r.state === 'rejected') {
    return { key: 'legacy_frozen', text: '历史材料未核验（升级前创建；已冻结历史内容/hash 不改写，不追溯认证）' }
  }
  return { key: 'missing', text: '权威约束未绑定（升级前旧材料；accept/adjust 决策需先按原截止补证）' }
}

const canRebind = computed(() => canSubmit.value)
const rebinding = ref('') // review_id

// 按原截止补证：POST rebind-authority，成功后读回同一 review_id 的
// server_constraints（快照时点+来源），失败显示服务端原因（422 放宽/伪造、
// 409 终态），不静默拿今天数据替代。
async function rebindAuthority(r) {
  rebinding.value = r.id
  actionError.value = ''
  actionMsg.value = ''
  try {
    const resp = await api.post(`/api/business-reviews/${r.id}/rebind-authority`, {})
    const sc = resp.review?.material?.server_constraints
    actionMsg.value = `复核 ${resp.review?.id || r.id} 补证完成：权威约束已绑定` +
      (sc?.snapshot_as_of ? `（快照时点 ${String(sc.snapshot_as_of).slice(0, 10)}，来源 ${sc.source}）` : '')
    await load()
  } catch (e) {
    actionError.value = e.status === 409 || e.status === 422 ? e.message : `${e.code || 'error'}：${e.message}`
  } finally {
    rebinding.value = ''
  }
}

// FEAT-20261026-46（R31/DEMO-MATERIAL-PRESENTATION）：输出摘要优先消费
// 服务端 output_summary 展示投影（authority=derived_view），覆盖估值方法
// 分歧（方法值/区间/性质）与流动性演示（缺口/覆盖率/窗口外事件）两类材料；
// 旧后端无该字段时回退前端本地推断，不虚构数值。
function outputSummary(m) {
  const o = m?.outputs || {}
  const parts = []
  if (o.weighted_central != null) parts.push(`加权中心 ${o.weighted_central}`)
  if (o.range_low != null && o.range_high != null) parts.push(`区间 ${o.range_low} – ${o.range_high}`)
  if (o.quality_flags?.length) parts.push(`质量标志 ${o.quality_flags.length} 项`)
  return parts.join(' · ') || '（无输出摘要）'
}

function serverOutputSummary(r) {
  const s = r?.output_summary
  if (!s || !Array.isArray(s.items) || s.items.length === 0) return null
  const parts = s.items.map((i) => `${i.label} ${i.value}`)
  if (s.weighted_central != null) parts.push(`加权中心 ${s.weighted_central}`)
  if (Array.isArray(s.range) && s.range[0] != null && s.range[1] != null) parts.push(`区间 ${s.range[0]} – ${s.range[1]}`)
  // R32 §7：优先业务说明（range_nature_cn）；旧后端无该字段回退技术原值
  if (s.range_nature_cn) parts.push(`（${s.range_nature_cn}）`)
  else if (s.range_nature) parts.push(`（${s.range_nature}）`)
  return parts.join(' · ')
}
</script>

<template>
  <div class="pba-page">
    <!-- 页头（REQ-0031@r2：业务标题主；角色/流程说明） -->
    <header class="page-head">
      <div>
        <div class="pba-eyebrow">Expert Review · 业务复核</div>
        <h1 class="pba-h1">业务复核</h1>
        <p class="pba-sub">
          分析结果材料 → 专家类型化决策（原样确认/调整数值/请求补材料/拒绝）→ 冻结固化（material_hash）→ 报告链发布。
          与 Agent 评测治理是两个独立池：本页只承载客户业务复核。
          <template v-if="ws.currentId">当前过滤客户：{{ ws.current?.display_name || ws.currentId }}。</template>
          <template v-else>（未选客户时显示全部）</template>
        </p>
      </div>
    </header>

    <section class="sec">
      <div class="toolbar">
        <label>状态过滤
          <select v-model="filter.state" @change="load">
            <option value="">全部</option>
            <option v-for="(lbl, k) in STATE_LABEL" :key="k" :value="k">{{ lbl }}</option>
          </select>
        </label>
        <!-- FEAT-37（R26 §4.1）：admin 可显式包含技术样例行（管理视图核对历史）；
             默认排除——技术冒烟不充当客户待办 -->
        <label v-if="auth.role === 'admin'" class="tech-toggle">
          <input v-model="includeTechnical" type="checkbox" @change="load" />
          含技术样例（管理口径）
        </label>
        <span class="count">{{ reviews.length }} 条</span>
        <button class="pba-btn pba-btn-secondary pba-btn-sm" @click="load">刷新</button>
        <!-- FEAT-20261026-45（R30 §5 建议1）：管理员显式合成演示入口（带合成标识，幂等） -->
        <button
          v-if="auth.role === 'admin'" class="pba-btn pba-btn-secondary pba-btn-sm" data-testid="seed-demos-btn"
          :disabled="seedingDemos" @click="seedDemos"
        >{{ seedingDemos ? '加载中…' : '加载合成演示场景' }}</button>
        <span v-if="!canSubmit" class="dim">提交修订需 expert/admin 角色；当前 {{ auth.role || '未登录' }} 只读</span>
      </div>

      <StateBox v-if="loadState === 'loading'" state="loading" title="复核清单" />
      <StateBox v-else-if="loadState === 'forbidden'" state="forbidden" title="无读取权限" detail="业务复核读取需 analysis:read 权限" />
      <StateBox v-else-if="loadState === 'error'" state="error" title="加载失败" :detail="loadError" />
      <StateBox v-else-if="loadState === 'empty'" state="empty" title="暂无复核记录"
        :detail="includeTechnical
          ? '当前口径（含技术样例）无记录；从另类估值页或战略配置页发起创建'
          : '业务口径暂无复核记录（技术样例默认隔离，可由管理员勾选查看）；从另类估值页（估值）或战略配置页（候选送审）发起，或查看合成演示场景'" />

      <template v-else>
        <div v-if="actionMsg" class="ok-msg">{{ actionMsg }}</div>
        <div v-if="actionError" class="err-msg">{{ actionError }}</div>

        <!-- 复核卡片：业务标题（r.title）为主；ID/资产/哈希次级可复制（CR §5.7） -->
        <div v-for="r in reviews" :key="r.id" class="rv" :class="STATE_CLS[r.state]">
          <div class="rv-head">
            <span class="rv-state">{{ STATE_LABEL[r.state] || r.state }}</span>
            <b class="rv-title">{{ r.title }}</b>
            <!-- FEAT-37（R26 §4.1）：用途标签——合成演示/技术样例显式区分，不冒充业务 -->
            <span v-if="PURPOSE_TAG_LABEL[r.purpose_tag]" class="purpose-chip" :class="r.purpose_tag">{{ PURPOSE_TAG_LABEL[r.purpose_tag] }}</span>
          </div>
          <div class="rv-meta">
            <span>{{ sourceLabel(r) }}</span>
            <button class="copyable mono" title="点击复制 ID" @click="copyText(r.id)">ID {{ r.id }} ⧉</button>
            <span>客户 {{ r.client_id }}</span>
            <button v-if="r.asset_id" class="copyable mono" title="点击复制资产 ID" @click="copyText(r.asset_id)">资产 {{ r.asset_id }} ⧉</button>
            <span>创建 {{ fmtDateTime(r.created_at) }} · {{ r.created_by }}</span>
          </div>
          <div class="rv-out">
            <!-- R32 §7（DEMO-MATERIAL-PRESENTATION）：SAA 材料有既有输出
                 （候选组合/指标）时直接显示组合摘要，不再先写"（无输出摘要）"
                 再紧跟真实输出（语义矛盾）；无输出投影且无组合时才提示缺摘要。
                 估值/流动性投影精度与单位由服务端 output_summary 归一（万元/百分比）；
                 range_nature_cn 为业务说明（方法分歧范围，非统计置信区间）。 -->
            <template v-if="r.source_type === 'saa' && saaSummary(r)">
              输出快照：{{ saaSummary(r) }} · 引擎 {{ r.material?.engine_version || '—' }}
            </template>
            <template v-else>
              输出快照：{{ serverOutputSummary(r) || outputSummary(r.material) }} · 引擎 {{ r.material?.engine_version || '—' }}
            </template>
          </div>
          <!-- FEAT-30（R23 §6.2）：SAA 复核突出完整组合（各资产权重 + 合计），
               技术深路径不再作为主展示 -->
          <div v-if="r.source_type === 'saa'" class="saa-combo">
            <span v-for="(w, a) in saaCandidateWeights(r)" :key="a" class="combo-cell">{{ ASSET_CN[a] || a }} {{ fmtPct(w) }}</span>
          </div>
          <div v-if="r.revision" class="rv-rev">决策：{{ decisionSummary(r) }}</div>
          <!-- FEAT-37（R26 §4.2）：权威约束状态行——已绑定（时点）/未绑定（可补证）/
               历史未核验（frozen 只读解释） -->
          <div v-if="authorityStatus(r)" class="authority-line" :class="authorityStatus(r).key" data-testid="authority-status">
            {{ authorityStatus(r).text }}
          </div>
          <!-- FEAT-20261025-32（R25/UI-MISSING-METRICS）：采用指标单列（含复算状态），
               与上方原始快照摘要对照展示，不冒充原始值 -->
          <div v-if="adoptedMetricsSummary(r)" class="rv-out">采用口径：{{ adoptedMetricsSummary(r) }}</div>
          <div v-if="r.material_hash" class="rv-hash">
            材料哈希
            <button class="copyable mono" title="点击复制完整 hash" @click="copyText(r.material_hash)">{{ r.material_hash }} ⧉</button>
          </div>
          <div class="rv-actions">
            <button v-if="r.state === 'pending' && canSubmit" class="pba-btn pba-btn-primary pba-btn-sm" :disabled="acting === r.id + ':decision'" @click="toggleForm(r)">
              {{ openForms[r.id] ? '收起表单' : '专家决策' }}
            </button>
            <!-- FEAT-37（R26 §4.2）：按原截止补证——仅缺证 pending/revised SAA 材料且
                 有 expert-review:submit 权限时可见；frozen/rejected 只读解释不给可误操作入口 -->
            <button
              v-if="authorityStatus(r)?.key === 'missing' && (r.state === 'pending' || r.state === 'revised') && canRebind"
              class="pba-btn pba-btn-secondary pba-btn-sm" data-testid="rebind-authority-btn"
              :disabled="rebinding === r.id" @click="rebindAuthority(r)"
            >
              {{ rebinding === r.id ? '补证中…' : '按原截止补证' }}
            </button>
            <router-link
              v-if="authorityStatus(r)?.key === 'missing' && (r.state === 'pending' || r.state === 'revised')"
              class="pba-btn pba-btn-secondary pba-btn-sm reanalyze-link"
              :to="{ path: '/allocation', query: { client_id: r.client_id } }"
            >重新分析并送审</router-link>
            <button v-if="r.state === 'revised' && canSubmit" class="pba-btn pba-btn-primary pba-btn-sm" :disabled="acting === r.id + ':freeze'" @click="freeze(r)">
              {{ acting === r.id + ':freeze' ? '冻结中…' : '冻结固化' }}
            </button>
            <button v-if="(r.state === 'pending' || r.state === 'revised') && canSubmit" class="pba-btn pba-btn-danger pba-btn-sm" :disabled="acting === r.id + ':reject'" @click="reject(r)">拒绝</button>
            <span v-if="r.state === 'frozen'" class="dim">已终态：可从报告页基于本材料创建草稿</span>
          </div>
          <div v-if="openForms[r.id]" class="rv-form">
            <label class="full">决策类型
              <div class="decision-kind">
                <label class="radio"><input v-model="openForms[r.id].decision" type="radio" value="accept" /> 原样确认（结果正确）</label>
                <label class="radio"><input v-model="openForms[r.id].decision" type="radio" value="adjust" /> 调整数值</label>
                <label class="radio"><input v-model="openForms[r.id].decision" type="radio" value="request_more" /> 请求补充材料</label>
              </div>
            </label>
            <template v-if="r.source_type === 'saa'">
              <!-- FEAT-30（R23 §3.3.2/§4.2）：SAA 完整组合表单——选中候选 +
                   逐资产权重编辑 + 实时合计（服务端硬约束校验 + 指标复算） -->
              <label class="full">选中候选（多候选必须明确选择）
                <select v-model="openForms[r.id].selected_candidate_id" @change="onSaaCandidateChange(r)">
                  <option value="" disabled>请选择候选</option>
                  <option v-for="c in saaCandidates(r)" :key="c.id" :value="c.id">
                    {{ c.label }} · 预期收益 {{ fmtPctOrMissing(c.expected_return) }} · 波动率 {{ fmtPctOrMissing(c.volatility) }}
                  </option>
                </select>
              </label>
              <template v-if="openForms[r.id].decision === 'adjust'">
                <div class="full weight-grid">
                  <div class="weight-head">资产</div><div class="weight-head">引擎原值</div><div class="weight-head">新权重（占比小数）</div>
                  <template v-for="(w, a) in openForms[r.id].weights" :key="a">
                    <div>{{ ASSET_CN[a] || a }}</div>
                    <div class="dim mono">{{ Number(w) }}</div>
                    <input v-model="openForms[r.id].weights[a]" type="number" step="any" min="0" max="1" :placeholder="String(w)" />
                  </template>
                </div>
                <div class="full" :class="Math.abs(saaDraftTotal(r) - 1) > 1e-6 ? 'err-msg' : 'ok-msg'">
                  合计 {{ (saaDraftTotal(r) * 100).toFixed(2) }}%
                  <template v-if="Math.abs(saaDraftTotal(r) - 1) > 1e-6">（≠100%：需等额补偿的原子调整，服务端将拒绝）</template>
                  <template v-else>（服务端将按硬约束校验并复算指标）</template>
                </div>
              </template>
            </template>
            <template v-else-if="openForms[r.id].decision === 'adjust'">
              <label>调整字段
                <select v-model="openForms[r.id].field_path" @change="onFieldChange(r)">
                  <option v-for="f in openForms[r.id].fields" :key="f.path" :value="f.path">{{ f.label }}（{{ f.path }}）</option>
                </select>
              </label>
              <label>旧值（材料当前值，服务端校验）<input v-model="openForms[r.id].expected_original" type="text" readonly /></label>
              <label>新值（数值，必填）<input v-model="openForms[r.id].new_value" type="number" step="any" placeholder="如 820.0" /></label>
              <label class="dim-note">单位：{{ fieldUnit(r) }}</label>
            </template>
            <label class="full">理由（必填）<textarea v-model="openForms[r.id].reason" rows="2" placeholder="依据什么资料/判断；request_more 时说明缺什么"></textarea></label>
            <label class="full">证据引用（可选）<input v-model="openForms[r.id].evidence" type="text" placeholder="如 2026Q2 审计报告 ref" /></label>
            <div class="form-btns">
              <button class="pba-btn pba-btn-primary pba-btn-sm" :disabled="acting === r.id + ':decision'" @click="submitDecision(r)">
                {{ acting === r.id + ':decision' ? '提交中…' : '提交决策' }}
              </button>
              <button class="pba-btn pba-btn-secondary pba-btn-sm" @click="toggleForm(r)">取消</button>
            </div>
          </div>
        </div>
      </template>
    </section>
  </div>
</template>

<style scoped>
/* FEAT-20261023-24（REQ-0031@r2 / CR §5.7）：品牌 Token 对齐，门禁/类型化决策语义不变 */
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 14px; flex-wrap: wrap; }
.sec { min-width: 0; }
.toolbar { display: flex; align-items: center; gap: 12px; margin-bottom: 14px; flex-wrap: wrap; font-size: 13px; }
.toolbar label { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--pba-muted); }
.toolbar select { padding: 5px 8px; border: 1px solid var(--pba-line); border-radius: 7px; background: var(--pba-panel); color: var(--pba-ink); }
.count { color: var(--pba-muted); }
.pba-btn-sm { height: 30px; padding: 0 12px; font-size: 12px; }
.dim { color: var(--pba-muted); font-size: 12px; }

.ok-msg { background: var(--pba-emerald-soft); color: var(--pba-emerald); padding: 6px 10px; border-radius: 6px; font-size: 12px; margin-bottom: 10px; }
.err-msg { background: var(--pba-red-soft); color: var(--pba-red); padding: 6px 10px; border-radius: 6px; font-size: 12px; margin-bottom: 10px; }

/* 复核卡片：左侧状态色条 + 业务标题主 */
.rv {
  border: 1px solid var(--pba-line); border-left-width: 3px; border-radius: var(--pba-radius-sm);
  padding: 12px 14px; margin-bottom: 10px; background: var(--pba-panel); box-shadow: var(--pba-shadow-sm);
}
.rv.st-pending { border-left-color: var(--pba-gold); }
.rv.st-revised { border-left-color: var(--pba-blue); }
.rv.st-frozen { border-left-color: var(--pba-emerald); }
.rv.st-rejected { border-left-color: #9AA6A1; }
.rv-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.rv-state {
  font-size: 11px; font-weight: 700; padding: 2px 9px; border-radius: 10px;
  background: #EEF1EE; color: var(--pba-muted); white-space: nowrap;
}
.rv.st-frozen .rv-state { background: var(--pba-emerald-soft); color: var(--pba-emerald); }
.rv.st-pending .rv-state { background: var(--pba-gold-soft); color: #8A6D2A; }
.rv.st-revised .rv-state { background: var(--pba-blue-soft); color: var(--pba-blue); }
.rv-title { font-size: 14px; font-weight: 700; color: var(--pba-ink); font-family: var(--pba-font-title); }
.rv-meta { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-top: 6px; font-size: 11px; color: var(--pba-muted); }
.rv-out { font-size: 12px; color: var(--pba-muted); margin-top: 6px; }
.rv-rev { font-size: 12px; color: var(--pba-emerald); margin-top: 4px; }
.rv-hash { margin-top: 4px; font-size: 11px; color: var(--pba-muted); display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }

/* ID/hash 次级可复制 */
.copyable {
  background: none; border: 0; padding: 0; color: var(--pba-muted); cursor: copy;
  font-size: 11px; font-family: var(--pba-font-mono); word-break: break-all; text-align: left;
}
.copyable:hover { color: var(--pba-emerald); text-decoration: underline; }

.rv-actions { display: flex; gap: 8px; margin-top: 8px; align-items: center; flex-wrap: wrap; }

/* FEAT-37（R26 §4.1/§4.2）：用途标签 + 权威约束状态行 */
.purpose-chip {
  font-size: 10px; font-weight: 700; padding: 1px 8px; border-radius: 9px; white-space: nowrap;
  background: var(--pba-surface, #f5f1e8); color: #6D562D; border: 1px solid #D8D2C4;
}
.purpose-chip.technical_test { background: #EEF1EE; color: var(--pba-muted); border-color: #C7D6CF; }
.tech-toggle { display: flex; align-items: center; gap: 5px; font-size: 12px; color: var(--pba-muted); }
.authority-line { font-size: 12px; margin-top: 5px; padding: 4px 10px; border-radius: 6px; }
.authority-line.bound { background: var(--pba-emerald-soft); color: var(--pba-emerald); }
.authority-line.missing { background: var(--pba-gold-soft); color: #8A6D2A; }
.authority-line.legacy_frozen { background: #F4F6F2; color: var(--pba-muted); }
.reanalyze-link { text-decoration: none; display: inline-flex; align-items: center; }

/* 类型化决策表单（R05/F05 语义不变） */
.rv-form { margin-top: 10px; border-top: 1px dashed #C7D6CF; padding-top: 10px; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.rv-form label { display: flex; flex-direction: column; gap: 4px; font-size: 12px; color: var(--pba-muted); min-width: 0; }
.rv-form input, .rv-form textarea { padding: 6px 8px; border: 1px solid var(--pba-line); border-radius: 7px; font-size: 13px; width: 100%; box-sizing: border-box; font-family: inherit; background: var(--pba-panel); color: var(--pba-ink); }
.rv-form input[readonly] { background: #F4F6F2; color: var(--pba-muted); }
.rv-form select { padding: 6px 8px; border: 1px solid var(--pba-line); border-radius: 7px; font-size: 13px; width: 100%; box-sizing: border-box; background: var(--pba-panel); color: var(--pba-ink); }
.rv-form .full { grid-column: 1 / -1; }
.decision-kind { display: flex; gap: 18px; flex-wrap: wrap; }
.decision-kind .radio { flex-direction: row; align-items: center; gap: 6px; font-size: 13px; color: var(--pba-ink); }
.dim-note { color: var(--pba-muted); font-size: 11px; justify-content: flex-end; }
.form-btns { grid-column: span 2; display: flex; gap: 8px; }
@media (max-width: 900px) { .rv-form { grid-template-columns: 1fr; } .form-btns { grid-column: auto; } }
/* FEAT-20261024-30（R23 §6.2）：SAA 完整组合展示与权重向量编辑 */
.saa-combo { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 6px; }
.combo-cell { background: var(--pba-surface, #f5f1e8); border: 1px solid var(--pba-border, #d8d2c4); border-radius: 6px; padding: 3px 10px; font-size: 13px; }
.weight-grid { display: grid; grid-template-columns: 1fr 1fr 1.4fr; gap: 6px 10px; align-items: center; font-size: 13px; }
.weight-head { font-weight: 600; border-bottom: 1px solid var(--pba-border, #d8d2c4); padding-bottom: 2px; }
.weight-grid input { width: 100%; }
</style>
