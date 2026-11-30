// FEAT-20261031-58（P1）：共享 node:vm 桩。
// 目的：直接执行 *View.vue 的真实 <script setup>，让断言落在行为层。
// 风险1（plan-and-task.md）：页面新增依赖会让每文件各写一套桩而漂移，故集中在此。
// R49/FEAT58-WATCH-SOURCE-DISCRIMINATION：ref/reactive/computed/watch/nextTick 复用
// 项目已有的 Vue 依赖，真实搜索 ref 变化会自动触发 watch，不再手动调用全部回调；
// 因此“watch 订阅了错误 ref”的源码副本会真实表现为不触发。
// 运行：cd frontend && node --test "src/views/__tests__/*.test.mjs"
import fs from 'node:fs'
import vm from 'node:vm'
import { ref, reactive, computed, watch, nextTick } from 'vue'

/** 读取 SFC，抽出 <script setup> 并去掉 import 行（依赖由本 harness 注入）。 */
export function readScriptSetup(path) {
  const src = fs.readFileSync(path, 'utf8')
  const m = src.match(/<script setup>([\s\S]*?)<\/script>/)
  if (!m) throw new Error(`未找到 <script setup>：${String(path)}`)
  return { src, setup: m[1].replace(/^import .*$/gm, '') }
}

/** 读取 <template> 原文（源码驱动断言的辅助证据，不作唯一证据）。 */
export function readTemplate(path) {
  const src = fs.readFileSync(path, 'utf8')
  const m = src.match(/<template>[\s\S]*<\/template>/)
  if (!m) throw new Error(`未找到 <template>：${String(path)}`)
  return m[0]
}

/**
 * 执行真实 <script setup>。
 * @param {string|URL} path  SFC 路径
 * @param {object} options
 *   - expose: 需要暴露到 probe 的顶层标识符（函数/常量/ref 等）
 *   - auth: useAuthStore() 返回值，默认 expert + 全权限
 *   - ws: useWorkspaceStore() 返回值（AlternativesView 需要）
 *   - get/post: 注入 mock，返回 Promise；同时记录调用到 apiCalls
 *   - transformSetup: 对抽取出的 <script setup> 原文做受控变异（辨错用例用）
 * @returns {{probe: object, api, apiCalls: {get: string[], post: {url: string, body: any}[]}, auth, ws, watchCount: number, nextTick: Function}}
 */
export function mountSetup(path, options = {}) {
  const { setup: rawSetup } = readScriptSetup(path)
  const setup = options.transformSetup ? options.transformSetup(rawSetup) : rawSetup
  const watchHandles = []
  const apiCalls = { get: [], post: [] }
  const api = {
    get(url) {
      apiCalls.get.push(url)
      return options.get ? options.get(url) : Promise.resolve({ items: [] })
    },
    post(url, body) {
      apiCalls.post.push({ url, body })
      return options.post ? options.post(url, body) : Promise.resolve({})
    },
  }
  const auth = options.auth || { principal: { role: 'expert' }, can: () => true }
  const ws = options.ws || reactive({
    currentId: '',
    epoch: 0,
    cutoff: '',
    clients: [],
    bumpEpoch() { this.epoch += 1 },
  })
  const context = {
    ref,
    reactive,
    computed,
    // 真实 Vue watch：只跟踪各自订阅的 ref；用例改变搜索值后 await nextTick() 即可。
    watch: (source, cb, opts) => {
      const stop = watch(source, cb, opts)
      watchHandles.push({ source, cb, stop })
      return stop
    },
    onMounted: () => {},
    api,
    auth,
    useAuthStore: () => auth,
    useWorkspaceStore: () => ws,
    StateBox: {},
    RouterLink: {},
    // 模板 helper 在 script 顶层无引用；todayLocal 在 AlternativesView 顶层被调用
    todayLocal: () => '2026-10-31',
    fmtDateTime: (v) => (v == null ? '—' : String(v)),
    fmtWan: (v) => (v == null ? '—' : String(v)),
  }
  const expose = options.expose || []
  const tail = expose.length ? `\n;globalThis.__probe = {${expose.join(',')}};` : ''
  vm.runInNewContext(setup + tail, context, { filename: String(path) })
  return {
    probe: context.__probe || {},
    api,
    apiCalls,
    auth,
    ws,
    watchCount: watchHandles.length,
    /** 与页面同源的 Vue nextTick：等待 watch 的 pre 队列刷新，不手动调用回调。 */
    nextTick,
  }
}
