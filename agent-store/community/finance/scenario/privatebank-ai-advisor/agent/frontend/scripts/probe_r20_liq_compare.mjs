// FEAT-20261024-25 CR §5.4 基准/压力对照探针：离线驱动实际 LiquidityView 源码中的
// runCompare/stressTransform/basePayload/cmpRows（黑盒捕获两次 POST payload），
// 断言（评审 §7 + CR §5.4）：
//   1) 两次调用同 as_of（对照两口径时点一致）；
//   2) 压力 payload 正确变换：流出金额乘数 / 流入延迟月数 / 折价率上调 / 期初现金调整；
//      certainty（已确定/含概率）维度不变——压力不是"把含概率改名"；
//   3) 对照表行分确定/概率口径分列（行名含"已确定口径/含概率口径"）；
//   4) stress 变更 → cmpStale（对照结果过期）；重跑后对齐；
//   5) 单侧失败（第二次 POST 503）→ cmpState=error 显式错误，不显示半边结果。
// 运行：cd frontend && node scripts/probe_r20_liq_compare.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const source = fs.readFileSync(new URL('../src/views/LiquidityView.vue', import.meta.url), 'utf8')
let setup = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

const r = (v) => ({ _isRef: true, value: v })
const computed = (fn) => ({ _isComputed: true, get value() { return fn() } })

function makeHarness({ postSpec } = {}) {
  const posts = []
  const epoch = { value: 0 }
  const api = {
    get: () => Promise.resolve({ items: [] }),
    post: (path, body) => {
      posts.push({ path, body: JSON.parse(JSON.stringify(body)) })
      const spec = postSpec?.(posts.length, path) ?? { ok: true, result: {} }
      if (spec.reject) return Promise.reject(Object.assign(new Error(spec.reject.message || 'simulated'), { status: spec.reject.status, code: spec.reject.code }))
      if (spec.status && spec.status >= 400) {
        const e = new Error(spec.body?.message || `HTTP ${spec.status}`)
        e.status = spec.status
        e.code = spec.body?.code || 'unknown'
        return Promise.reject(e)
      }
      return Promise.resolve(spec)
    },
  }
  return { api, posts, epoch }
}

function runSetup(harness) {
  const watchers = []
  const ws = {
    currentId: 'A',
    current: { client_id: 'A', display_name: '客户A' },
    epoch: harness.epoch.value,
    get _epochProxy() { return this.epoch },
    bumpEpoch() { this.epoch += 1 },
    loadClients: () => {},
  }
  const watch = (getter, fn) => watchers.push({ getter, fn })
  const context = {
    ref: r,
    computed,
    watch,
    onMounted: () => {},
    reactive: (o) => o, // 简化：探针只驱动已声明的 reactive 对象，无需真代理
    api: harness.api,
    StateBox: {},
    useAuthStore: () => ({ role: 'admin', can: () => true }),
    useWorkspaceStore: () => ws,
    fmtWan: (v) => String(v), fmtMonth: (v) => String(v), negCls: () => '',
    fmtSignedWan: (v) => String(v), fmtPct: (v) => String(v), todayLocal: () => '2026-10-24',
  }
  vm.runInNewContext(
    setup + '\n;globalThis.probe={runCompare,run,stressTransform,basePayload,cmpState,cmpError,cmpBase,cmpStressed,cmpRows,cmpStale,stress,form,ws};',
    context,
  )
  return { probe: context.probe, watchers, wsRef: ws }
}

// ============ 场景1：正常对照——两次 POST payload 合同断言 ============
{
  const h = makeHarness({
    postSpec: (n) => ({
      ok: true,
      result: {
        engine_version: 'liq-v1',
        first_gap_month: n === 1 ? 1 : 1,
        max_gap_amount: n === 1 ? 40 : 116,
        months: Array.from({ length: 12 }, (_, i) => ({
          month: i + 1,
          confirmed_balance: n === 1 ? 20 - i : -10 - i * 5,
          probable_balance: n === 1 ? 90 - i : 50 - i * 5,
          gap: n === 1 ? 0 : 10 + i * 5,
        })),
        cashflow_12m: { coverage: n === 1 ? 1.25 : 0.6, numerator: 100, denominator: 80, metric: 'cashflow_12m_coverage' },
        asset_haircut: { coverage: n === 1 ? 4.5 : 3.9, numerator: 475, denominator: 80, metric: 'asset_haircut_coverage' },
      },
    }),
  })
  const { probe } = runSetup(h)
  await probe.runCompare()

  check('S1:两次POST', h.posts.length === 2, { count: h.posts.length })
  check('S1:同端点', h.posts.every((p) => p.path === '/api/analysis/liquidity'), {})
  const [base, stressed] = h.posts.map((p) => p.body)

  // 同 as_of
  check('S1:同as_of', base.as_of_date === stressed.as_of_date && base.as_of_date === probe.form.as_of_date, { base: base.as_of_date, stress: stressed.as_of_date })

  // 基准 payload 与表单一致（金额/月份原样）
  check('S1:基准流出金额原样', base.events.find((e) => e.event_id === 'e1').amount === -80, {})
  check('S1:基准月份原样', base.events.find((e) => e.event_id === 'e3').month === 4, {})
  check('S1:基准现金原样', base.starting_cash === 100, {})
  check('S1:基准折价原样', base.liquidatable_assets[0].haircut === 0.05, {})

  // 压力变换：流出 ×1.2 / 流入后移 1 月 / 折价 +0.10 / 现金 -20
  const s = probe.stress
  check('S1:压力流出乘数', stressed.events.find((e) => e.event_id === 'e1').amount === -80 * s.outflow_multiplier, { actual: stressed.events.find((e) => e.event_id === 'e1').amount })
  check('S1:压力流入延迟', stressed.events.find((e) => e.event_id === 'e3').month === 5, { actual: stressed.events.find((e) => e.event_id === 'e3').month })
  check('S1:压力折价上调', stressed.liquidatable_assets[0].haircut === 0.05 + s.haircut_add, { actual: stressed.liquidatable_assets[0].haircut })
  check('S1:压力现金调整', stressed.starting_cash === 100 + s.starting_cash_adjust, { actual: stressed.starting_cash })

  // certainty 维度不变：压力侧事件的确定性/概率与基准一致
  for (const e of base.events) {
    const se = stressed.events.find((x) => x.event_id === e.event_id)
    check(`S1:${e.event_id}确定性不变`, se.certainty === e.certainty, { base: e.certainty, stress: se.certainty })
    check(`S1:${e.event_id}概率不变`, se.probability === e.probability, {})
  }

  // 对照表行：确定/概率口径分列
  const rowNames = probe.cmpRows.value.map((row) => row.name).join('|')
  check('S1:有已确定口径行', rowNames.includes('已确定口径') || rowNames.includes('已确定，'), { rowNames })
  check('S1:有含概率口径行', rowNames.includes('含概率口径') || rowNames.includes('含概率，'), { rowNames })
  check('S1:cmpState=ok', probe.cmpState.value === 'ok', {})
  check('S1:基准峰值缺口在表', probe.cmpRows.value.find((row) => row.name.includes('峰值缺口'))?.base === String(40), {})

  // ============ 场景2：stress 变更 → cmpStale；重跑对齐 ============
  const ws = probe.ws
  const epochBefore = ws.epoch
  probe.stress.outflow_multiplier = 1.5 // reactive watch → bumpEpoch（探针简化：手动 bump 对等）
  ws.bumpEpoch()
  check('S2:stress变更后cmpStale', probe.cmpStale.value === true, { epoch: ws.epoch, cmpEpoch: probe.cmpRows.value && true })
  await probe.runCompare()
  check('S2:重跑后cmpStale解除', probe.cmpStale.value === false, {})
  check('S2:重跑后新乘数生效', h.posts[h.posts.length - 1].body.events.find((e) => e.event_id === 'e1').amount === -80 * 1.5, {})
}

// ============ 场景3：单侧失败（第二次 POST 503）→ 显式错误，无半边结果 ============
{
  const h = makeHarness({
    postSpec: (n) => (n === 1
      ? { ok: true, result: { engine_version: 'liq-v1', first_gap_month: null, max_gap_amount: 0, months: [], cashflow_12m: { coverage: 2, numerator: 200, denominator: 80 }, asset_haircut: { coverage: 5, numerator: 400, denominator: 80 } } }
      : { status: 503, body: { code: 'unavailable', message: 'db unavailable' } }),
  })
  const { probe } = runSetup(h)
  await probe.runCompare()
  check('S3:单侧失败cmpState=error', probe.cmpState.value === 'error', { actual: probe.cmpState.value })
  check('S3:错误文案可见', probe.cmpError.value.includes('503') || probe.cmpError.value.includes('unavailable'), { cmpError: probe.cmpError.value })
  check('S3:不留半边结果', probe.cmpBase.value === null && probe.cmpStressed.value === null, {})
  check('S3:cmpRows为空', probe.cmpRows.value.length === 0, {})
}

// ============ 场景4：403 权限失败分态 ============
{
  const h = makeHarness({ postSpec: () => ({ status: 403, body: { code: 'forbidden', message: 'no analysis:run' } }) })
  const { probe } = runSetup(h)
  await probe.runCompare()
  check('S4:403也显式error', probe.cmpState.value === 'error', { actual: probe.cmpState.value })
  check('S4:403文案含权限提示', probe.cmpError.value.includes('权限'), { cmpError: probe.cmpError.value })
}

console.log(JSON.stringify({
  feature: 'FEAT-20261024-25',
  probe: 'probe_r20_liq_compare.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual LiquidityView script setup with stubbed api (two POST capture / 503 / 403); no live backend, no browser',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
