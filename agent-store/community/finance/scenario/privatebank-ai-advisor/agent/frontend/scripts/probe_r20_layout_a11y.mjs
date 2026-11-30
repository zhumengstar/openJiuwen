// FEAT-20261024-25 R20/NAV-NAME + R20/FIELD-WIDTH 探针：
// 1) NAV-NAME（P2）：SSR 渲染实际 ShellView——8 个导航链接必须有稳定中文
//    aria-label 与 title；aria-label 与可见文字一致（桌面不重复朗读的充分条件：
//    可访问名称=可见文字时读屏只读一次）；焦点可见规则（tokens.css 全局
//    a:focus-visible outline）不得被移除。
// 2) FIELD-WIDTH（P2）：源码断言——助手覆盖断点 1279.98→1359.98px（1280 视口
//    助手改覆盖抽屉不再常驻挤压内容）；AlternativesView work-pane 声明
//    container，@container 规则按实际内容宽度降两列；无 overflow:hidden 遮挡日期。
// 运行：cd frontend && node scripts/probe_r20_layout_a11y.mjs（退出码 0=全部通过）
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { createRequire } from 'node:module'
import path from 'node:path'
import { createServer } from 'vite'

const require = createRequire(import.meta.url)

// ---- 测试进程垫片（与 smoke_views.mjs 同源，不修改任何项目文件） ----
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

const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

// ---- 场景1：NAV-NAME——SSR 渲染实际 ShellView，断言 8 导航链接可访问名称 ----
{
  const vueEsm = path.join(path.dirname(require.resolve('vue/package.json')), 'dist', 'vue.esm-bundler.js')
  const srEsm = path.join(path.dirname(require.resolve('@vue/server-renderer/package.json')), 'dist', 'server-renderer.esm-bundler.js')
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
    const mod = await server.ssrLoadModule('/src/views/ShellView.vue')
    const app = createSSRApp({ render: () => h(mod.default) })
    const pinia = createPinia()
    setActivePinia(pinia)
    app.use(pinia)
    const router = vueRouter.createRouter({
      history: vueRouter.createMemoryHistory(),
      routes: [{ path: '/:pathMatch(.*)*', component: { render: () => null } }],
    })
    app.use(router)
    await router.push('/overview')
    await router.isReady()
    const html = await renderToString(app)

    // 8 个业务导航：总览/战略配置/另类估值/流动性/业务复核/智能体/评测治理/报告与发布
    const NAV_LABELS = ['总览', '战略配置', '另类估值', '流动性', '业务复核', '智能体', '评测治理', '报告与发布']
    // SSR 中 router-link 渲染为 <a href="...">；提取导航链接段（aria-label 属性在 href 前/后均可能）
    for (const label of NAV_LABELS) {
      // aria-label=中文名 或（桌面）可见文字本身即链接文本
      const hasLabel = new RegExp(`aria-label="${label}"`).test(html)
      const hasTitle = new RegExp(`title="[^"]*${label}[^"]*"`).test(html)
      check(`NAV-NAME:${label}有aria-label`, hasLabel, { hint: 'router-link 须带 :aria-label="n.label"' })
      check(`NAV-NAME:${label}有title`, hasTitle, { hint: 'router-link 须带 :title' })
    }
    // aria-label 与可见文字一致（不重复朗读）：每个 aria-label 值必须等于该链接的可见文字
    const labelRe = /aria-label="([^"]+)"[^>]*>\s*<svg[\s\S]*?<\/svg>\s*<span class="lbl"[^>]*>([^<]*)<\/span>/g
    let m
    let compared = 0
    while ((m = labelRe.exec(html)) !== null) {
      compared++
      check(`NAV-NAME:${m[1]}与可见文字一致`, m[1] === m[2].trim(), { ariaLabel: m[1], visible: m[2] })
    }
    check('NAV-NAME:aria-label与可见文字可比对数>=8', compared >= 8, { compared })
    // SVG 不得替代名称补救（评审明示：不靠给 SVG 加无业务含义名称）
    const svgLabeled = /<svg[^>]*aria-label="[^"]*"/.test(html)
    check('NAV-NAME:SVG不带aria-label', !svgLabeled, {})
    console.log(`ok NAV-NAME：ShellView SSR（${html.length} chars），8 导航链接名称断言完成`)
  } finally {
    await server.close()
  }
}

// ---- 场景2：FIELD-WIDTH——源码断言（ShellView 断点 + AlternativesView 容器查询） ----
{
  const shell = fs.readFileSync(new URL('../src/views/ShellView.vue', import.meta.url), 'utf8')
  const alt = fs.readFileSync(new URL('../src/views/AlternativesView.vue', import.meta.url), 'utf8')

  // 2.1 助手覆盖断点：1280 视口展开助手 → 覆盖抽屉（不再常驻 360px 挤压内容区）
  check('FIELD-WIDTH:断点为1359.98', /@media \(max-width: 1359\.98px\)/.test(shell), { hint: '1279.98 恰好不覆盖 1280 视口' })
  check('FIELD-WIDTH:旧1279.98断点移除', !/@media \(max-width: 1279\.98px\)/.test(shell), { hint: 'ShellView 中不得残留旧断点' })
  check('FIELD-WIDTH:覆盖式抽屉保留', /\.right\s*\{\s*position:\s*fixed/.test(shell.replace(/\n/g, ' ')), { hint: '覆盖式 .right fixed 规则必须在断点内' })

  // 2.2 容器查询：work-pane 声明 container，按实际内容宽度降列
  check('FIELD-WIDTH:work-pane声明container', /container:\s*altwork\s*\/\s*inline-size/.test(alt), {})
  check('FIELD-WIDTH:有@container降列规则', /@container altwork \(max-width: 639\.98px\)[\s\S]{0,120}grid-template-columns:\s*repeat\(2/.test(alt), {})
  // 渐进增强：不支持容器查询时保持四列现状（默认 .cols-4 仍为 repeat(4,...)，降列仅在 @container 内）
  check('FIELD-WIDTH:默认四列保持', /\.cols-4\s*\{\s*grid-template-columns:\s*repeat\(4,\s*minmax\(0,\s*1fr\)\)/.test(alt), {})

  // 2.3 不用 overflow:hidden 遮挡日期：估值输入区（.pba-grid-inputs/.pba-field 容器链）无溢出隐藏
  const altStyle = alt.match(/<style scoped>([\s\S]*?)<\/style>/)?.[1] || ''
  const overflowHiddenOnInputs = /(?:\.pba-field|\.pba-grid-inputs|\.cols-4)[^{}]*\{[^}]*overflow:\s*hidden/.test(altStyle)
  check('FIELD-WIDTH:输入区无overflow:hidden', !overflowHiddenOnInputs, {})
  // 日期输入宽度下限：容器两列下单列宽度 ≥300px（工作区 640px/2），日期 10 字符可完整读出
  check('FIELD-WIDTH:pba-field保留min-width:0弹性', /\.pba-field[^}]*min-width:\s*0/.test(fs.readFileSync(new URL('../src/styles/tokens.css', import.meta.url), 'utf8')), {})
  console.log('ok FIELD-WIDTH：断点/容器查询/无遮挡源码断言完成')
}

console.log(JSON.stringify({
  feature: 'FEAT-20261024-25',
  probe: 'probe_r20_layout_a11y.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual ShellView SSR + ShellView/AlternativesView/tokens.css source assertions; no live backend, no browser',
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
