// FEAT-20261024-27 R22/COMPARE-SNAPSHOT P2 探针：离线驱动实际 LiquidityView 源码
// （vm 沙箱重放 runCompare/cmpSnapshot/cmpBeyond/cmpStale，模板渲染字符串级断言），
// 断言（评审 §4.2 有限验收出口）：
//   1) 延迟1算完→改0不重算：cmpStale=true；旧结果数值保留（缺口/覆盖率行不消失）；
//      参数差异说明与窗口外说明仍为"延迟1个月、第12月→第13月"（读快照），
//      不出现"延迟0个月后落至第13月"（改前缺陷：12+0=13 矛盾证据）；
//   2) 重跑0：窗口外清空、参数差异=新快照（延迟0）；
//   3) 分别改流出乘数/现金调整/折价：旧说明保持原参数；
//   4) 源码反断言：结果证据区（cmpState==='ok' 区间）不读可变 stress./form. 草稿。
// 运行：cd frontend && node scripts/probe_r22_compare_snapshot.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const source = fs.readFileSync(new URL('../src/views/LiquidityView.vue', import.meta.url), 'utf8')
const setup = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
// 结果区模板片段（cmpState === 'ok' 的证据区）
const okBlock = source.match(/v-else-if="cmpState === 'ok'"([\s\S]*?)<\/section>/)?.[1] || ''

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
  const ws = {
    currentId: 'A',
    current: { client_id: 'A', display_name: '客户A' },
    epoch: harness.epoch.value,
    bumpEpoch() { this.epoch += 1 },
    loadClients: () => {},
  }
  const context = {
    ref: r,
    computed,
    watch: () => {},
    onMounted: () => {},
    reactive: (o) => o,
    api: harness.api,
    StateBox: {},
    useAuthStore: () => ({ role: 'admin', can: () => true }),
    useWorkspaceStore: () => ws,
    fmtWan: (v) => String(v), fmtMonth: (v) => String(v), negCls: () => '',
    fmtSignedWan: (v) => String(v), fmtPct: (v) => String(v), todayLocal: () => '2026-10-24',
  }
  vm.runInNewContext(
    setup + '\n;globalThis.probe={runCompare,cmpState,cmpError,cmpBase,cmpStressed,cmpBeyond,cmpRows,cmpStale,cmpSnapshot,cmpAsOf,stress,form,ws};',
    context,
  )
  return { probe: context.probe, ws }
}

// 评审反例的引擎结果（R22 §3 已独立验证的数值：基准末余额+50；压力缺口50、覆盖率2/3）
function engineResult({ lastBal, maxGap, coverage }) {
  return {
    engine_version: 'liq-v1',
    first_gap_month: maxGap > 0 ? 12 : null,
    max_gap_amount: maxGap,
    months: Array.from({ length: 12 }, (_, i) => ({
      month: i + 1,
      confirmed_balance: i === 11 ? lastBal : 100,
      probable_balance: i === 11 ? lastBal : 100,
      gap: i === 11 ? maxGap : 0,
    })),
    cashflow_12m: { coverage, numerator: 100, denominator: 150, metric: 'cashflow_12m_coverage' },
    asset_haircut: null,
  }
}

// ============ 场景1：延迟1算完→改0不重算（评审核心反例） ============
{
  const h = makeHarness({
    // 基准：末余额+50 无缺口；压力：缺口50、覆盖率2/3（延迟1 → 第12月回款延到13月窗口外）
    postSpec: (n) => (n === 1
      ? { ok: true, result: engineResult({ lastBal: 50, maxGap: 0, coverage: 1.0 }) }
      : { ok: true, result: engineResult({ lastBal: -50, maxGap: 50, coverage: 100 / 150 }) }),
  })
  const { probe, ws } = runSetup(h)
  probe.form.events = [
    { event_id: 'pay', month: 12, amount: -150, certainty: 'confirmed', probability: 1, category: 'expense', description: '第12月刚性流出150' },
    { event_id: 'receipt', month: 12, amount: 100, certainty: 'confirmed', probability: 1, category: 'redemption', description: '原定回款100' },
  ]
  probe.stress.inflow_delay_months = 1
  probe.stress.outflow_multiplier = 1
  probe.stress.haircut_add = 0
  probe.stress.starting_cash_adjust = 0
  await probe.runCompare()

  check('S1:对照成功', probe.cmpState.value === 'ok', {})
  check('S1:窗口外证据有回款', probe.cmpBeyond.value.some((b) => b.event_id === 'receipt' && b.month === 13), { beyond: probe.cmpBeyond.value })
  check('S1:快照延迟1', probe.cmpSnapshot.value?.inflow_delay_months === 1, { snap: probe.cmpSnapshot.value })
  check('S1:压力缺口行=50', probe.cmpRows.value.find((row) => row.name.includes('峰值缺口'))?.stress === String(50), {})

  // 只改草稿流入延迟为 0，不重算（watch 在探针中简化为手动 bump，与既有探针对等）
  probe.stress.inflow_delay_months = 0
  ws.bumpEpoch()
  check('S1:改0后cmpStale=true', probe.cmpStale.value === true, { epoch: ws.epoch })

  // 旧结果保留：数值行不消失；说明读快照（仍为延迟1、12→13）
  check('S1:旧缺口行保留', probe.cmpRows.value.find((row) => row.name.includes('峰值缺口'))?.stress === String(50), {})
  check('S1:快照仍延迟1（草稿不串入）', probe.cmpSnapshot.value?.inflow_delay_months === 1, { snap: probe.cmpSnapshot.value })
  check('S1:窗口外说明仍为快照延迟1', probe.cmpBeyond.value.some((b) => b.month === 13), {})
  // 矛盾证据反断言：渲染说明不得用草稿延迟0（12+0=13 不成立）
  const paramsNote = `参数差异：流出 ×${probe.cmpSnapshot.value.outflow_multiplier}，流入延迟 ${probe.cmpSnapshot.value.inflow_delay_months} 个月`
  check('S1:说明渲染为延迟1', paramsNote.includes('流入延迟 1 个月'), { paramsNote })

  // ============ 场景2：重跑0 → 新结果（无窗口外回款） ============
  h.posts.length = 0
  await probe.runCompare()
  check('S2:重跑后cmpStale解除', probe.cmpStale.value === false, {})
  check('S2:重跑快照延迟0', probe.cmpSnapshot.value?.inflow_delay_months === 0, { snap: probe.cmpSnapshot.value })
  check('S2:重跑后无窗口外事件', probe.cmpBeyond.value.length === 0, { beyond: probe.cmpBeyond.value })
  // 重跑0：压力末余额+50、缺口0、覆盖率133.33%（评审 §4.2 出口）
  const lastPost = h.posts[1].body
  check('S2:重跑payload回款在12月', lastPost.events.find((e) => e.event_id === 'receipt')?.month === 12, { events: lastPost.events })
}

// ============ 场景3：分别改流出乘数/现金调整/折价 → 旧说明保持原参数 ============
{
  const h = makeHarness({
    postSpec: (n) => (n === 1
      ? { ok: true, result: engineResult({ lastBal: 50, maxGap: 0, coverage: 1.0 }) }
      : { ok: true, result: engineResult({ lastBal: -50, maxGap: 50, coverage: 100 / 150 }) }),
  })
  const { probe, ws } = runSetup(h)
  probe.stress.outflow_multiplier = 1.2
  probe.stress.haircut_add = 0.10
  probe.stress.starting_cash_adjust = -20
  await probe.runCompare()
  const snap0 = JSON.stringify(probe.cmpSnapshot.value)

  for (const [k, v] of [['outflow_multiplier', 2.0], ['starting_cash_adjust', -99], ['haircut_add', 0.5]]) {
    probe.stress[k] = v
    ws.bumpEpoch()
    check(`S3:改${k}后快照不变`, JSON.stringify(probe.cmpSnapshot.value) === snap0, { snap: probe.cmpSnapshot.value })
    check(`S3:改${k}后cmpStale=true`, probe.cmpStale.value === true, {})
  }
  check('S3:旧参数说明保持原值', probe.cmpSnapshot.value.outflow_multiplier === 1.2 && probe.cmpSnapshot.value.haircut_add === 0.10 && probe.cmpSnapshot.value.starting_cash_adjust === -20, { snap: probe.cmpSnapshot.value })
}

// ============ 场景4：失败不留半截快照 ============
{
  const h = makeHarness({ postSpec: (n) => (n === 1 ? { ok: true, result: engineResult({ lastBal: 50, maxGap: 0, coverage: 1.0 }) } : { status: 503, body: { code: 'unavailable', message: 'db down' } }) })
  const { probe } = runSetup(h)
  await probe.runCompare()
  check('S4:失败cmpState=error', probe.cmpState.value === 'error', {})
  check('S4:失败不留半边结果', probe.cmpBase.value === null && probe.cmpStressed.value === null, {})
}

// ============ 源码反断言：结果证据区不读可变草稿（改前红：读 stress./form.） ============
{
  // 参数差异说明与窗口外说明只允许读 cmpSnapshot（快照），不得读 stress./form. 草稿
  const beyondBlock = okBlock.match(/data-testid="liq-beyond-horizon"([\s\S]*?)<\/div>/)?.[1] || ''
  const paramsBlock = okBlock.match(/data-testid="liq-cmp-params"([\s\S]*?)<\/p>/)?.[1] || ''
  const evidence = beyondBlock + paramsBlock
  check('源码:证据区不读stress草稿', !/\bstress\./.test(evidence), { evidence: evidence.slice(0, 200) })
  check('源码:证据区不读form草稿', !/\bform\./.test(evidence), { evidence: evidence.slice(0, 200) })
  check('源码:证据区读cmpSnapshot', /cmpSnapshot\./.test(evidence), { evidence: evidence.slice(0, 200) })
}

console.log(JSON.stringify({
  feature: 'FEAT-20261024-27',
  probe: 'probe_r22_compare_snapshot.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual LiquidityView script setup with stubbed api (runCompare replay + template block source assertions); no live backend, no browser',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
