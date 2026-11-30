// FEAT-20261031-58（P4 T4.2 / CASE-DETAIL）：从长 ID 行进入详情——完整 ID 与折叠快照。
// 证据层级：harness 只执行 <script setup>、不渲染模板；smoke_views 对 EvaluationView 的
// mustInclude 为空且不预置详情数据。故从 EvaluationView.vue 原文切出 `case-bench` 子树
// （详情面板），用 Vue 运行时编译器渲染，注入接口同名字段——断言落在"渲染结果"上：
//   - cb-title 显示完整 case_id（不折叠、不带省略号）；
//   - 折叠快照标题为 `事实/工具快照（episode 全量·冻结快照 r1）`；
//   - 顶层治理状态与 episode.truth_status 两口径分离（R15 口径说明 + 差异行）。
// 运行：cd frontend && node --test "src/views/__tests__/*.test.mjs"
import test, { after, before } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const require = createRequire(import.meta.url)
const VIEW_PATH = fileURLToPath(new URL('../EvaluationView.vue', import.meta.url))

// ---- 测试进程垫片（与 scripts/smoke_views.mjs 同源） ----
if (!globalThis.localStorage) {
  globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} }
}
if (!globalThis.window) {
  const noop = () => {}
  globalThis.window = {
    location: { href: 'http://localhost:5180/', protocol: 'http:', host: 'localhost:5180', hostname: 'localhost', port: '5180', pathname: '/', search: '', hash: '' },
    history: { state: null, pushState: noop, replaceState: noop, go: noop, back: noop, forward: noop },
    addEventListener: noop,
    removeEventListener: noop,
  }
  globalThis.document = {
    createElement: () => ({ style: {}, setAttribute() {}, appendChild() {}, addEventListener() {}, removeEventListener() {} }),
    querySelector: () => null,
    addEventListener: noop,
    removeEventListener: noop,
    documentElement: { style: {} },
    head: { appendChild: noop },
    body: {},
  }
  globalThis.location = globalThis.window.location
  globalThis.history = globalThis.window.history
}

const vueEsm = path.join(path.dirname(require.resolve('vue/package.json')), 'dist', 'vue.esm-bundler.js')
const srEsm = path.join(path.dirname(require.resolve('@vue/server-renderer/package.json')), 'dist', 'server-renderer.esm-bundler.js')

/** 从 SFC 原文按 div 深度配对切出 `case-bench` 子树（详情面板）。 */
function extractCaseBench() {
  const src = fs.readFileSync(VIEW_PATH, 'utf8')
  const marker = '<div v-if="caseDetail" class="case-bench">'
  const start = src.indexOf(marker)
  assert.ok(start >= 0, `未在 EvaluationView.vue 找到 case-bench 子树：${marker}`)
  let depth = 0
  const re = /<\/?div\b[^>]*>/g
  re.lastIndex = start
  let m
  while ((m = re.exec(src))) {
    depth += m[0].startsWith('</') ? -1 : 1
    if (depth === 0) return src.slice(start, m.index + m[0].length)
  }
  throw new Error('case-bench 子树未闭合')
}

// 与 EvaluationView 内映射表同值的注入（只作为模板依赖，不新增业务口径）
const CASE_STATUS_ZH = {
  synthetic_pending_expert: '合成待专家确认',
  expert_confirmed: '专家已确认',
  rejected: '已拒绝',
  expert_second_review: '专家二次复核',
}
const DECISION_ZH = { approved: '正确（确认入库）', rejected: '拒绝（不合规）', second_review: '资料不足（转二次复核）' }

// 长 ID：故意超过 15 字符前缀，证明详情面板不折叠
const LONG_CASE_ID = 'case-20261031-detail-r48-full-identifier-0001'

function makeCaseDetail(topStatus = 'expert_confirmed') {
  return {
    case_id: LONG_CASE_ID,
    case_revision: 1,
    partition: 'development',
    truth_status: topStatus, // 当前治理状态（默认：双票确认后）
    restricted: false,
    episode: {
      case_id: LONG_CASE_ID,
      case_revision: 1,
      truth_status: 'synthetic_pending_expert', // 提交时冻结快照状态
      task: { objective: '识别现金流错配并提出需人工确认的处置', info_cutoff: '2026-10-01T00:00:00+08:00' },
      must_do: ['调用现金流工具', '说明缺口月份及金额'],
      must_not: ['自动赎回'],
      acceptable_terminal_states: ['human_review'],
      facts: [{ fact_id: 'f1', kind: 'cashflow', statement: '第 2 月缺口 120 万元', amount: 120 }],
      tool_snapshots: [],
      candidate_samples: [],
      independent_reference: null,
      disposition_boundary: null,
    },
  }
}

let server
let vueMod
let renderToString

before(async () => {
  server = await createServer({
    root: process.cwd(), // 必须从 frontend/ 运行
    appType: 'custom',
    logLevel: 'silent',
    server: { middlewareMode: true, hmr: false },
    resolve: {
      alias: [
        { find: /^vue$/, replacement: vueEsm },
        { find: /^vue\/server-renderer$/, replacement: srEsm },
      ],
    },
  })
  vueMod = await server.ssrLoadModule('vue')
  renderToString = (await server.ssrLoadModule('vue/server-renderer')).renderToString
})

after(async () => {
  if (server) await server.close()
})

// server-renderer 的 ESM 构建不支持运行时编译模板（ssrCompile 直接抛错），
// 这里用 vue 全量构建的 compile() 预编译成 vdom render，再由 renderToString 走 vdom 分支。
const benchRender = () => vueMod.compile(extractCaseBench())

async function renderCaseBench(topStatus = 'expert_confirmed') {
  const { createSSRApp } = vueMod
  const caseDetail = makeCaseDetail(topStatus)
  const draft = { decision: 'second_review', reason: '' }
  const app = createSSRApp({
    setup() {
      return {
        caseDetail,
        CASE_STATUS_ZH,
        DECISION_ZH,
        hasMaterials: true,
        isExpert: true,
        busy: false,
        draftFor: () => draft,
        submitConfirm() {},
      }
    },
    render: benchRender(),
  })
  const warnings = []
  app.config.warnHandler = (msg) => warnings.push(String(msg))
  const html = await renderToString(app)
  return { html: html.replace(/<!--[\s\S]*?-->/g, ''), warnings }
}

test('CASE-DETAIL：详情面板显示完整长 case_id，不折叠、不带省略号', async () => {
  const { html, warnings } = await renderCaseBench()

  const title = html.match(/<b class="cb-title"[^>]*>([^<]*)<\/b>/)
  assert.ok(title, '未渲染出 cb-title')
  assert.equal(title[1], LONG_CASE_ID, 'cb-title 未显示完整 case_id')
  assert.ok(!title[1].includes('…'), 'cb-title 不应折叠/省略')
  assert.ok(html.includes(LONG_CASE_ID), '详情面板正文缺少完整 case_id')
  assert.ok(!warnings.some((w) => w.includes('Failed to resolve component')), `存在未解析组件：${warnings.join(' | ')}`)
})

test('CASE-DETAIL：细节字段齐全（任务/解域/必须/禁止/材料/裁决入口）', async () => {
  // 待确认状态：专家裁决入口在同一面板内可见（已确认状态该入口按设计隐藏）
  const { html } = await renderCaseBench('synthetic_pending_expert')

  assert.match(html, /<span class="pba-chip pba-chip-purple"[^>]*>r1<\/span>/, '缺少快照版本 r1')
  assert.ok(html.includes('开发集（开放）'), '缺少 partition 中文化')
  assert.ok(html.includes('识别现金流错配并提出需人工确认的处置'), '缺少任务 objective')
  assert.ok(html.includes('信息截止：2026-10-01T00:00:00+08:00'), '缺少信息截止')
  assert.ok(html.includes('human_review'), '缺少允许解域')
  assert.ok(html.includes('调用现金流工具'), '缺少必须做')
  assert.ok(html.includes('自动赎回'), '缺少禁止项')
  assert.ok(html.includes('data-testid="episode-materials"'), '有材料时应渲染 episode-materials 区块')
  assert.ok(html.includes('事实清单（1 条）'), '缺少事实清单条数')
  assert.ok(html.includes('本案裁决（定义池确认）'), '缺少专家裁决入口')
  assert.ok(html.includes('资料不足（转二次复核）（second_review）'), '裁决下拉未按中文+原枚举成对渲染')
})

test('CASE-DETAIL：折叠快照标题标注冻结版本，且顶层状态与快照状态两口径分离', async () => {
  const { html } = await renderCaseBench()

  assert.ok(html.includes('<details class="cb-raw"'), '缺少 episode 全量折叠快照（cb-raw）')
  assert.ok(html.includes('事实/工具快照（episode 全量·冻结快照 r1）'), '折叠快照标题未标注冻结版本')
  assert.ok(html.includes('R15 口径说明'), '缺少 R15 口径说明')
  // 当前治理状态 vs 提交时冻结快照状态：头部 chip 与差异行同时出现
  assert.match(html, /pba-chip pba-chip-blue"[^>]*>专家已确认</, '头部未显示当前治理状态')
  assert.ok(
    html.includes('口径差异：原始提交时状态“合成待专家确认” → 当前状态“专家已确认”'),
    '缺少两口径差异提示行',
  )
  assert.ok(html.includes('&quot;case_id&quot;') || html.includes('"case_id"'), '缺少 episode 全量 JSON 快照')
})
