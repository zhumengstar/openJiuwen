// FEAT-20261031-58（P4 T4.1 / ALT-SOURCE）：另类资产估值页 SSR 真组件断言。
// 为什么不用既有两层证据：
//  - harness.mjs 只执行 <script setup>，不渲染模板，拿不到「信息截止」这类插值结果；
//  - scripts/smoke_views.mjs 对 AlternativesView 的 mustInclude 为空，且不预置 store；
// 且 SSR 不执行 onMounted（loadHoldings 不跑），故必须用 pinia 预置 workspace store 后
// renderToString 真 SFC，断言才落在"渲染结果"上。
// 运行：cd frontend && node --test "src/views/__tests__/*.test.mjs"
import test, { after, before } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import path from 'node:path'
import { createServer } from 'vite'

const require = createRequire(import.meta.url)

// ---- 测试进程垫片（与 scripts/smoke_views.mjs 同源：src/api 顶层 createWebHistory 需要 window） ----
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
const piniaEsm = path.join(path.dirname(require.resolve('pinia/package.json')), 'dist', 'pinia.mjs')
const vrEsm = path.join(path.dirname(require.resolve('vue-router/package.json')), 'dist', 'vue-router.mjs')

let server
let ctx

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
        { find: /^pinia$/, replacement: piniaEsm },
        { find: /^vue-router$/, replacement: vrEsm },
      ],
    },
  })
  ctx = {
    vue: await server.ssrLoadModule('vue'),
    ssr: await server.ssrLoadModule('vue/server-renderer'),
    pinia: await server.ssrLoadModule('pinia'),
    router: await server.ssrLoadModule('vue-router'),
    wsStore: await server.ssrLoadModule('/src/stores/workspace.js'),
    view: (await server.ssrLoadModule('/src/views/AlternativesView.vue')).default,
  }
})

after(async () => {
  if (server) await server.close()
})

/** 用预置的 workspace 状态渲染真实 AlternativesView，返回剥掉 SSR 分片注释的 HTML。 */
async function renderAlternatives({ clients, currentId }) {
  const { createSSRApp, h } = ctx.vue
  const { renderToString } = ctx.ssr
  const { createPinia, setActivePinia } = ctx.pinia

  const pinia = createPinia()
  setActivePinia(pinia) // renderToString 不经过 mount，需显式激活
  const ws = ctx.wsStore.useWorkspaceStore()
  ws.clients = clients
  ws.currentId = currentId

  const app = createSSRApp({ render: () => h(ctx.view) })
  app.use(pinia)
  const router = ctx.router.createRouter({
    history: ctx.router.createMemoryHistory(),
    routes: [{ path: '/:pathMatch(.*)*', component: { render: () => null } }],
  })
  app.use(router)
  await router.push('/alternatives')
  await router.isReady()
  const html = await renderToString(app)
  // SSR 分片注释（<!--[--> / <!---->）会插在插值/条件块之间，不参与断言
  return html.replace(/<!--[\s\S]*?-->/g, '')
}

const CLIENT = { client_id: 'c1', display_name: '演示客户', as_of: '2026-10-01T00:00:00+08:00' }

test('ALT-SOURCE：选中客户时信息截止取客户 as_of（2026-10-01），输入标注"用户输入 · 未核验"', async () => {
  const html = await renderAlternatives({ clients: [CLIENT], currentId: 'c1' })

  assert.ok(html.includes('信息截止 2026-10-01'), '资产面板"信息截止"未取当前客户 as_of')
  assert.ok(html.includes('来源截止 2026-10-01'), '参数折叠的来源截止未取当前客户 as_of')
  assert.ok(html.includes('用户输入 · 未核验'), '缺少"用户输入 · 未核验"标注')
  assert.ok(html.includes('（以下为用户声明输入，尚未核验）'), '缺少估值输入未核验提示')
  assert.match(html, /class="pba-chip pba-chip-gold"[^>]*>演示客户</, '页头未显示当前客户名')
  assert.ok(!html.includes('>独立试算<'), '选中客户时不应显示"独立试算"')
})

test('ALT-SOURCE：取消客户后截止显示 —（不得残留上一客户日期）', async () => {
  const html = await renderAlternatives({ clients: [CLIENT], currentId: '' })

  assert.ok(html.includes('信息截止 —'), '取消客户后信息截止应为 —')
  assert.ok(!html.includes('信息截止 2026-10-01'), '取消客户后不得残留上一客户的截止日期')
  assert.match(html, /class="pba-chip pba-chip-gold"[^>]*>独立试算</, '取消客户后页头应显示"独立试算"')
  assert.ok(html.includes('用户输入 · 未核验'), '独立试算仍需保留"用户输入 · 未核验"标注')
})
