// FEAT-20261024-26 R21/STRESS-HORIZON P1 探针：离线驱动实际 LiquidityView 源码中的
// stressTransform/basePayload（评审 R21 independent_probe.mjs 同源复现方式），
// 断言（收口清单 R21 行：第12月回款延后1月必须为第13月，不能压回12；窗口内计算
// 排除但保留窗口外事件证据）：
//   1) 评审手算反例：期初100 / 第12月确认流出150 / 原定第12月确认回款100、延迟1月
//      → 压力 payload：回款事件不得出现在 events（延后到第13月=窗口外，引擎只算 1..12）；
//        不得被 Math.min(12, 12+1)=12 压回窗口内与支出对冲（改前缺陷：缺口0、覆盖率1.33）；
//   2) 窗口外事件证据保留：变换结果携带 beyond_horizon 清单（event_id/原月→延后月/金额）；
//   3) 对照组：延迟0 → 回款仍在第12月（不排除）；第4月流入延迟1 → 第5月仍在 payload；
//      多事件 11+2（部分窗口外部分窗口内）→ 仅排除跨界的；
//   4) certainty/概率维度不变；流出乘数照常生效（既有 probe_r20_liq_compare 覆盖，此处锚点不回退）。
// 运行：cd frontend && node scripts/probe_r21_stress_horizon.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const source = fs.readFileSync(new URL('../src/views/LiquidityView.vue', import.meta.url), 'utf8')
const setup = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

const r = (v) => ({ _isRef: true, value: v })
const computed = (fn) => ({ _isComputed: true, get value() { return fn() } })

function runSetup() {
  const ws = {
    currentId: 'A',
    current: { client_id: 'A', display_name: '客户A' },
    epoch: 0,
    bumpEpoch() { this.epoch += 1 },
    loadClients: () => {},
  }
  const context = {
    ref: r,
    computed,
    reactive: (o) => o,
    watch: () => {},
    onMounted: () => {},
    api: { get: async () => ({ items: [] }), post: async () => ({ result: {} }) },
    StateBox: {},
    useAuthStore: () => ({ role: 'admin', can: () => true }),
    useWorkspaceStore: () => ws,
    fmtWan: (v) => String(v), fmtMonth: (v) => String(v), negCls: () => '',
    fmtSignedWan: (v) => String(v), fmtPct: (v) => String(v), todayLocal: () => '2026-10-24',
  }
  vm.runInNewContext(setup + '\n;globalThis.probe={stressTransform,basePayload,stress,form,runCompare};', context)
  return context.probe
}

const probe = runSetup()

// ============ 评审反例：期初100 / 第12月流出150 / 第12月回款100、延迟1 ============
// 独立手算（engine-results.json independent_horizon_reference）：第12月缺口50、覆盖率 0.6667
const REVIEW_CASE = {
  as_of_date: '2026-10-24',
  starting_cash: 100,
  horizon_months: 12,
  gap_threshold: 0,
  liquidatable_assets: [],
  events: [
    { event_id: 'pay', month: 12, amount: -150, certainty: 'confirmed', probability: 1, category: 'expense', description: '第12月刚性流出150' },
    { event_id: 'receipt', month: 12, amount: 100, certainty: 'confirmed', probability: 1, category: 'redemption', description: '第12月原定回款100' },
  ],
}
const PARAMS_DELAY1 = { schema_version: 'stress-v1', outflow_multiplier: 1, inflow_delay_months: 1, haircut_add: 0, starting_cash_adjust: 0 }
const t1 = probe.stressTransform(REVIEW_CASE, PARAMS_DELAY1)

// 1) 回款不得压回第12月（改前 Math.min(12,13)=12 → 与支出同月对冲，缺口0）
const receipt = t1.events.find((e) => e.event_id === 'receipt')
check('反例:回款不压回12月', receipt === undefined, { actual: receipt && receipt.month, expected: 'excluded (month 13 > horizon 12)' })

// 2) 支出照常保留在第12月（金额未被误动）
const pay = t1.events.find((e) => e.event_id === 'pay')
check('反例:流出仍在第12月', pay !== undefined && pay.month === 12 && pay.amount === -150, { pay })

// 3) 窗口外事件证据保留：beyond_horizon 含该回款（原第12月→延后第13月、金额100）
const beyond = t1.beyond_horizon || []
const bh = beyond.find((e) => e.event_id === 'receipt')
check('反例:窗口外证据保留', bh !== undefined && bh.month === 13 && bh.amount === 100, { beyond_horizon: beyond })

// 4) POST payload 合同：窗口内计算排除窗口外事件（引擎 CashflowEventBody month∈[1,12]，month=13 会 422）
//    stressTransform 返回的 events 必须可直接作为请求 events（无越界 month）
check('反例:payload无越界month', t1.events.every((e) => e.month >= 1 && e.month <= 12), { months: t1.events.map((e) => e.month) })

// 5) 数值口径锚点（供人工/后端测试交叉核对）：窗口内确认流入=0、流出=150
//    （引擎计算在后端完成；此处断言变换后 payload 的合同字段）
check('反例:as_of一致', t1.as_of_date === REVIEW_CASE.as_of_date, { as_of: t1.as_of_date })
check('反例:期初现金原样', t1.starting_cash === 100, { starting_cash: t1.starting_cash })

// ============ 对照组1：延迟0 → 回款仍在第12月 ============
const PARAMS_DELAY0 = { schema_version: 'stress-v1', outflow_multiplier: 1, inflow_delay_months: 0, haircut_add: 0, starting_cash_adjust: 0 }
const t0 = probe.stressTransform(REVIEW_CASE, PARAMS_DELAY0)
const r0 = t0.events.find((e) => e.event_id === 'receipt')
check('对照:延迟0回款仍在12月', r0 !== undefined && r0.month === 12, { r0 })
check('对照:延迟0无窗口外事件', !(t0.beyond_horizon || []).length, { beyond: t0.beyond_horizon })

// ============ 对照组2：窗口内流入后移（第4月延迟1 → 第5月，仍在 payload）============
const IN_WINDOW = {
  as_of_date: '2026-10-24', starting_cash: 100, horizon_months: 12, gap_threshold: 0, liquidatable_assets: [],
  events: [
    { event_id: 'e-pay', month: 4, amount: -80, certainty: 'confirmed', probability: 1, category: 'expense', description: '第4月流出' },
    { event_id: 'e-in', month: 4, amount: 60, certainty: 'probable', probability: 0.5, category: 'exit', description: '第4月流入' },
  ],
}
const t2 = probe.stressTransform(IN_WINDOW, PARAMS_DELAY1)
const eIn = t2.events.find((e) => e.event_id === 'e-in')
check('对照:窗口内流入后移到5月', eIn !== undefined && eIn.month === 5, { eIn })
check('对照:certainty不变', eIn.certainty === 'probable' && eIn.probability === 0.5, { eIn })
check('对照:流出不受延迟影响', t2.events.find((e) => e.event_id === 'e-pay').month === 4, {})

// ============ 对照组3：多事件 11+2（部分窗口外、部分窗口内）============
const MULTI = {
  as_of_date: '2026-10-24', starting_cash: 100, horizon_months: 12, gap_threshold: 0, liquidatable_assets: [],
  events: [
    { event_id: 'm11', month: 11, amount: 50, certainty: 'confirmed', probability: 1, category: 'exit', description: '第11月流入（延迟2→第13月窗口外）' },
    { event_id: 'm10', month: 10, amount: 40, certainty: 'confirmed', probability: 1, category: 'dividend', description: '第10月流入（延迟2→第12月仍在）' },
    { event_id: 'm-out', month: 10, amount: -30, certainty: 'confirmed', probability: 1, category: 'expense', description: '第10月流出' },
  ],
}
const PARAMS_DELAY2 = { schema_version: 'stress-v1', outflow_multiplier: 1, inflow_delay_months: 2, haircut_add: 0, starting_cash_adjust: 0 }
const t3 = probe.stressTransform(MULTI, PARAMS_DELAY2)
check('对照:11+2排到13月被排除', t3.events.find((e) => e.event_id === 'm11') === undefined, { events: t3.events })
check('对照:10+2=12月保留', t3.events.find((e) => e.event_id === 'm10')?.month === 12, { events: t3.events })
check('对照:窗口外清单含m11', (t3.beyond_horizon || []).some((e) => e.event_id === 'm11' && e.month === 13), { beyond: t3.beyond_horizon })

// ============ 既有能力锚点（不回退）：流出乘数 / 确认概率维度 ============
const t4 = probe.stressTransform(REVIEW_CASE, { schema_version: 'stress-v1', outflow_multiplier: 1.2, inflow_delay_months: 1, haircut_add: 0.05, starting_cash_adjust: -20 })
const pay4 = t4.events.find((e) => e.event_id === 'pay')
check('锚点:流出乘数生效', pay4.amount === -150 * 1.2, { amount: pay4.amount })
check('锚点:期初现金调整生效', t4.starting_cash === 80, { starting_cash: t4.starting_cash })

// ============ 源码级反断言：不得再有 Math.min(12, …) 压缩 ============
check('源码:无期限压缩', !/Math\.min\(\s*12\s*,/.test(source), { hint: 'Math.min(12, month+delay) 把窗口外事件压回窗口内' })

console.log(JSON.stringify({
  feature: 'FEAT-20261024-26',
  probe: 'probe_r21_stress_horizon.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual LiquidityView stressTransform/basePayload with review-payload fixtures; no live backend, no browser',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
