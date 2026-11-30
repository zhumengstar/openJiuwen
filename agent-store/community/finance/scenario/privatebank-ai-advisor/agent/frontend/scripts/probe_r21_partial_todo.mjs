// FEAT-20261024-26 R20/partial-todo 剩余出口 P2 探针：离线驱动实际 OverviewView 源码
// （完整 template SSR，StateBox 以 props 文本适配——评审 R21 independent_probe.mjs 同源方式），
// 断言（收口清单 R21 行：某来源失败提示与已知待办列表同时渲染；无待办只在成功空集）：
//   1) 复核503 + 已知高风险预警 → 待办区：partial 失败提示 与 todo-list（"[预警·高] 合成已知缺口40万元"）
//      同时渲染（改前缺陷：只剩 StateBox(partial)，可核验待办被吞）；
//   2) 预警403 + 已知复核待办 → forbidden 提示 与 todo-list（"[复核] …"）同时渲染；
//   3) 成功空集（三源成功）→ 才显示"无待办"空态；
//   4) partial_error 且无可核验待办 → 不显示"无待办"，提示如实区分部分失败；
//   5) 既有七场景不回退（R20 已关闭语义的锚点，配合 probe_r20_overview_projection 回归）。
// 运行：cd frontend && node scripts/probe_r21_partial_todo.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'
import { createRequire } from 'node:module'

const root = new URL('..', import.meta.url).pathname.replace(/\/$/, '').replace(/^\/([A-Za-z]:)/, '$1')
const req = createRequire(root + '/frontend/package.json')
const Vue = req('vue')
const { renderToString } = req('@vue/server-renderer')

const read = (name) => fs.readFileSync(new URL('../src/views/' + name + '.vue', import.meta.url), 'utf8')
const extract = (src) => src.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
const bindings = (s) => [...s.matchAll(/^(?:(?:const|let)\s+([A-Za-z_]\w*)|(?:async\s+)?function\s+([A-Za-z_]\w*))/gm)].map((m) => m[1] || m[2])

const setup = extract(read('OverviewView'))
const template = read('OverviewView').match(/<template>([\s\S]*)<\/template>\s*<style/)[1]

const snap = { constraints: { cash_floor: 0 }, current_weights: { cash: 1 } }
const conflict = { constraints: { asset_class_limits: { bond: 0.4 } }, current_weights: { bond: 0.6 } }
const alert = { id: 'fixture-alert', state: 'open', severity: 'high', category: 'liquidity_gap', summary: '合成已知缺口40万元', data_cutoff: '2026-10-01' }
const pendingReview = { id: 'rev-1', state: 'pending', title: 'PE-1 估值复核', client_id: 'A' }

const link = { props: ['to'], setup: (props, { slots }) => () => Vue.h('a', { href: props.to }, slots.default?.()) }
// StateBox 以 state/title/detail props 文本适配（评审 R21 同源方式）
const stateBox = { props: ['state', 'title', 'detail'], setup: (p) => () => Vue.h('aside', { 'data-state': p.state }, [p.title, ' ', p.detail]) }

function harness({ fail = [], snapshot = snap, alerts = [], reviews = [] } = {}) {
  const ws = Vue.reactive({ currentId: 'A', current: { display_name: '合成客户A', profile: {} }, loadClients: () => {}, cutoff: '2026-10-01' })
  const ctx = {
    ref: Vue.ref, computed: Vue.computed, onMounted: () => {}, watch: () => {},
    useWorkspaceStore: () => ws, useAuthStore: () => ({ role: 'admin' }),
    api: {
      get: (path) => {
        const f = fail.find((x) => path.includes(x.path))
        if (f) return Promise.reject({ status: f.status, message: 'controlled ' + f.status })
        if (path.includes('constraint-snapshot')) return Promise.resolve(snapshot)
        if (path.startsWith('/api/alerts')) return Promise.resolve({ items: alerts })
        if (path.startsWith('/api/business-reviews')) return Promise.resolve({ items: reviews })
        return Promise.resolve({ items: [] })
      },
    },
    fmtWan: String, fmtPct: String, fmtMonth: String, fmtDateTime: String, negCls: () => '', fmtSignedWan: String,
  }
  vm.runInNewContext(setup + '\n;globalThis.p={' + bindings(setup).join(',') + '};', ctx)
  // 模板引用的格式化函数在 setup 运行后回填（vm ctx 中同名绑定已存在，模板 render 需从实例取）
  Object.assign(ctx.p, { fmtWan: String, fmtPct: String, fmtMonth: String, fmtDateTime: String, negCls: () => '', fmtSignedWan: String })
  return { p: ctx.p, ws }
}

async function render(p) {
  return renderToString(Vue.createSSRApp({
    setup: () => p,
    components: { RouterLink: link, StateBox: stateBox },
    render: Vue.compile('<main>' + template + '</main>'),
  }))
}

const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

async function one(name, opts) {
  const h = harness(opts)
  await Promise.all([h.p.loadSignals(), h.p.loadAlerts()])
  return { html: await render(h.p), h }
}

// ============ 场景1：复核503 + 已知高风险预警（评审反例，改前失败） ============
{
  const { html } = await one('partial_reviews_failed', { fail: [{ path: '/api/business-reviews', status: 503 }], snapshot: conflict, alerts: [alert] })
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S1:失败提示可见', /data-state="partial"/.test(todoSection), { todoSection: todoSection.slice(0, 300) })
  check('S1:已知待办同时渲染', todoSection.includes('合成已知缺口40万元'), { todoSection: todoSection.slice(0, 500) })
  check('S1:待办为链接可跳转', /href="\/liquidity"/.test(todoSection), {})
  check('S1:不显示无待办空态', !todoSection.includes('无待办'), {})
}

// ============ 场景2：预警403 + 已知复核待办 → forbidden 提示与复核待办同时渲染 ============
{
  const { html } = await one('forbidden_alerts_known_review', { fail: [{ path: '/api/alerts', status: 403 }], snapshot: snap, reviews: [pendingReview] })
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S2:无权限提示可见', /data-state="(partial|forbidden)"/.test(todoSection), { todoSection: todoSection.slice(0, 300) })
  check('S2:复核待办同时渲染', todoSection.includes('PE-1 估值复核'), { todoSection: todoSection.slice(0, 500) })
  check('S2:不显示无待办空态', !todoSection.includes('无待办'), {})
}

// ============ 场景3：成功空集 → "无待办"（唯一合法空态） ============
{
  const { html } = await one('all_success_empty', {})
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S3:成功空集显示无待办', todoSection.includes('无待办'), { todoSection: todoSection.slice(0, 300) })
  check('S3:成功空集不显示失败提示', !/data-state="(partial|forbidden|error)"/.test(todoSection), {})
}

// ============ 场景4：partial_error 且无可核验待办 → 不显示"无待办"，如实区分 ============
{
  const { html } = await one('partial_no_verifiable_todo', { fail: [{ path: '/api/alerts', status: 503 }, { path: '/api/business-reviews', status: 503 }], snapshot: snap })
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S4:不显示无待办', !todoSection.includes('无待办'), { todoSection: todoSection.slice(0, 300) })
  check('S4:失败提示可见', /data-state="partial"/.test(todoSection), {})
}

// ============ 场景5：快照503+预警复核失败但已知预警待办仍在（多源失败） ============
{
  const { html } = await one('partial_snap_alerts_failed_known_alert', { fail: [{ path: 'constraint-snapshot', status: 503 }, { path: '/api/business-reviews', status: 503 }], alerts: [alert] })
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S5:多源失败下已知预警待办仍在', todoSection.includes('合成已知缺口40万元'), { todoSection: todoSection.slice(0, 500) })
}

// ============ 场景6：加载中（不回退锚点） ============
{
  const h = harness({ hold: true })
  const pending = [h.p.loadSignals(), h.p.loadAlerts()]
  const html = await render(h.p)
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S6:加载中显示核验中', /data-state="loading"/.test(todoSection), { todoSection: todoSection.slice(0, 200) })
  await Promise.all(pending)
}

// ============ 场景7：成功有已知风险（不回退锚点：正常渲染待办，无失败提示） ============
{
  const { html } = await one('known_risk_ok', { snapshot: conflict, alerts: [alert] })
  const todoSection = html.match(/<section class="pba-card todo-side">[\s\S]*?<\/section>/)?.[0] || ''
  check('S7:已知风险待办正常渲染', todoSection.includes('合成已知缺口40万元'), {})
  check('S7:无失败提示', !/data-state="partial"/.test(todoSection), {})
}

console.log(JSON.stringify({
  feature: 'FEAT-20261024-26',
  probe: 'probe_r21_partial_todo.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual OverviewView setup + full template SSR; controlled API (503/403/data); no live injection; StateBox prop adapter',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
