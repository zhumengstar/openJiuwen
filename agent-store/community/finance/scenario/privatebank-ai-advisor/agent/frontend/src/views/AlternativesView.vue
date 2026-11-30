<script setup>
// REQ-0034 /alternatives：资产工作台 + 估值引擎（质量检查先行，四方法适配）
// FEAT-20261017-10 R02/UX06：UX01 显式导入 StateBox；客户资产上下文（holdings）；
// 逐期现金流可编辑；方法对比与区间图（非统计区间如实标注）；质量标志中文化；
// 币种单位（CNY 万元）；权限门禁与结果过期标记；输入标注"用户声明（尚未核验）"。
// FEAT-20261023-24（REQ-0034@r2 / CR §5.3）：恢复历史布局——资产主从（左资产列表 +
// 右估值与结果）、方法卡、参数折叠。业务数据流与状态机完全不变。
// FEAT-20261024-25（R20/FIELD-WIDTH）：估值工作区改容器查询降列——
// 1280 助手常驻时 viewport 断点不反映实际可用宽度，按 work-pane 容器宽降两列。
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api } from '../api'
import { useAuthStore } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'
import StateBox from '../components/StateBox.vue'
import { fmtWan, todayLocal } from '../lib/format'

const auth = useAuthStore()
const ws = useWorkspaceStore()

const form = reactive({
  asset_id: 'PE-1',
  // R03/F03：业务日期统一 todayLocal()（本地时区）；toISOString 是 UTC 日期，8 点前差一天
  quality: { as_of_date: todayLocal(), nav_date: '', max_nav_age_days: 90, has_financials: true, has_cashflow: true, has_terms: true, has_market_price: false },
  book_value: 1000,
  comps: [{ asset_id: 'C1', multiple: 10.0, metric_value: 100.0 }],
  dcf_cashflows: [{ period: 1, amount: 120 }, { period: 2, amount: 120 }, { period: 3, amount: 120 }],
  discount_rate: 0.12,
  exit_multiple: null,
  exit_metric_value: null,
  terminal_growth: null,
  secondary_discount: null,
})
const state = ref('idle') // idle/loading/ok/error/forbidden
const result = ref(null)
const errorText = ref('')
const resultEpoch = ref(-1)
// R05/F03：stale 与是否选客户解耦——未选客户（独立试算）改参数同样过期
const stale = computed(() => resultEpoch.value >= 0 && resultEpoch.value !== ws.epoch)
// R05/F03：结果身份——结果生成时绑定的客户，防止切换客户后把旧结果挂到新客户名下
const resultClientId = ref('')
// R06 §4.4：输入快照——估值发起时的完整输入深拷贝；复核材料只从本快照组装，
// 不再从当前 form 拼（后续编辑/增删期数不影响已固化的材料合同）
const resultInputs = ref(null)

const holdings = ref([])
const holdingsState = ref('loading')
const holdingsError = ref('')

const QUALITY_CN = {
  nav_stale: 'NAV 陈旧（超过最大容忍天数）',
  financials_missing: '财务报表缺失',
  cashflow_missing: '现金流缺失',
  terms_missing: '权利/债务/退出条款缺失',
  no_market_price: '无活跃市场报价',
}
const METHOD_CN = { comparables: '可比法', exit_multiple: '退出倍数法', dcf: '现金流折现（DCF）', secondary_discount: '次级折价法' }

// R05 §5：方法核心输入格式化——键中文化、数值修剪（288.2197521865889 → 288.22），
// 不再让长串原始值挤满表格
const INPUT_KEY_CN = {
  multiple: '倍数', metric_value: '指标值', value_low: '下界', value_high: '上界', value: '中心值',
  discount_rate: '折现率', cashflows: '现金流', periods: '期数', book_value: '账面值',
  nav: 'NAV', nav_date: 'NAV日期', secondary_discount: '次级折价', exit_multiple: '退出倍数', exit_metric_value: '退出指标值',
  terminal_growth: '终值增长',
}
function fmtInputVal(v) {
  if (typeof v === 'number') return fmtWan(v)
  if (Array.isArray(v)) return `[${v.length}项]`
  return v == null ? '—' : String(v)
}
function inputsSummary(inputsUsed) {
  return Object.entries(inputsUsed || {}).map(([k, v]) => `${INPUT_KEY_CN[k] || k}=${fmtInputVal(v)}`).join('，') || '—'
}

const altAssets = computed(() => holdings.value.filter((h) => h.asset_class === 'alternatives'))

async function loadHoldings() {
  if (!ws.currentId) { holdingsState.value = 'empty'; holdings.value = []; return }
  holdingsState.value = 'loading'
  holdingsError.value = ''
  try {
    const r = await api.get(`/api/clients/${encodeURIComponent(ws.currentId)}/holdings`)
    holdings.value = r.items || []
    holdingsState.value = 'ok'
  } catch (e) {
    holdingsError.value = e.message || '持仓加载失败'
    holdingsState.value = e.status === 403 ? 'forbidden' : 'error'
  }
}

onMounted(() => { loadHoldings() })
// R05/F03：切换客户立即重载持仓（旧客户持仓不残留、不错绑对照）
watch(() => ws.currentId, () => { loadHoldings() })

function mvOf(h) { return Number(h.quantity) * Number(h.price?.amount || 0) }

function pickAsset(h) {
  form.asset_id = h.asset_id
  form.book_value = Math.round(mvOf(h) * 100) / 100
  ws.bumpEpoch()
}

function addFlow() {
  form.dcf_cashflows.push({ period: form.dcf_cashflows.length + 1, amount: 120 })
  ws.bumpEpoch() // R06 §4.4：数组增删与参数改动同样使结果过期
}
function removeFlow(i) {
  if (form.dcf_cashflows.length > 1) {
    form.dcf_cashflows.splice(i, 1)
    ws.bumpEpoch() // R06 §4.4：删除一期也失效（不能拿 3 期输出配 4 期新输入）
  }
}

// 方法分歧幅度（前端由适用方法值计算，非后端字段）：最大最小差 / 中心值
const divergence = computed(() => {
  if (!result.value) return null
  const vals = (result.value.methods || []).filter((m) => m.applicable && m.value != null).map((m) => m.value)
  if (vals.length < 2 || !result.value.weighted_central) return null
  const max = Math.max(...vals), min = Math.min(...vals)
  return Math.round(((max - min) / Math.abs(result.value.weighted_central)) * 1000) / 10
})

function bump() { ws.bumpEpoch() }

async function run() {
  state.value = 'loading'
  errorText.value = ''
  const epochAtRun = ws.epoch // R03/F03：请求前捕获（结果身份对齐发起时上下文）
  const clientAtRun = ws.currentId // R05/F03：捕获发起时客户，结果身份与客户绑定
  try {
    // R05/F03：请求前深拷贝输入（comps/flows 展开为新对象），提交后用户继续编辑不影响已发请求
    const payload = {
      asset_id: form.asset_id,
      quality: { ...form.quality, nav_date: form.quality.nav_date || null },
      book_value: form.book_value,
      comps: form.comps.filter((c) => c.asset_id && c.multiple != null && c.metric_value != null).map((c) => ({ ...c })),
      dcf_cashflows: form.dcf_cashflows.filter((f) => f.amount != null).map((f) => ({ ...f })),
      discount_rate: form.discount_rate,
      exit_multiple: form.exit_multiple === '' || form.exit_multiple == null ? null : Number(form.exit_multiple),
      exit_metric_value: form.exit_metric_value === '' || form.exit_metric_value == null ? null : Number(form.exit_metric_value),
      terminal_growth: form.terminal_growth === '' || form.terminal_growth == null ? null : Number(form.terminal_growth),
      secondary_discount: form.secondary_discount === '' || form.secondary_discount == null ? null : Number(form.secondary_discount),
    }
    const r = await api.post('/api/analysis/valuation', payload)
    result.value = r.result
    resultEpoch.value = epochAtRun
    resultClientId.value = clientAtRun
    resultInputs.value = payload // R06 §4.4：固化发起时输入快照（与结果同身份）
    reviewMsg.value = ''
    reviewError.value = ''
    state.value = 'ok'
  } catch (e) {
    errorText.value = `${e.code || 'error'}: ${e.message}`
    state.value = e.status === 403 ? 'forbidden' : 'error'
  }
}

// ---- R03/F05：业务复核入口——估值结果生成材料草稿，交业务专家修订/冻结 ----
const reviewCreating = ref(false)
const reviewMsg = ref('')
const reviewError = ref('')

async function createBusinessReview() {
  if (!ws.currentId) {
    reviewError.value = '未选择客户：业务复核必须绑定具体客户（独立试算结果不进入复核流）'
    return
  }
  if (!result.value) return
  // R05/F03：stale（客户或输入已变更）或结果客户 != 当前客户时禁止创建——
  // 过期/错绑结果固化进复核流会把旧材料挂到新客户名下
  if (stale.value || resultClientId.value !== ws.currentId) {
    reviewError.value = '结果已过期或客户已切换：请重新估值后再创建业务复核（过期结果不进入复核流）'
    return
  }
  reviewCreating.value = true
  reviewError.value = ''
  try {
    // 材料快照：输入 + 引擎版本 + 输出（服务端创建时固化，后续修订留痕不静默改数）
    // R06 §4.4 + R08 §3.5（R07§4.5）：inputs 一律取 resultInputs（发起估值时的
    // 完整输入快照）全量浅拷贝——不再手工字段白名单，四个估值方法参数
    // （terminal_growth/exit_multiple/exit_metric_value/secondary_discount）
    // 与任何未来新增输入都随快照进入材料，复核可确定性重放（902.36 不变 644.11）。
    const inputs = resultInputs.value || {}
    const material = {
      asset_id: inputs.asset_id || form.asset_id,
      engine_version: result.value.engine_version,
      as_of_date: (inputs.quality || form.quality).as_of_date,
      inputs: { ...inputs },
      outputs: {
        methods: result.value.methods,
        weighted_central: result.value.weighted_central,
        range_low: result.value.range_low,
        range_high: result.value.range_high,
        quality_flags: result.value.quality_flags || [],
        expert_review_reasons: result.value.expert_review_reasons || [],
      },
    }
    const r = await api.post('/api/business-reviews', {
      client_id: ws.currentId,
      asset_id: material.asset_id,
      source_type: 'valuation',
      title: `${material.asset_id} 估值复核（基准日 ${material.as_of_date}）`,
      material,
    })
    reviewMsg.value = `业务复核已创建（${r.review.id}）：材料快照已固化，等待专家修订`
  } catch (e) {
    reviewError.value = e.status === 403 ? `无权限创建业务复核：${e.message}` : `${e.code || 'error'}：${e.message}`
  } finally {
    reviewCreating.value = false
  }
}

// 区间图定位：把值映射到 0—100% 轨道（含 5% 边距）
const track = computed(() => {
  const r = result.value
  if (!r || r.range_low == null || r.range_high == null || r.range_high <= r.range_low) return null
  const vals = [r.range_low, r.range_high, r.book_value]
  for (const m of r.methods || []) if (m.applicable && m.value != null) vals.push(m.value)
  const min = Math.min(...vals), max = Math.max(...vals)
  const span = (max - min) || 1
  const pad = span * 0.08
  const lo = min - pad, hi = max + pad
  const pos = (v) => `${((v - lo) / (hi - lo)) * 100}%`
  return {
    lo, hi, pos,
    rangeLeft: pos(r.range_low), rangeWidth: `${((r.range_high - r.range_low) / (hi - lo)) * 100}%`,
    // R03/F06：每方法一行；核心参数入 title 详情（悬浮可见）
    marks: (r.methods || []).filter((m) => m.applicable && m.value != null).map((m) => ({
      key: m.method,
      label: METHOD_CN[m.method] || m.method,
      left: pos(m.value),
      value: m.value,
      detail: `${METHOD_CN[m.method] || m.method}：${inputsSummary(m.inputs_used)}`,
    })),
    centralLeft: r.weighted_central != null ? pos(r.weighted_central) : null,
    bookLeft: r.book_value > 0 ? pos(r.book_value) : null,
  }
})
</script>

<template>
  <div class="pba-page">
    <!-- 页标题：eyebrow + 衬线标题 + 一句业务问题（REQ-0034@r2） -->
    <header class="page-heading">
      <div>
        <div class="pba-eyebrow">ALTERNATIVES VALUATION</div>
        <h1 class="pba-h1">另类资产估值</h1>
        <p class="pba-sub">质量检查先行、四方法适配；区间如实标注驱动来源，分歧送专家复核。币种单位：人民币万元。</p>
      </div>
      <span class="pba-chip pba-chip-gold">{{ ws.currentId ? (ws.current?.display_name || ws.currentId) : '独立试算' }}</span>
    </header>

    <StateBox v-if="stale" state="stale" detail="客户或输入已变更，以下结果可能过期，请重新估值" />

    <!-- REQ-0034@r2 主从布局：左资产列表（主选择） + 右估值工作区 -->
    <div class="alt-grid">
      <!-- ============ 左：资产主列表 ============ -->
      <aside class="pba-card asset-pane">
        <h3 class="pba-h3">客户另类资产 <span class="dim">（点击填入估值表单）</span></h3>
        <StateBox v-if="holdingsState === 'loading'" state="loading" />
        <StateBox v-else-if="holdingsState === 'forbidden'" state="forbidden" :detail="holdingsError" />
        <StateBox v-else-if="holdingsState === 'error'" state="error" :detail="holdingsError" />
        <StateBox v-else-if="holdingsState === 'empty'" state="empty" detail="从顶部选择客户查看其另类资产持仓；未选择时按独立试算进行" />
        <template v-else-if="holdingsState === 'ok'">
          <StateBox v-if="!altAssets.length" state="empty" detail="该客户暂无另类资产持仓" />
          <div v-else class="assetlist">
            <button v-for="h in altAssets" :key="h.asset_id" class="asset" :class="{ picked: form.asset_id === h.asset_id }" @click="pickAsset(h)">
              <b>{{ h.asset_id }}</b>
              <span>数量 {{ fmtWan(h.quantity) }} · 市值约 {{ fmtWan(mvOf(h)) }} 万元</span>
              <span class="badges">
                <em v-if="h.illiquid" class="b-ill">非流动</em>
                <em v-if="h.tradable === false" class="b-ill">不可售</em>
                <em v-if="h.unknown_underlying" class="b-warn">底层未知</em>
              </span>
            </button>
          </div>
        </template>
        <p class="pane-note dim">信息截止 {{ (ws.cutoff || '').slice(0, 10) || '—' }} · 币种单位：人民币万元</p>
      </aside>

      <!-- ============ 右：估值输入与结果工作区 ============ -->
      <section class="work-pane">
        <section class="pba-card">
          <h3 class="pba-h3">估值输入 <span class="dim">（以下为用户声明输入，尚未核验）</span></h3>
          <div class="pba-grid-inputs cols-4">
            <label class="pba-field">资产ID <input v-model="form.asset_id" @change="bump" /></label>
            <label class="pba-field">账面价值（万元） <input v-model.number="form.book_value" type="number" @change="bump" /></label>
            <label class="pba-field">NAV日期 <input v-model="form.quality.nav_date" type="date" @change="bump" /></label>
            <label class="pba-field">评估基准日 <input v-model="form.quality.as_of_date" type="date" @change="bump" /></label>
          </div>
          <div class="checks">
            <label><input v-model="form.quality.has_financials" type="checkbox" @change="bump" /> 有财报</label>
            <label><input v-model="form.quality.has_cashflow" type="checkbox" @change="bump" /> 有现金流</label>
            <label><input v-model="form.quality.has_terms" type="checkbox" @change="bump" /> 有条款</label>
            <label><input v-model="form.quality.has_market_price" type="checkbox" @change="bump" /> 有市场报价</label>
          </div>

          <!-- REQ-0034@r2：参数折叠——方法参数默认收起，避免主表单过长 -->
          <details class="param-fold">
            <summary>方法参数（可比 / 折现 / 退出倍数 / 次级折价）<span class="param-src">用户输入 · 未核验</span></summary>
            <p class="param-note dim" data-testid="param-source-note">以下默认参数均为用户声明输入，未经系统核验；来源截止 {{ (ws.cutoff || '').slice(0, 10) || '—' }}。估值结果按该输入重放，不构成已核验市值。</p>
            <div class="pba-grid-inputs cols-4">
              <label class="pba-field">可比倍数 <input v-model.number="form.comps[0].multiple" type="number" step="0.5" @change="bump" /></label>
              <label class="pba-field">可比指标值 <input v-model.number="form.comps[0].metric_value" type="number" step="10" @change="bump" /></label>
              <label class="pba-field">折现率（小数，如 0.12） <input v-model.number="form.discount_rate" type="number" step="0.01" @change="bump" /></label>
              <label class="pba-field">NAV最大容忍天数 <input v-model.number="form.quality.max_nav_age_days" type="number" @change="bump" /></label>
            </div>
            <div class="pba-grid-inputs cols-4">
              <label class="pba-field">可比资产ID <input v-model="form.comps[0].asset_id" @change="bump" /></label>
              <label class="pba-field">退出倍数（可选） <input v-model="form.exit_multiple" type="number" step="0.5" @change="bump" /></label>
              <label class="pba-field">退出指标值（可选） <input v-model="form.exit_metric_value" type="number" step="10" @change="bump" /></label>
              <label class="pba-field">终值增长（可选） <input v-model="form.terminal_growth" type="number" step="0.01" @change="bump" /></label>
            </div>
            <!-- 逐期现金流（DCF） -->
            <h4 class="pba-h4">逐年现金流（DCF，万元）</h4>
            <table class="pba-table flows">
              <thead><tr><th>期（年）</th><th>金额（万元）</th><th></th></tr></thead>
              <tbody>
                <tr v-for="(f, i) in form.dcf_cashflows" :key="i">
                  <td><input v-model.number="f.period" type="number" min="1" @change="bump" /></td>
                  <td><input v-model.number="f.amount" type="number" step="10" @change="bump" /></td>
                  <td><button class="mini danger" :disabled="form.dcf_cashflows.length <= 1" @click="removeFlow(i)">删除</button></td>
                </tr>
              </tbody>
            </table>
            <button class="mini" @click="addFlow">+ 添加一期</button>
          </details>

          <div class="runrow">
            <button class="pba-btn pba-btn-primary" :disabled="state === 'loading' || !auth.can('analysis:run')" @click="run">
              {{ state === 'loading' ? '估值中…' : '重新估值' }}
            </button>
            <small v-if="!auth.can('analysis:run')" class="why pba-chip pba-chip-risk">计算需 admin/expert 角色；当前 {{ auth.role }} 只读查看</small>
          </div>
        </section>

        <section v-if="state === 'loading'" class="pba-card"><StateBox state="loading" /></section>
        <section v-else-if="state === 'error'" class="pba-card"><StateBox state="error" :detail="errorText" /></section>
        <section v-else-if="state === 'forbidden'" class="pba-card"><StateBox state="forbidden" :detail="errorText" /></section>

        <section v-else-if="result" class="pba-card">
          <h3 class="pba-h3">估值结果 <span class="ver">{{ result.engine_version }}</span> <span class="dim">币种单位：人民币万元</span></h3>
          <div v-if="result.quality_flags?.length" class="qflags">
            数据质量：<template v-for="(f, i) in result.quality_flags" :key="f"><span v-if="i">、</span>{{ QUALITY_CN[f] || f }}</template>
            <span class="dim">（缺失如实标注，影响区间宽度；缺失不是 0）</span>
          </div>

          <!-- REQ-0034@r2：方法卡片化——每方法一卡，适用/不适用一眼可辨 -->
          <h4 class="pba-h4">方法横向对比</h4>
          <div class="method-cards" data-testid="valuation-method-rows">
            <div v-for="m in result.methods" :key="m.method" class="method-card" :class="{ off: !m.applicable }">
              <div class="m-head">
                <b>{{ METHOD_CN[m.method] || m.method }}</b>
                <span class="pba-chip" :class="m.applicable ? 'pba-chip-stable' : 'pba-chip-muted'">{{ m.applicable ? '✓ 适用' : '✕ 不适用' }}</span>
              </div>
              <div class="m-value num">{{ m.applicable && m.value != null ? fmtWan(m.value) : '—' }}</div>
              <div class="m-inputs dim">{{ m.applicable ? inputsSummary(m.inputs_used) : '—' }}</div>
              <div v-if="m.inapplicable_reason" class="m-reason dim">{{ m.inapplicable_reason }}</div>
            </div>
          </div>

          <h4 class="pba-h4">估值区间图（分方法行） <span class="dim">（区间性质：{{ result.range_nature === 'not_statistical' ? '非统计区间——由方法分歧与输入范围驱动，不是置信区间' : result.range_nature }}）</span></h4>
          <div v-if="track" class="rangebox">
            <!-- R03/F06：分方法行绘制——每方法独占一行，标记不重叠；参数入 title 详情 -->
            <div class="rows">
              <div class="vrow">
                <span class="vlab">账面值</span>
                <div class="vtrack">
                  <div class="vband" :style="{ left: track.rangeLeft, width: track.rangeWidth }"></div>
                  <div v-if="track.bookLeft" class="vmark book" :style="{ left: track.bookLeft }" :title="`账面 ${fmtWan(result.book_value)} 万元`"><i></i><b>{{ fmtWan(result.book_value) }}</b></div>
                </div>
              </div>
              <div v-for="mk in track.marks" :key="mk.key" class="vrow">
                <span class="vlab">{{ mk.label }}</span>
                <div class="vtrack">
                  <div class="vband" :style="{ left: track.rangeLeft, width: track.rangeWidth }"></div>
                  <div class="vmark" :class="mk.key" :style="{ left: mk.left }" :title="mk.detail"><i></i><b>{{ fmtWan(mk.value) }}</b></div>
                </div>
              </div>
              <div v-if="track.centralLeft" class="vrow">
                <span class="vlab">加权中心</span>
                <div class="vtrack">
                  <div class="vband" :style="{ left: track.rangeLeft, width: track.rangeWidth }"></div>
                  <div class="vmark central" :style="{ left: track.centralLeft }" :title="`加权中心 ${fmtWan(result.weighted_central)} 万元`"><i></i><b>{{ fmtWan(result.weighted_central) }}</b></div>
                </div>
              </div>
            </div>
            <div class="axis dim">轴刻度（作图范围，非估值区间）：{{ fmtWan(track.lo) }} — {{ fmtWan(track.hi) }} 万元；最终采用区间：{{ fmtWan(result.range_low) }} — {{ fmtWan(result.range_high) }} 万元（{{ result.range_nature === 'not_statistical' ? '非统计区间' : result.range_nature }}）</div>
          </div>
          <div v-if="result.range_drivers?.length" class="dim drivers">区间驱动：{{ result.range_drivers.join('；') }}</div>

          <!-- R03/F05：业务复核入口——专家复核走业务复核流（与 Agent 评测双池分离） -->
          <div v-if="result.needs_expert_review" class="reviewbox" data-testid="expert-review-entry">
            <b>需专家复核</b>：{{ (result.expert_review_reasons || []).join('；') }}{{ divergence != null ? `；适用方法分歧幅度约 ${divergence}%` : '' }}
            <div class="review-actions">
              <button class="pba-btn pba-btn-primary" :disabled="reviewCreating || stale || !auth.can('analysis:run')" :title="stale ? '结果已过期：请重新估值后再送审（过期结果不进入复核流）' : ''" @click="createBusinessReview">
                {{ reviewCreating ? '创建中…' : stale ? '结果已过期，请重新估值' : '创建业务复核（固化材料快照）' }}
              </button>
              <router-link to="/reviews" class="tolink">查看复核列表</router-link>
              <span v-if="!auth.can('analysis:run')" class="why">需 admin/expert 角色</span>
            </div>
            <div v-if="reviewMsg" class="ok-msg">{{ reviewMsg }}</div>
            <div v-if="reviewError" class="err-msg">{{ reviewError }}</div>
          </div>
          <div v-if="result.notes?.length" class="dim">备注：{{ result.notes.join('；') }}</div>
        </section>
        <section v-else class="pba-card"><StateBox state="empty" detail="选择客户资产或填写输入后运行估值；结果将展示方法对比、区间与分歧" /></section>
      </section>
    </div>
  </div>
</template>

<style scoped>
/* REQ-0034@r2：资产主从 + 方法卡 + 参数折叠 */
.page-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; }
.alt-grid { display: grid; grid-template-columns: 260px minmax(0, 1fr); gap: var(--pba-card-gap); align-items: start; }
.asset-pane { display: flex; flex-direction: column; gap: 10px; position: sticky; top: 16px; }
.work-pane { display: flex; flex-direction: column; gap: var(--pba-card-gap); min-width: 0; container: altwork / inline-size; }
.dim { color: var(--pba-muted); font-size: 12px; }
.ver { font-size: 11px; color: var(--pba-muted); font-weight: 400; }
.pane-note { margin: 4px 0 0; }
.cols-4 { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.checks { display: flex; flex-wrap: wrap; gap: 18px; margin-bottom: 12px; }
.checks label { flex-direction: row; align-items: center; gap: 6px; font-size: 12px; color: var(--pba-ink); }
.assetlist { display: grid; grid-template-columns: 1fr; gap: 8px; }
.asset { text-align: left; padding: 10px 12px; border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); background: var(--pba-panel); cursor: pointer; display: flex; flex-direction: column; gap: 4px; font-size: 12px; }
.asset:hover { border-color: var(--pba-emerald); }
.asset.picked { border-color: var(--pba-emerald); background: var(--pba-emerald-soft); }
.asset span { color: var(--pba-muted); }
.badges { display: flex; gap: 6px; }
.badges em { font-style: normal; font-size: 11px; padding: 1px 6px; border-radius: 8px; }
.b-ill { background: var(--pba-red-soft); color: var(--pba-red); }
.b-warn { background: var(--pba-gold-soft); color: #8A6D2A; }
/* 参数折叠 */
.param-fold { border: 1px dashed #CAD3CF; border-radius: var(--pba-radius-sm); padding: 10px 12px; margin-bottom: 12px; }
.param-fold summary { cursor: pointer; font-size: 13px; color: var(--pba-ink); font-weight: 700; }
.param-src {
  margin-left: 8px; padding: 1px 7px; border-radius: 8px; font-size: 11px; font-weight: 600;
  color: #8A6D2A; background: var(--pba-gold-soft);
}
.param-note { margin: 8px 0 0; }
.param-fold .pba-grid-inputs { margin-top: 12px; }
.flows { width: auto; min-width: 320px; }
.flows input { width: 110px; }
button { cursor: pointer; }
button.mini { padding: 4px 10px; font-size: 12px; border: 1px solid #CAD3CF; background: var(--pba-panel); border-radius: 7px; color: var(--pba-ink); }
button.mini.danger { color: var(--pba-red); border-color: #E2C1BC; }
.runrow { margin-top: 12px; display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.why { font-size: 11px; }
.qflags { font-size: 12px; color: var(--pba-orange); background: var(--pba-orange-soft); border: 1px solid #E8D8A0; border-radius: 7px; padding: 8px 10px; margin-bottom: 12px; }
/* 方法卡片 */
.method-cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px; margin-bottom: 14px; }
.method-card { border: 1px solid var(--pba-line); border-radius: var(--pba-radius-sm); padding: 12px; background: #FAFBF9; display: flex; flex-direction: column; gap: 5px; min-width: 0; }
.method-card.off { opacity: .75; }
.m-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.m-head b { font-size: 13px; color: var(--pba-ink); }
.m-value { font-family: var(--pba-font-title); font-size: 22px; font-weight: 600; color: var(--pba-ink); }
.m-inputs, .m-reason { font-size: 11px; overflow-wrap: anywhere; }
.rangebox { padding: 6px 0 2px; }
/* R03/F06：分方法行区间图——每方法独占一行，标记不重叠 */
.rows { display: flex; flex-direction: column; gap: 2px; margin: 0 8px; }
.vrow { display: grid; grid-template-columns: 110px minmax(0, 1fr); gap: 10px; align-items: center; }
.vlab { font-size: 11px; color: var(--pba-ink); text-align: right; white-space: nowrap; }
.vtrack { position: relative; height: 26px; border-bottom: 1px dashed var(--pba-line); }
.vband { position: absolute; top: 8px; height: 10px; background: #DCE8FA; border: 1px solid #B8C8E8; border-radius: 3px; opacity: 0.6; }
.vmark { position: absolute; top: 0; bottom: 0; transform: translateX(-50%); display: flex; flex-direction: column; align-items: center; }
.vmark i { width: 2px; height: 26px; background: var(--pba-emerald); }
.vmark b { position: absolute; top: -2px; left: 4px; font-size: 11px; color: var(--pba-ink); font-weight: 600; white-space: nowrap; }
.vmark.dcf i { background: #C79A45; }
.vmark.exit_multiple i { background: #6F5AA4; }
.vmark.secondary_discount i { background: #397B94; }
.vmark.book i { background: #9098A8; }
.vmark.book b { color: var(--pba-muted); font-weight: 400; }
.vmark.central i { background: var(--pba-emerald); width: 3px; }
.vmark.central b { color: var(--pba-emerald); }
.axis { margin-top: 4px; text-align: center; }
.drivers { margin-top: 8px; }
.tolink { color: var(--pba-emerald); font-size: 12px; }
/* R03/F05：业务复核入口 */
.reviewbox { margin-top: 12px; border: 1px solid #E8D8A0; background: var(--pba-gold-soft); border-radius: var(--pba-radius-sm); padding: 10px 12px; font-size: 13px; color: #6A5A20; }
.review-actions { display: flex; align-items: center; gap: 14px; margin-top: 8px; flex-wrap: wrap; }
.ok-msg { margin-top: 8px; font-size: 12px; color: var(--pba-emerald); }
.err-msg { margin-top: 8px; font-size: 12px; color: var(--pba-red); }
/* R20/FIELD-WIDTH：按实际内容容器宽度降列（渐进增强，Chrome 105+）。
   1280 助手常驻时工作区被挤压，viewport 断点不再可信；容器 <640px 时
   四列降两列，日期输入（约 150px+）可完整读出。不支持的浏览器保持四列现状。 */
@container altwork (max-width: 639.98px) { .cols-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 1279.98px) { .cols-4 { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 1100px) {
  .alt-grid { grid-template-columns: 1fr; }
  .asset-pane { position: static; }
  .assetlist { grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); }
}
</style>
