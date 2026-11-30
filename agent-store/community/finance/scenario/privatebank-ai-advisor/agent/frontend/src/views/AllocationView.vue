<script setup>
// REQ-0033 /allocation：CMA/约束编辑 + 引擎调用（/api/analysis/saa）
// R02/UX05 修复：候选五指标直接渲染（后端顶层字段，无 metrics）、当前组合 vs 候选对照表、
// 配置堆叠图、suboptimal 如实标注、高级设置折叠、百分比输入单点转换、stale 过期提示与权限门禁。
// FEAT-20261023-24（REQ-0033@r2 / CR §5.2）：恢复历史主从布局——左侧约束编辑器（主操作）+
// 右侧结果工作区（约 1:2），CMA/求解参数折叠、品牌 Token 化。业务数据流与状态机完全不变。
import { reactive, ref, computed, watch } from 'vue'
import { api } from '../api'
import StateBox from '../components/StateBox.vue'
import { fmtWan, fmtPct, fmtMonth, fmtDateTime, negCls } from '../lib/format.js'
import { useWorkspaceStore } from '../stores/workspace'
import { useAuthStore } from '../stores/auth'

const ws = useWorkspaceStore()
const auth = useAuthStore()

// SAA 引擎资产类别（表单/候选权重键）；holdings 的 fixed_income 归入 bond（固收）
const ASSETS = ['cash', 'bond', 'equity', 'alternatives']
const CLASS_META = {
  cash: { label: '现金', color: '#8aa4c8' },
  bond: { label: '固收', color: '#7fbf8f' },
  equity: { label: '权益', color: '#e0a860' },
  alternatives: { label: '另类', color: '#a88fd8' },
}
const HOLDINGS_CLASS_MAP = { cash: 'cash', fixed_income: 'bond', equity: 'equity', alternatives: 'alternatives' }

// UX05-6 百分比输入单点转换：表单百分比字段以百分数存储（5 = 5%），提交时仅经 pctField 转为后端小数刻度
const pctField = (v) => Number(v) / 100
// R11 §4.1：快照展示用——表单百分数值 → 小数（与快照小数刻度对照）
const pctToDecimal = (v) => Number(v) / 100

const form = reactive({
  cma: {
    asset_classes: ['cash', 'bond', 'equity', 'alternatives'],
    expected_returns: { cash: 2, bond: 4.5, equity: 7.5, alternatives: 8.5 }, // %
    volatilities: { cash: 1, bond: 5, equity: 17, alternatives: 22 }, // %
    correlation_matrix: {
      cash: { cash: 1.0, bond: 0.1, equity: 0.0, alternatives: 0.1 },
      bond: { cash: 0.1, bond: 1.0, equity: 0.2, alternatives: 0.3 },
      equity: { cash: 0.0, bond: 0.2, equity: 1.0, alternatives: 0.4 },
      alternatives: { cash: 0.1, bond: 0.3, equity: 0.4, alternatives: 1.0 },
    },
  },
  constraints: { min_weights: { cash: 5 }, max_weights: { alternatives: 30 }, cash_floor: 5, illiquid_cap: 30 }, // %
  alpha: 0.95,
  n_scenarios: 200,
  seed: 42,
  iterations: 400,
})

const state = ref('idle')
const result = ref(null)
const errorText = ref('')
const resultEpoch = ref(-1)
const holdings = ref(null)
const holdingsError = ref('')
const holdingsForbidden = ref(false)
// FEAT-20261020-11（R03/F02）：客户约束快照——授权后端从画像条款+持仓生成，
// 结构化约束（类别上限/非流动上限/现金下限）+ 当前权重 + 不可售锁定。
const snapshot = ref(null)
const snapshotError = ref('')
const snapshotForbidden = ref(false)
// R03/F03：结果身份——结果生成时绑定的客户/资料截止/持仓截止/模式，与结果一起保存
const resultCtx = ref(null)
// R12 §6.1：客户约束默认值初始化——区分"继承约束"与"显式修改"
// 用户改过的字段不被快照覆盖；切换客户重置（新客户按新底座初始化）
const touched = ref({ cash_floor: false, illiquid_cap: false })
// R11 §4.1 + R12 §6.1：运行结果返回的生效约束三列（客户底线/本次条件/最终生效值）
const effectiveConstraints = ref(null)

const canRun = computed(() => auth.can('analysis:run'))
// 结果过期：已有结果、且结果生成时的上下文版本 != 当前版本（客户/输入已变更）；
// R05/F03：与是否选客户解耦，独立试算改参数同样过期
const stale = computed(() => resultEpoch.value >= 0 && resultEpoch.value !== ws.epoch)

const SOLVER_LABEL = { optimal: '最优', infeasible: '不可行', suboptimal: '次优（启发式）', not_run: '未运行' }

// R05 §5：无解/违规原因中文化与去重——引擎输出的资产键（cash/bond/equity/alternatives）
// 映射为中文；同一原因只显示一次，技术原文可在详情中追溯
const ASSET_KEY_CN = { cash: '现金', bond: '固收', equity: '权益', alternatives: '另类', fixed_income: '固收', illiquid: '非流动' }
function cnReason(r) {
  let s = String(r)
  for (const [k, v] of Object.entries(ASSET_KEY_CN)) s = s.split(k).join(v)
  return s
}
const infeasList = computed(() => {
  const seen = new Set()
  const out = []
  for (const r of result.value?.infeasibility_reasons || []) {
    const zh = cnReason(r)
    if (!seen.has(zh)) { seen.add(zh); out.push(zh) }
  }
  return out
})
// R05 §5：成本与换手口径——无费率资料时交易成本显示"未计"，
// 未绑定当前组合时换手率无基准（不把 0 冒充换手）
const costKnown = computed(() => resultCtx.value?.cost === '按客户费率假设')
const hasCurrentBase = computed(() => !!resultCtx.value?.client_id)

// FEAT-20261024-29（R22 §5 工作包2 / REQ-0033）：SAA 送审状态
// 送审条件：有可行候选 + 客户绑定求解（独立试算无可追溯身份，不送审）
const canSubmitReview = computed(() =>
  state.value === 'ok' && !!resultCtx.value?.client_id && (result.value?.candidates?.length || 0) > 0)
const reviewSubmitting = ref(false)
const reviewMsg = ref('')
const reviewError = ref('')

// FEAT-20261024-29：送审材料——服务端可重放的完整快照（不伪造、不截字段）。
// inputs 为本次求解完整 payload（与 /api/analysis/saa 请求体一致，可确定性重放）；
// outputs.candidate_N 用嵌套 dict（非列表）——reviews.py 的 adjust 点路径解析
// 只走 dict，候选权重深路径 outputs.candidate_1.weights.cash 可达。
function buildReviewMaterial() {
  const payload = buildPayload()
  const cands = {}
  ;(result.value?.candidates || []).forEach((c, i) => {
    cands[`candidate_${i + 1}`] = {
      weights: { ...c.weights },
      expected_return: c.expected_return,
      volatility: c.volatility,
      cvar: c.cvar,
      turnover: c.turnover,
      transaction_cost: c.transaction_cost,
      binding_constraints: [...(c.binding_constraints || [])],
    }
  })
  return {
    client_id: resultCtx.value.client_id,
    as_of: resultCtx.value.as_of,
    holdings_as_of: resultCtx.value.holdings_as_of,
    engine_version: result.value.engine_version,
    mode: 'client_bound',
    inputs: payload,
    current_portfolio: currentPortfolio.value?.weights
      ? { weights: { ...currentPortfolio.value.weights }, total: currentPortfolio.value.total, as_of: currentPortfolio.value.asOf }
      : null,
    effective_constraints: effectiveConstraints.value,
    outputs: {
      solver_status: result.value.solver_status,
      ...cands,
    },
  }
}

async function submitReview() {
  reviewSubmitting.value = true
  reviewMsg.value = ''
  reviewError.value = ''
  try {
    const material = buildReviewMaterial()
    const r = await api.post('/api/business-reviews', {
      client_id: material.client_id,
      source_type: 'saa',
      title: `${ws.current?.display_name || material.client_id} 战略配置复核（候选 ${result.value.candidates.length} 个，资料截至 ${(material.as_of || '').slice(0, 10)}）`,
      material,
    })
    reviewMsg.value = `业务复核已创建（${r.review.id}）：SAA 材料快照已固化，等待专家决策`
  } catch (e) {
    reviewError.value = e.status === 403 ? `无权限创建业务复核：${e.message}` : `${e.code || 'error'}：${e.message}`
  } finally {
    reviewSubmitting.value = false
  }
}

// 表单任一输入变更 → 上下文版本号递增（已有结果据此判定过期）
const touch = () => ws.bumpEpoch()

async function loadSnapshot() {
  snapshotError.value = ''
  snapshotForbidden.value = false
  if (!ws.currentId) {
    snapshot.value = null
    return
  }
  try {
    snapshot.value = await api.get(`/api/clients/${encodeURIComponent(ws.currentId)}/constraint-snapshot`)
    // R12 §6.1：客户约束默认值初始化——快照权威值（小数）×100 回填表单默认；
    // 只覆盖用户未显式修改的字段（继承底座 vs 显式修改分开），避免 5%/30%
    // 硬编码默认与权威条款（如客户B 20%/20%）不一致导致"直接运行 422"
    const cons = snapshot.value?.constraints || {}
    if (!touched.value.cash_floor && cons.cash_floor != null) form.constraints.cash_floor = Math.round(cons.cash_floor * 100)
    if (!touched.value.illiquid_cap && cons.illiquid_cap != null) form.constraints.illiquid_cap = Math.round(cons.illiquid_cap * 100)
  } catch (e) {
    snapshot.value = null
    snapshotForbidden.value = e.status === 403
    snapshotError.value = e.message
  }
}

// 选定客户即取约束快照（求解前完成，切换客户自动失效旧快照）；
// R05/F03：切换客户同时清空旧持仓，避免旧客户持仓进入当前对照
// R12 §6.1：切换客户重置"显式修改"标记——新客户按新底座初始化默认值
watch(() => ws.currentId, () => {
  holdings.value = null
  holdingsError.value = ''
  holdingsForbidden.value = false
  touched.value = { cash_floor: false, illiquid_cap: false }
  effectiveConstraints.value = null
  loadSnapshot()
})

// 组装请求：百分比字段在此集中经 pctField 转换（唯一转换点），其余字段保持原刻度
function buildPayload() {
  const pctMap = (m) => Object.fromEntries(form.cma.asset_classes.map((a) => [a, pctField(m[a])]))
  const snap = snapshot.value
  const constraints = {
    min_weights: { cash: pctField(form.constraints.min_weights.cash) },
    max_weights: { alternatives: pctField(form.constraints.max_weights.alternatives) },
    cash_floor: pctField(form.constraints.cash_floor),
    illiquid_cap: pctField(form.constraints.illiquid_cap),
  }
  // R03/F02：客户绑定求解——快照的结构化约束与持仓状态进入引擎，不再只解"裸约束"
  const clientContext = { mode: snap ? 'client_bound' : 'standalone', source: snap ? 'constraint-snapshot' : 'manual_form' }
  if (snap) {
    const limits = snap.constraints?.asset_class_limits
    if (limits && Object.keys(limits).length) constraints.asset_class_limits = { ...limits }
    if (snap.current_weights) constraints.current_weights = { ...snap.current_weights }
    if (snap.fixed_illiquid_weights) constraints.fixed_illiquid_weights = { ...snap.fixed_illiquid_weights }
    // R11 §4.1：表单收紧值原样提交，服务端与权威底座做交集合并
    // （floor 取较大者 / cap 取较小者）——快照值不再覆盖表单输入；
    // 表单输入低于客户条款时由服务端按"放宽"422 拒绝。
    clientContext.client_id = snap.client_id
    clientContext.as_of = snap.as_of
  }
  return {
    cma: {
      asset_classes: [...form.cma.asset_classes],
      expected_returns: pctMap(form.cma.expected_returns),
      volatilities: pctMap(form.cma.volatilities),
      correlation_matrix: form.cma.correlation_matrix,
    },
    constraints,
    client_context: clientContext, // R03/F02：服务端审计可对账（client_id/as_of/mode）
    alpha: form.alpha,
    n_scenarios: form.n_scenarios,
    seed: form.seed,
    iterations: form.iterations,
  }
}

async function loadHoldings() {
  holdings.value = null
  holdingsError.value = ''
  holdingsForbidden.value = false
  try {
    holdings.value = await api.get(`/api/clients/${encodeURIComponent(ws.currentId)}/holdings`)
  } catch (e) {
    holdingsForbidden.value = e.status === 403
    holdingsError.value = e.message
  }
}

// 当前组合权重：市值 = quantity × price.amount（CNY 万元），按资产类别聚合（fixed_income→固收）
const currentPortfolio = computed(() => {
  if (!holdings.value) return null
  const totals = { cash: 0, bond: 0, equity: 0, alternatives: 0 }
  let total = 0
  for (const it of holdings.value.items || []) {
    const cls = HOLDINGS_CLASS_MAP[it.asset_class]
    if (!cls) continue
    const mv = (Number(it.quantity) || 0) * (Number(it.price?.amount) || 0)
    totals[cls] += mv
    total += mv
  }
  if (!(total > 0)) return { empty: true, asOf: holdings.value.as_of }
  const weights = {}
  for (const a of ASSETS) weights[a] = totals[a] / total
  return { weights, total, asOf: holdings.value.as_of }
})

// 差异 >= 5 个百分点高亮（当前 vs 候选共用同一判定）
const DIFF = 0.05
function diffCls(cur, w) {
  return cur != null && w != null && Math.abs(cur - w) >= DIFF ? 'diff' : ''
}
function curDiffCls(a, cur) {
  return (result.value?.candidates || []).some((c) => diffCls(cur, c.weights?.[a])) ? 'diff' : ''
}

async function run() {
  state.value = 'loading'
  errorText.value = ''
  result.value = null
  const epochAtRun = ws.epoch // R03/F03：请求前捕获上下文版本；结果身份对齐发起时刻
  try {
    if (ws.currentId) {
      // R03/F02/F03：持仓与约束快照求解前取齐（不再求解后才补对照）
      await Promise.all([loadHoldings(), loadSnapshot()])
    }
    const r = await api.post('/api/analysis/saa', buildPayload())
    result.value = r.result
    resultEpoch.value = epochAtRun
    // R11 §4.1 + R12 §6.1：消费服务端返回的生效约束三列（客户底线/本次条件/最终生效值）
    effectiveConstraints.value = r.effective_constraints || null
    const snap = snapshot.value
    resultCtx.value = snap
      ? {
          client_id: snap.client_id,
          display: ws.current?.display_name || snap.client_id,
          as_of: snap.as_of,
          holdings_as_of: snap.holdings_as_of,
          mode: '客户绑定求解',
          cost: snap.cost_assumptions === null ? '未计成本（无费率资料）' : '按客户费率假设',
        }
      : { mode: '独立试算（未绑定客户）', cost: '未计成本（无费率资料）' }
    if (r.result.candidates?.length) {
      state.value = 'ok'
    } else {
      // R12 §6.1：无解区分——引擎判定 infeasible（资料齐备、约束冲突）与
      // 数据未准备（not_established）分开展示，不混同
      state.value = r.result.solver_status === 'infeasible' ? 'infeasible' : 'empty'
      errorText.value = infeasList.value.join('；') || '无可行解'
    }
  } catch (e) {
    state.value = e.status === 403 ? 'forbidden' : 'error'
    errorText.value = e.message
  }
}
</script>

<template>
  <div class="pba-page">
    <!-- 页标题：eyebrow + 衬线标题 + 一句业务问题（REQ-0033@r2） -->
    <header class="page-heading">
      <div>
        <div class="pba-eyebrow">STRATEGIC ALLOCATION</div>
        <h1 class="pba-h1">战略资产配置</h1>
        <p class="pba-sub">在客户约束底线上求解候选配置——不静默放宽、次优如实标注、结果身份可追溯。</p>
      </div>
      <span class="pba-chip pba-chip-gold">{{ ws.currentId ? (ws.current?.display_name || ws.currentId) : '独立试算' }}</span>
    </header>

    <!-- REQ-0033@r2 主从布局：左侧约束编辑器（1） + 右侧结果工作区（2） -->
    <div class="alloc-grid">
      <!-- ============ 左：约束编辑器 ============ -->
      <aside class="pba-card editor-pane">
        <h3 class="pba-h3">约束编辑器</h3>
        <div class="pba-grid-inputs cols-2">
          <label class="pba-field">现金下限（%）
            <input v-model.number="form.constraints.cash_floor" type="number" step="1" min="0" max="100" @change="touched.cash_floor = true; touch()" />
          </label>
          <label class="pba-field">非流动上限（%）
            <input v-model.number="form.constraints.illiquid_cap" type="number" step="1" min="0" max="100" @change="touched.illiquid_cap = true; touch()" />
          </label>
          <label class="pba-field">另类上限（%）
            <input v-model.number="form.constraints.max_weights.alternatives" type="number" step="5" min="0" max="100" @change="touch" />
          </label>
          <label class="pba-field">现金资产下限（%）
            <input v-model.number="form.constraints.min_weights.cash" type="number" step="1" min="0" max="100" @change="touch" />
          </label>
        </div>

        <details class="adv">
          <summary>高级设置（CMA 与求解参数）</summary>
          <div class="pba-grid-inputs cols-2">
            <label class="pba-field">随机种子<input v-model.number="form.seed" type="number" step="1" @change="touch" /></label>
            <label class="pba-field">CVaR 置信水平 α（0-1）<input v-model.number="form.alpha" type="number" step="0.01" min="0" max="1" @change="touch" /></label>
            <label class="pba-field">场景数<input v-model.number="form.n_scenarios" type="number" step="50" min="1" @change="touch" /></label>
            <label class="pba-field">迭代次数<input v-model.number="form.iterations" type="number" step="50" min="1" @change="touch" /></label>
          </div>
          <h4 class="pba-h4">CMA（资本市场假设）· 每类两个输入：期望收益 / 波动率（%）</h4>
          <div class="pba-grid-inputs cols-2">
            <label v-for="a in ASSETS" :key="a" class="pba-field">
              {{ CLASS_META[a].label }}
              <span class="row">
                <input v-model.number="form.cma.expected_returns[a]" type="number" step="0.5" @change="touch" />
                <input v-model.number="form.cma.volatilities[a]" type="number" step="0.5" @change="touch" />
              </span>
            </label>
          </div>
        </details>

        <!-- R03/F02：客户约束快照（选定客户后自动加载；结构化约束进入求解） -->
        <div v-if="ws.currentId && snapshot" class="snap" data-testid="constraint-snapshot">
          <h4 class="pba-h4">客户约束快照（授权后端生成 · 资料截至 {{ (snapshot.as_of || '').slice(0, 10) }}）</h4>
          <div class="snap-grid">
            <div>
              <b>结构化约束（与本次条件取交集）</b>
              <ul>
                <li v-if="Object.keys(snapshot.constraints?.asset_class_limits || {}).length">
                  各资产类别上限：{{ fmtPct(snapshot.constraints.asset_class_limits.equity) }}（客户底线，与表单值取更严者）
                </li>
                <li>非流动上限：客户底线 {{ fmtPct(snapshot.constraints.illiquid_cap) }} · 本次条件 {{ fmtPct(pctToDecimal(form.constraints.illiquid_cap)) }} · 生效取更严者</li>
                <li>现金下限：客户底线 {{ fmtPct(snapshot.constraints.cash_floor) }} · 本次条件 {{ fmtPct(pctToDecimal(form.constraints.cash_floor)) }} · 生效取更严者</li>
              </ul>
            </div>
            <div>
              <b>当前组合权重</b>
              <ul>
                <li v-for="a in ASSETS" :key="a">{{ CLASS_META[a].label }}：{{ fmtPct(snapshot.current_weights?.[a]) }}</li>
              </ul>
            </div>
            <div>
              <b>不可售非流动锁定</b>
              <ul>
                <li v-for="a in ASSETS" :key="a">
                  {{ CLASS_META[a].label }}：{{ fmtPct(snapshot.fixed_illiquid_weights?.[a]) }}
                  <span v-if="(snapshot.fixed_illiquid_weights?.[a] || 0) > snapshot.constraints?.illiquid_cap" class="conflict">超限</span>
                </li>
              </ul>
            </div>
          </div>
          <div v-if="snapshot.unclassified_warning" class="snap-warn" data-testid="unclassified-warning">
            数据质量警示：{{ snapshot.unclassified_warning }}
          </div>
          <div v-if="snapshot.unstructured_restrictions?.length" class="snap-warn">
            未结构化条款（不参与求解，需业务确认）：
            <span v-for="(u, i) in snapshot.unstructured_restrictions" :key="i">{{ u.text }}；</span>
          </div>
          <div class="snap-cost">成本假设：{{ snapshot.cost_assumptions === null ? '未计成本（无费率资料，不默认 0）' : '按客户费率' }}</div>
        </div>
        <StateBox v-else-if="ws.currentId && snapshotError" :state="snapshotForbidden ? 'forbidden' : 'error'" title="约束快照加载失败" :detail="snapshotError" />

        <div class="runrow">
          <button class="pba-btn pba-btn-primary run-btn" :disabled="!canRun || state === 'loading'" @click="run">
            {{ state === 'loading' ? '计算中…' : '运行引擎（可重放）' }}
          </button>
          <span v-if="!canRun" class="deny pba-chip pba-chip-risk">计算需 admin/expert 角色；当前 {{ auth.role || '未登录' }} 只读查看</span>
        </div>
      </aside>

      <!-- ============ 右：结果工作区 ============ -->
      <section class="workspace-pane">
        <section v-if="state === 'loading'" class="pba-card"><StateBox state="loading" title="SAA 引擎计算中" /></section>
        <section v-else-if="state === 'forbidden'" class="pba-card"><StateBox state="forbidden" title="无权限运行" :detail="errorText" /></section>
        <section v-else-if="state === 'error'" class="pba-card"><StateBox state="error" title="运行失败" :detail="errorText" /></section>
        <section v-else-if="state === 'infeasible'" class="pba-card">
          <!-- R12 §6.1：无可行解——资料已齐、约束冲突；与数据未准备（empty）分开 -->
          <StateBox state="infeasible" title="无可行解" :detail="errorText || '约束冲突；引擎不静默放宽（E02）'" />
          <div v-if="result?.relaxation_options?.length" class="infeas">
            可选放宽：{{ result.relaxation_options.join('；') }}（需人工确认，不自动放宽）
          </div>
          <div v-if="effectiveConstraints" class="effbox" data-testid="effective-constraints">
            <b>生效约束（本次求解实际使用）</b>
            <table class="pba-table eff-tbl">
              <thead><tr><th>维度</th><th>客户底线</th><th>本次条件</th><th>最终生效</th></tr></thead>
              <tbody>
                <tr>
                  <td>现金下限</td>
                  <td>{{ fmtPct(effectiveConstraints.cash_floor?.authoritative) }}</td>
                  <td>{{ effectiveConstraints.cash_floor?.requested == null ? '—（未提交，按客户底线）' : fmtPct(effectiveConstraints.cash_floor.requested) }}</td>
                  <td><b>{{ fmtPct(effectiveConstraints.cash_floor?.effective) }}</b></td>
                </tr>
                <tr>
                  <td>非流动上限</td>
                  <td>{{ fmtPct(effectiveConstraints.illiquid_cap?.authoritative) }}</td>
                  <td>{{ effectiveConstraints.illiquid_cap?.requested == null ? '—（未提交，按客户底线）' : fmtPct(effectiveConstraints.illiquid_cap.requested) }}</td>
                  <td><b>{{ fmtPct(effectiveConstraints.illiquid_cap?.effective) }}</b></td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
        <section v-else-if="state === 'empty'" class="pba-card">
          <StateBox state="not_established" title="无可行候选" :detail="errorText || '约束冲突；引擎不静默放宽（E02）'" />
          <div v-if="result?.relaxation_options?.length" class="infeas">
            可选放宽：{{ result.relaxation_options.join('；') }}（需人工确认，不自动放宽）
          </div>
        </section>
        <section v-else-if="state === 'idle'" class="pba-card"><StateBox state="empty" detail="设置参数后运行引擎生成候选" /></section>

        <section v-else-if="result" class="pba-card">
          <h3 class="pba-h3">引擎结果 <span class="ver">{{ result.engine_version }} · seed={{ result.seed }} · α={{ result.alpha }} · {{ SOLVER_LABEL[result.solver_status] || result.solver_status }}</span></h3>

          <!-- R03/F03：结果身份——这个结果针对谁、什么资料、什么模式，与结果一起固定 -->
          <div class="identity" data-testid="result-identity">
            <template v-if="resultCtx?.client_id">
              针对：{{ resultCtx.display }}（{{ resultCtx.client_id }}） · 资料截至 {{ (resultCtx.as_of || '').slice(0, 10) }} ·
              持仓截至 {{ (resultCtx.holdings_as_of || '').slice(0, 10) }} · {{ resultCtx.mode }} · 成本：{{ resultCtx.cost }}
            </template>
            <template v-else>针对：{{ resultCtx?.mode || '独立试算' }} · 成本：{{ resultCtx?.cost || '未计' }}</template>
          </div>

          <!-- R05 §5：求解质量与资料质量分开表述，不再借用通用"部分数据"标签 -->
          <div v-if="result.solver_status === 'suboptimal'" class="warnbox">
            求解质量：次优（启发式）——未达到可证明最优，结果如实标注，可调整参数或种子后重试 ·
            资料质量：{{ resultCtx?.cost || '未计成本（无费率资料）' }}
          </div>
          <!-- R12 §6.1：生效约束三列数值（客户底线/本次条件/最终生效值）——消费后端实际值 -->
          <div v-if="effectiveConstraints" class="effbox" data-testid="effective-constraints">
            <b>生效约束（本次求解实际使用）</b>
            <table class="pba-table eff-tbl">
              <thead><tr><th>维度</th><th>客户底线</th><th>本次条件</th><th>最终生效</th></tr></thead>
              <tbody>
                <tr>
                  <td>现金下限</td>
                  <td>{{ fmtPct(effectiveConstraints.cash_floor?.authoritative) }}</td>
                  <td>{{ effectiveConstraints.cash_floor?.requested == null ? '—（未提交，按客户底线）' : fmtPct(effectiveConstraints.cash_floor.requested) }}</td>
                  <td><b>{{ fmtPct(effectiveConstraints.cash_floor?.effective) }}</b></td>
                </tr>
                <tr>
                  <td>非流动上限</td>
                  <td>{{ fmtPct(effectiveConstraints.illiquid_cap?.authoritative) }}</td>
                  <td>{{ effectiveConstraints.illiquid_cap?.requested == null ? '—（未提交，按客户底线）' : fmtPct(effectiveConstraints.illiquid_cap.requested) }}</td>
                  <td><b>{{ fmtPct(effectiveConstraints.illiquid_cap?.effective) }}</b></td>
                </tr>
              </tbody>
            </table>
          </div>
          <StateBox v-if="stale" state="stale" detail="客户或输入已变更，以下结果可能过期，请重新运行" />

          <h4 class="pba-h4">配置图（各资产类别占比）</h4>
          <div class="legend">
            <span v-for="a in ASSETS" :key="a" class="lg"><i :style="{ background: CLASS_META[a].color }" />{{ CLASS_META[a].label }}</span>
          </div>
          <div class="stacks">
            <div v-if="currentPortfolio?.weights" class="stk">
              <span class="stk-l">当前组合</span>
              <div class="stk-bar">
                <div
                  v-for="a in ASSETS" :key="a" class="seg"
                  :style="{ width: (currentPortfolio.weights[a] * 100) + '%', background: CLASS_META[a].color }"
                >
                  <span v-if="currentPortfolio.weights[a] >= 0.08">{{ fmtPct(currentPortfolio.weights[a]) }}</span>
                </div>
              </div>
            </div>
            <div v-for="(c, i) in result.candidates" :key="i" class="stk">
              <span class="stk-l">候选 {{ i + 1 }}</span>
              <div class="stk-bar">
                <div
                  v-for="a in ASSETS" :key="a" class="seg"
                  :style="{ width: ((c.weights?.[a] || 0) * 100) + '%', background: CLASS_META[a].color }"
                >
                  <span v-if="(c.weights?.[a] || 0) >= 0.08">{{ fmtPct(c.weights?.[a] || 0) }}</span>
                </div>
              </div>
            </div>
          </div>

          <template v-if="ws.currentId">
            <h4 class="pba-h4">当前组合 vs 候选方案</h4>
            <StateBox v-if="holdingsError" :state="holdingsForbidden ? 'forbidden' : 'error'" title="持仓加载失败" :detail="holdingsError" />
            <StateBox v-else-if="!currentPortfolio || currentPortfolio.empty" state="empty" title="当前组合权重不可用" detail="持仓为空或市值为 0，无法计算当前组合权重" />
            <template v-else>
              <div class="meta">总市值 {{ fmtWan(currentPortfolio.total) }} 万元 · 持仓截至 {{ fmtDateTime(currentPortfolio.asOf) }}（CNY 万元）</div>
              <div class="pba-table-wrap">
                <table class="pba-table">
                  <thead>
                    <tr>
                      <th>资产类别</th>
                      <th>当前</th>
                      <th v-for="(c, i) in result.candidates" :key="i">候选 {{ i + 1 }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="a in ASSETS" :key="a">
                      <td><span class="dot" :style="{ background: CLASS_META[a].color }" />{{ CLASS_META[a].label }}</td>
                      <td :class="curDiffCls(a, currentPortfolio.weights[a])">{{ fmtPct(currentPortfolio.weights[a]) }}</td>
                      <td v-for="(c, i) in result.candidates" :key="i" :class="diffCls(currentPortfolio.weights[a], c.weights?.[a])">
                        {{ fmtPct(c.weights?.[a] ?? 0) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <div class="meta dim">差异 ≥ 5 个百分点的单元格已高亮</div>
            </template>
          </template>
          <div v-else class="note">未选择客户，无法对照当前组合（独立试算）</div>

          <h4 class="pba-h4">候选指标</h4>
          <div v-for="(c, i) in result.candidates" :key="i" class="cand">
            <div class="ch">候选 {{ i + 1 }}</div>
            <div class="metrics">
              <span>预期收益 <b>{{ fmtPct(c.expected_return) }}</b></span>
              <span>波动率 <b>{{ fmtPct(c.volatility) }}</b></span>
              <span>CVaR（尾部损失）<b>{{ fmtPct(c.cvar) }}</b></span>
              <span>换手率 <b>{{ hasCurrentBase ? fmtPct(c.turnover) : '—（无当前组合基准）' }}</b></span>
              <span>交易成本 <b>{{ costKnown ? fmtPct(c.transaction_cost) : '未计（无费率资料）' }}</b></span>
            </div>
            <div v-if="c.binding_constraints?.length" class="bind">绑定约束：{{ c.binding_constraints.join('、') }}</div>
          </div>

          <div v-if="infeasList.length" class="warnbox">{{ infeasList.join('；') }}</div>

          <!-- FEAT-20261024-29（R22 §5 工作包2 / REQ-0033）：SAA 送审入口——
               当前/候选 → 差异对照（上方）→ 专家复核链。仅客户绑定求解且有可行候选时出现；
               独立试算（无可追溯身份）与无候选（无可送审方案）不出现入口，不伪造成功按钮。 -->
          <div v-if="canSubmitReview" class="submitbox" data-testid="saa-submit-review">
            <h4 class="pba-h4">送专家复核</h4>
            <p class="dim">
              把本次求解（输入参数 + 候选方案 + 当前组合对照 + 生效约束）作为材料快照送入业务复核链：
              专家类型化决策 → 冻结固化（material_hash）→ 报告。材料与本次结果同源同快照。
            </p>
            <div class="runrow">
              <button class="pba-btn pba-btn-primary" :disabled="reviewSubmitting || stale" @click="submitReview">
                {{ reviewSubmitting ? '送审中…' : '送专家复核' }}
              </button>
              <span v-if="stale" class="deny">结果已过期（输入或客户已变更），请重新运行后再送审</span>
            </div>
            <p v-if="reviewMsg" class="okmsg">{{ reviewMsg }}</p>
            <p v-if="reviewError" class="errmsg">{{ reviewError }}</p>
          </div>
          <p v-else-if="state === 'ok' && !hasCurrentBase" class="note dim">
            独立试算结果不送审（未绑定客户，无可追溯身份）；如需走复核链，请先选择客户并重新运行
          </p>
        </section>
      </section>
    </div>
  </div>
</template>

<style scoped>
/* REQ-0033@r2：约束编辑器（1） / 结果工作区（2） 主从布局 */
.page-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; }
.alloc-grid { display: grid; grid-template-columns: 1fr 2fr; gap: var(--pba-card-gap); align-items: start; }
.editor-pane { display: flex; flex-direction: column; gap: 12px; position: sticky; top: 16px; }
.workspace-pane { display: flex; flex-direction: column; gap: var(--pba-card-gap); min-width: 0; }

.cols-2 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.row { display: flex; gap: 4px; min-width: 0; }
.row input { flex: 1 1 0; }
.ver { font-size: 11px; color: var(--pba-muted); font-weight: 400; }
.runrow { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: auto; padding-top: 4px; }
.run-btn { width: 100%; }
.deny { font-size: 11px; }
.adv { border: 1px dashed #CAD3CF; border-radius: var(--pba-radius-sm); padding: 10px 12px; }
.adv summary { cursor: pointer; font-size: 13px; color: var(--pba-ink); font-weight: 700; }
.adv .pba-grid-inputs { margin-top: 12px; }
.legend { display: flex; gap: 14px; flex-wrap: wrap; font-size: 12px; color: var(--pba-ink); margin-bottom: 8px; }
.lg i { display: inline-block; width: 10px; height: 10px; border-radius: 2px; margin-right: 4px; }
.stacks { display: flex; flex-direction: column; gap: 6px; }
.stk { display: flex; align-items: center; gap: 8px; }
.stk-l { flex: 0 0 72px; width: 72px; font-size: 12px; color: var(--pba-ink); text-align: right; }
.stk-bar { flex: 1 1 auto; display: flex; height: 22px; border-radius: 5px; overflow: hidden; background: #EEF1EE; min-width: 0; }
.seg { height: 100%; min-width: 0; display: flex; align-items: center; justify-content: center; overflow: hidden; }
.seg span { font-size: 11px; color: #16223A; white-space: nowrap; }
.meta { font-size: 12px; color: var(--pba-muted); margin-bottom: 8px; }
.meta.dim { color: var(--pba-muted); opacity: .8; margin: 6px 0 0; }
.note { font-size: 12px; color: var(--pba-muted); background: #FAFBF9; border: 1px solid var(--pba-line); border-radius: 7px; padding: 8px 12px; margin-top: 4px; }
.pba-table td.diff { background: var(--pba-gold-soft); color: #8A6D2A; font-weight: 700; }
.dot { display: inline-block; width: 8px; height: 8px; border-radius: 2px; margin-right: 6px; }
.cand { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 12px; margin-bottom: 12px; background: #FAFBF9; }
.ch { font-weight: 700; font-size: 13px; color: var(--pba-ink); margin-bottom: 8px; font-family: var(--pba-font-title); }
.metrics { display: flex; gap: 16px; flex-wrap: wrap; font-size: 12px; color: var(--pba-muted); }
.metrics b { color: var(--pba-ink); font-weight: 700; margin-left: 2px; }
.bind { font-size: 12px; color: var(--pba-orange); margin-top: 6px; }
.warnbox { font-size: 12px; color: var(--pba-orange); background: var(--pba-orange-soft); border: 1px solid #E8DCB8; border-radius: 7px; padding: 8px 12px; }
.infeas { font-size: 12px; color: var(--pba-red); margin-top: 8px; }
/* R03/F02/F03：约束快照卡与结果身份行 */
.snap { border: 1px solid var(--pba-line); background: #FAFBF9; border-radius: var(--pba-radius-sm); padding: 12px 14px; }
.snap-grid { display: grid; grid-template-columns: 1fr; gap: 12px; font-size: 12px; color: var(--pba-ink); }
.snap-grid b { display: block; margin-bottom: 4px; color: var(--pba-ink); }
.snap-grid ul { margin: 0; padding-left: 16px; display: flex; flex-direction: column; gap: 2px; color: var(--pba-muted); }
.snap-warn { font-size: 12px; color: var(--pba-orange); background: var(--pba-orange-soft); border: 1px solid #E8DCB8; border-radius: 7px; padding: 6px 10px; margin-top: 8px; }
.snap-cost { font-size: 12px; color: var(--pba-muted); margin-top: 6px; }
.conflict { color: var(--pba-red); font-weight: 700; margin-left: 4px; }
/* R12 §6.1：生效约束三列表格 */
.effbox { border: 1px solid var(--pba-line); background: #FAFBF9; border-radius: var(--pba-radius-sm); padding: 10px 14px; margin-bottom: 12px; font-size: 12px; color: var(--pba-ink); }
.effbox b { display: block; margin-bottom: 6px; color: var(--pba-ink); }
.eff-tbl { min-width: 420px; }
.identity { font-size: 12px; color: var(--pba-muted); background: var(--pba-emerald-soft); border: 1px solid #CBE4D9; border-radius: 7px; padding: 6px 10px; margin-bottom: 10px; }
/* FEAT-20261024-29：SAA 送审入口 */
.submitbox { border: 1px solid #E8D8A0; background: var(--pba-gold-soft); border-radius: var(--pba-radius-sm); padding: 12px 14px; margin-top: 14px; }
.submitbox .pba-h4 { margin-bottom: 6px; }
.submitbox .dim { font-size: 12px; color: #8A6D2A; margin: 0 0 8px; line-height: 1.6; }
.submitbox .runrow { margin-top: 0; }
.okmsg { font-size: 12px; color: var(--pba-emerald); background: var(--pba-emerald-soft); border-radius: 6px; padding: 6px 10px; margin: 8px 0 0; }
.errmsg { font-size: 12px; color: var(--pba-red); background: var(--pba-red-soft); border-radius: 6px; padding: 6px 10px; margin: 8px 0 0; }
@media (max-width: 1180px) {
  .alloc-grid { grid-template-columns: 1fr; }
  .editor-pane { position: static; }
}
</style>
