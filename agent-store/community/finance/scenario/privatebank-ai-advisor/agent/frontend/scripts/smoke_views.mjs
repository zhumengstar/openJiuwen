// FEAT-20261017-10 R02/UX01 验收：八视图（Shell+六路由+报告页）SSR 真组件渲染冒烟。
// 与 R01 的 stub 冒烟不同：不注册任何组件 stub，通过 vite ssrLoadModule 加载真实 SFC，
// 用 app.config.warnHandler 捕获 "Failed to resolve component" 告警；出现即失败。
//
// 本机环境坑（三个视图子代理各自独立复现确认，记入 pitfalls）：
// 1) Node 24 下 vite ssrLoadModule('vue') 直接抛 ERR_AMBIGUOUS_MODULE_SYNTAX
//    （vue 的 node 入口 index.mjs re-export CJS index.js，vite module runner 内联执行 CJS 失败）
//    → resolve.alias 将 'vue' 定向到 dist/vue.esm-bundler.js（纯 ESM）。
// 2) 各视图 import '../api' → api/index.js → router/index.js 顶层 createWebHistory()
//    访问 window → 需在加载任何视图前提供 window/document 垫片（仅测试进程内）。
// 运行：cd frontend && npm run smoke（node scripts/smoke_views.mjs）
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import path from 'node:path'
import { createServer } from 'vite'

const require = createRequire(import.meta.url)

// ---- 测试进程垫片（不修改任何项目文件） ----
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
// pinia/vue-router 也定向到 dist ESM：避免外部化产生的第二实例（setActivePinia 失联）
const piniaEsm = path.join(path.dirname(require.resolve('pinia/package.json')), 'dist', 'pinia.mjs')
const vrEsm = path.join(path.dirname(require.resolve('vue-router/package.json')), 'dist', 'vue-router.mjs')

const server = await createServer({
  root: process.cwd(),
  appType: 'custom',
  logLevel: 'silent',
  server: { middlewareMode: true, hmr: false },
  resolve: {
    alias: [
      { find: /^vue$/, replacement: vueEsm },
      { find: /^vue\/server-renderer$/, replacement: srEsm },
      { find: /^pinia$/, replacement: piniaEsm },
      { find: /^vue-router$/, replacement: vrEsm },
    ],
  },
})

try {
  const { createSSRApp, h } = await server.ssrLoadModule('vue')
  const { renderToString } = await server.ssrLoadModule('vue/server-renderer')
  const { createPinia, setActivePinia } = await server.ssrLoadModule('pinia')
  const vueRouter = await server.ssrLoadModule('vue-router')

  const VIEWS = [
    { name: 'ShellView', path: '/src/views/ShellView.vue', route: '/overview', mustInclude: ['昇衡智投', '未选择（独立试算）'] },
    { name: 'OverviewView', path: '/src/views/OverviewView.vue', route: '/overview', mustInclude: [] },
    { name: 'AllocationView', path: '/src/views/AllocationView.vue', route: '/allocation', mustInclude: [] },
    { name: 'AlternativesView', path: '/src/views/AlternativesView.vue', route: '/alternatives', mustInclude: [] },
    { name: 'LiquidityView', path: '/src/views/LiquidityView.vue', route: '/liquidity', mustInclude: [] },
    { name: 'AgentsView', path: '/src/views/AgentsView.vue', route: '/agents', mustInclude: [] },
    { name: 'EvaluationView', path: '/src/views/EvaluationView.vue', route: '/evaluation', mustInclude: [] },
    { name: 'ReportsView', path: '/src/views/ReportsView.vue', route: '/reports', mustInclude: ['报告与发布'] },
    { name: 'ReviewView', path: '/src/views/ReviewView.vue', route: '/reviews', mustInclude: ['业务复核'] },
  ]

  const failures = []
  for (const v of VIEWS) {
    const mod = await server.ssrLoadModule(v.path)
    const app = createSSRApp({ render: () => h(mod.default) })
    app.config.warnHandler = (msg, _instance, _trace) => {
      if (String(msg).includes('Failed to resolve component')) {
        failures.push({ view: v.name, msg: String(msg).split('\n')[0] })
      }
    }
    const pinia = createPinia()
    setActivePinia(pinia) // renderToString 不经过 mount，需显式激活
    app.use(pinia)
    const router = vueRouter.createRouter({
      history: vueRouter.createMemoryHistory(),
      routes: [{ path: '/:pathMatch(.*)*', component: { render: () => null } }],
    })
    app.use(router)
    await router.push(v.route)
    await router.isReady()
    const html = await renderToString(app)
    assert.ok(html.length > 100, `${v.name} SSR 输出过短（${html.length} chars）`)
    // 未解析组件会被渲染为原生自定义元素（小写标签），出现即说明 UX01 未修复
    if (/<statebox|<agentpanel/i.test(html)) failures.push({ view: v.name, msg: '渲染出未解析的自定义元素 <statebox>/<agentpanel>' })
    for (const s of v.mustInclude) {
      assert.ok(html.includes(s), `${v.name} SSR 输出缺少关键内容：${s}`)
    }
    console.log(`ok ${v.name} SSR 渲染（${html.length} chars）`)
  }

  if (failures.length) {
    console.error('FAIL：组件解析告警/未解析元素（UX01 未修复）：')
    for (const f of failures) console.error(`  [${f.view}] ${f.msg}`)
    process.exitCode = 1
  } else {
    console.log(`PASS：${VIEWS.length} 个视图 SSR 真组件冒烟通过（零组件解析告警，无 stub）`)
  }
} finally {
  await server.close()
}
