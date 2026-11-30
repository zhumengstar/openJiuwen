// FEAT-20261024-25 R20/OVERVIEW-UNKNOWN 探针：离线驱动实际 OverviewView 源码中的
// loadSignals/loadAlerts 处理函数与聚合投影计算属性（评审 §4.1 复现方式同源，
// 不注册组件 stub、不冒充浏览器验收），断言 P1 修复：
//   约束503 / 预警+复核503 / 预警403 三组失败下，页面不得出现
//   "无未处置信号"全清文案或三卡全部"正常"——状态须如实投影（未核验/失败/无权限）。
//   成功空集（合法正向）仍可表达"无未处置信号"；已知风险正常显示；
//   加载中显示核验中；A慢B快（客户切换）不串客户。
// 运行：cd frontend && node scripts/probe_r20_overview_projection.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const srcPath = new URL('../src/views/OverviewView.vue', import.meta.url)
const source = fs.readFileSync(srcPath, 'utf8')
let setup = source.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

// ---- vm 垫片：ref/computed/watch/onMounted + 两条独立 API 序列（对应 seq 代际守卫） ----
const makeReactive = () => {
  const state = { watchers: [] }
  return state
}
const r = (v) => ({ _isRef: true, value: v })
const computed = (fn) => ({ _isComputed: true, get value() { return fn() } })

function makeHarness() {
  // responses: { pathKey -> {status?, body?, reject?} }；按调用序返回
  const calls = []
  const deferredRoutes = new Map()
  const api = {
    get: (path) => {
      calls.push(path)
      const key = path.split('?')[0].replace(/^\/api\/clients\/[^/]+/, '/api/clients/:id')
      const spec = deferredRoutes.get(key) || deferredRoutes.get(path) || { body: {} }
      if (spec.reject) return Promise.reject(Object.assign(new Error(spec.reject.message || 'simulated'), { status: spec.reject.status }))
      if (spec.status && spec.status >= 400) {
        const e = new Error(spec.body?.detail?.message || spec.body?.detail || `HTTP ${spec.status}`)
        e.status = spec.status
        return Promise.reject(e)
      }
      return Promise.resolve(spec.body ?? {})
    },
  }
  return { api, deferredRoutes, calls }
}

function runSetup(harness, wsState) {
  const watchers = []
  const ws = {
    currentId: wsState.currentId ?? '',
    current: wsState.current || null,
    loadClients: () => {},
  }
  // watch 垫片：注册 fn，供测试手动触发
  const watch = (getter, fn) => watchers.push({ getter, fn })
  const context = {
    ref: r,
    computed,
    watch,
    onMounted: () => {},
    api: harness.api,
    StateBox: {},
    useWorkspaceStore: () => ws,
    useAuthStore: () => ({ role: 'admin' }),
    fmtWan: (v) => String(v), fmtPct: (v) => String(v), fmtMonth: (v) => String(v),
    fmtDateTime: (v) => String(v), negCls: () => '', fmtSignedWan: (v) => String(v),
  }
  vm.runInNewContext(
    setup + '\n;globalThis.probe={loadSignals,loadAlerts,signalsState,signals,metricCards,alerts,alertsState,reviews,reviewsState,snapshot,snapshotState,reports,sourceIssues,todos,evidenceBlocks};',
    context,
  )
  return { probe: context.probe, watchers, wsRef: ws }
}

// 空约束快照（无冲突有效字段）
const OK_SNAP = { constraints: { illiquid_cap: 1, cash_floor: 0, asset_class_limits: {} }, fixed_illiquid_weights: {}, current_weights: { cash: 1 } }
const CLIENT_A = { client_id: 'A', display_name: '客户A', data_mode: 'reference', as_of: '2026-10-24', profile: null }

const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

async function scenario(name, { snap, alerts, reviews, reports }, expect) {
  const h = makeHarness()
  h.deferredRoutes.set('/api/clients/:id/constraint-snapshot', snap)
  h.deferredRoutes.set('/api/alerts', alerts)
  h.deferredRoutes.set('/api/business-reviews', reviews)
  h.deferredRoutes.set('/api/reports', reports)
  const { probe } = runSetup(h, { currentId: 'A', current: CLIENT_A })
  await Promise.all([probe.loadSignals(), probe.loadAlerts()])
  // 投影断言1：全清文案（主决策区）
  const cleared = probe.signalsState.value === 'ready' && probe.signals.value.length === 0
  const allStable = probe.metricCards.value.every((m) => m.level === 'stable')
  check(`${name}:失败态不得全清`, !cleared || expect.allowCleared === true, { signalsState: probe.signalsState.value, signals: probe.signals.value.length })
  check(`${name}:失败态不得三卡全部正常`, !allStable || expect.allowAllStable === true, { levels: probe.metricCards.value.map((m) => m.level) })
  if (expect.signalsState) check(`${name}:signalsState=${expect.signalsState}`, probe.signalsState.value === expect.signalsState, { actual: probe.signalsState.value })
  if (expect.levels) {
    const actual = probe.metricCards.value.map((m) => m.level)
    for (let i = 0; i < expect.levels.length; i++) {
      check(`${name}:卡${i}=${expect.levels[i]}`, actual[i] === expect.levels[i], { actual })
    }
  }
  return probe
}

// ============ 场景1：约束快照 503，预警/复核成功空清单 ============
// 预期：配置偏离卡=unknown（快照失败）；预警/复核成功空清单可正常表达；
// 聚合状态=partial_error（部分失败），主决策区不得全清
await scenario('S1_约束503', {
  snap: { status: 503, body: { detail: 'db unavailable' } },
  alerts: { body: { items: [] } },
  reviews: { body: { items: [] } },
  reports: { body: { items: [] } },
}, { signalsState: 'partial_error', levels: ['unknown', 'stable', 'stable'], allowCleared: false, allowAllStable: false })

// ============ 场景2：约束成功；预警 503、复核 503 ============
await scenario('S2_预警复核503', {
  snap: { body: OK_SNAP },
  alerts: { status: 503, body: { detail: 'db unavailable' } },
  reviews: { status: 503, body: { detail: 'db unavailable' } },
  reports: { body: { items: [] } },
}, { levels: ['stable', 'unknown', 'unknown'], allowCleared: false, allowAllStable: false })

// ============ 场景3：约束成功；预警 403（无权限），复核成功空清单 ============
await scenario('S3_预警403', {
  snap: { body: OK_SNAP },
  alerts: { status: 403, body: { detail: 'forbidden' } },
  reviews: { body: { items: [] } },
  reports: { body: { items: [] } },
}, { levels: ['stable', 'stable', 'forbidden'], allowCleared: false, allowAllStable: false })

// ============ 场景4：三接口成功空清单（合法正向）——允许全清 ============
await scenario('S4_全部成功空', {
  snap: { body: OK_SNAP },
  alerts: { body: { items: [] } },
  reviews: { body: { items: [] } },
  reports: { body: { items: [] } },
}, { signalsState: 'ready', levels: ['stable', 'stable', 'stable'], allowCleared: true, allowAllStable: true })

// ============ 场景5：已知约束冲突 + 高风险预警（正向风险） ============
const snapConflict = { constraints: { illiquid_cap: 0.3, cash_floor: 0, asset_class_limits: {} }, fixed_illiquid_weights: { 'PE-1': 0.5 }, current_weights: { cash: 0.5 } }
await scenario('S5_已知风险', {
  snap: { body: snapConflict },
  alerts: { body: { items: [{ id: 'al-1', state: 'open', severity: 'high', category: 'liquidity_gap', summary: '第3月缺口-40万元', data_cutoff: '2026-10' }] } },
  reviews: { body: { items: [] } },
  reports: { body: { items: [] } },
}, { signalsState: 'ready', levels: ['risk', 'stable', 'risk'], allowCleared: false, allowAllStable: false })

// ============ 场景6：加载中（signalsDone=false）不得给结论 ============
{
  const h = makeHarness()
  const gates = new Map()
  h.api.get = (path) => {
    const key = path.split('?')[0].replace(/^\/api\/clients\/[^/]+/, '/api/clients/:id')
    if (gates.has(key)) return gates.get(key)()
    return Promise.resolve({ items: [] })
  }
  let releaseSnap
  const holdSnap = new Promise((res) => { releaseSnap = res })
  gates.set('/api/clients/:id/constraint-snapshot', () => holdSnap.then(() => ({ constraints: OK_SNAP.constraints, fixed_illiquid_weights: {}, current_weights: { cash: 1 } })))
  const { probe } = runSetup(h, { currentId: 'A', current: CLIENT_A })
  const p1 = probe.loadSignals()
  const p2 = probe.loadAlerts()
  await Promise.resolve()
  await new Promise((res) => setImmediate(res)) // 其余源完成，快照仍挂起
  check('S6_加载中:signalsState=loading', probe.signalsState.value === 'loading', { actual: probe.signalsState.value })
  // R21 修复（原断言 `|| true` 恒真）：加载中配置偏离卡不得为 stable（快照未核验）
  const devCard = probe.metricCards.value.find((m) => m.key === 'deviation')
  check('S6_加载中:配置偏离卡不得正常', devCard.level === 'unknown', { actual: devCard.level })
  releaseSnap()
  await Promise.all([p1, p2])
}

// ============ 场景7：A 慢 / B 快——客户切换代际守卫，旧响应不回写 ============
{
  const h = makeHarness()
  const gates = new Map()
  h.api.get = (path) => {
    const key = path.split('?')[0]
    if (gates.has(key)) {
      const g = gates.get(key)
      return g().then((spec) => {
        if (spec.status && spec.status >= 400) {
          const e = new Error(`HTTP ${spec.status}`)
          e.status = spec.status
          throw e
        }
        return spec.body
      })
    }
    return Promise.resolve({})
  }
  let clientNow = 'A'
  let slowSnapResolve
  const slowSnap = new Promise((res) => { slowSnapResolve = res })
  gates.set('/api/clients/A/constraint-snapshot', () => slowSnap.then(() => ({ body: OK_SNAP })))
  gates.set('/api/clients/A/alerts', () => Promise.resolve({ body: { items: [] } }))
  gates.set('/api/business-reviews', () => Promise.resolve({ body: { items: [] } }))
  gates.set('/api/reports', () => Promise.resolve({ body: { items: [] } }))
  gates.set('/api/clients/B/constraint-snapshot', () => Promise.resolve({ body: { constraints: { illiquid_cap: 0.2, cash_floor: 0, asset_class_limits: {} }, fixed_illiquid_weights: { 'PE-9': 0.9 }, current_weights: { cash: 0.1 } } }))
  gates.set('/api/clients/B/alerts', () => Promise.resolve({ body: { items: [] } }))
  const { probe, wsRef, watchers } = runSetup(h, { currentId: 'A', current: CLIENT_A })
  const loadA = probe.loadSignals()
  // 切换到 B（触发 watch → loadSignals 递增 seq）
  wsRef.currentId = 'B'
  for (const w of watchers) w.fn()
  const loadB = probe.loadSignals()
  // B（快）先完成，A 的慢快照之后才回来——迟到响应不得回写 B 的投影
  await loadB
  slowSnapResolve({ body: OK_SNAP })
  await loadA
  // B 的冲突（0.9 > 0.2）应显示；A 的慢响应（无冲突）不得覆盖
  check('S7_B冲突可见', probe.signals.value.some((s) => s.kind === 'conflict'), { signals: probe.signals.value })
  const conflictTexts = probe.signals.value.filter((s) => s.kind === 'conflict').map((s) => s.text).join('|')
  check('S7_是B的快照', conflictTexts.includes('90.0%') || conflictTexts.includes('0.9'), { conflictTexts })
  check('S7_signalsState=ready', probe.signalsState.value === 'ready', { actual: probe.signalsState.value })
}

// ============ 场景8：模板断言——主决策区全清文案必须有 ready 条件守卫 ============
// R21 修复（原正则含 `|无未处置信号` 恒真备选分支）：全清文案必须出现在
// signalsState === 'ready' 的分支内（其后 200 字符窗口内），且该守卫分支之后
// 不得再有无守卫的兜底 v-else 复用同一文案
const readyBranch = source.match(/v-else-if="signalsState === 'ready'"[\s\S]{0,300}?无未处置信号/)
check('S8_全清文案挂ready守卫', readyBranch !== null, {})
const allClearCount = (source.match(/无未处置信号/g) || []).length
check('S8_全清文案无未守卫副本', allClearCount === 1, { count: allClearCount })
// 卡片徽章：非 risk/warn 之外必须有 unknown/forbidden/neutral 类呈现（源码级）
const hasNeutralBadge = /'正常'/.test(source) && /(unknown|forbidden|neutral|未核验|无权限)/.test(source)
check('S8_徽章有未知/无权语义', hasNeutralBadge, {})

console.log(JSON.stringify({
  feature: 'FEAT-20261024-25',
  probe: 'probe_r20_overview_projection.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual OverviewView script setup with stubbed api (5xx/403/empty/data); no live backend, no browser',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
