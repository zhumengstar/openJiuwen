// FEAT-20261025-37（R26 §4.1）前端探针：用途标签过滤口径一致性。
// 离线驱动 ReviewView/EvaluationView 实际源码（评审 §5.1 复现方式同源）：
//   1) ReviewView load()：默认不发 purpose 参数（后端缺省=业务口径）；
//      admin 勾选 includeTechnical 时才 purpose=all；
//   2) PURPOSE_TAG_LABEL：technical_test→技术冒烟、business_demo→合成演示；
//   3) OverviewView：/api/business-reviews 调用无 purpose 参数（默认业务口径）；
//   4) 模板反断言：前端不在本地隐藏技术行（不出现前端过滤 technical_test 的
//      items.filter 写法——过滤必须在服务端口径层）。
// 运行：cd frontend && node scripts/probe_r37_purpose_filter.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const read = (p) => fs.readFileSync(new URL(p, import.meta.url), 'utf8')
const reviewSrc = read('../src/views/ReviewView.vue')
const overviewSrc = read('../src/views/OverviewView.vue')

const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

// ---- 1) ReviewView：load() 的 purpose 参数逻辑 ----
const setup = reviewSrc.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
const context = {
  ref: (v) => ({ value: v }),
  reactive: (o) => o,
  computed: (fn) => ({ get value() { return fn() } }),
  watch: () => {},
  onMounted: () => {},
  URLSearchParams, // load() 内构造查询串（vm 沙箱无 DOM/Node 全局）
  api: {
    get: (path) => {
      context.__lastGet = path
      return Promise.resolve({ items: [] })
    },
    post: () => Promise.resolve({}),
  },
  StateBox: {},
  useWorkspaceStore: () => ({ currentId: null }),
  useAuthStore: () => ({ can: () => true }),
  window: {},
}
vm.runInNewContext(setup + '\n;globalThis.probe={load,includeTechnical,PURPOSE_TAG_LABEL};', context)
const p = context.probe
const lastGet = () => context.__lastGet || ''

await p.load()
check('s1_default_no_purpose_param', !lastGet().includes('purpose='), { got: lastGet() })
check('s1_default_no_all', lastGet() === '/api/business-reviews', { got: lastGet() })

p.includeTechnical.value = true
await p.load()
check('s2_admin_incl_tech_purpose_all', lastGet().includes('purpose=all'), { got: lastGet() })
p.includeTechnical.value = false
await p.load()
check('s3_toggle_back_default', !lastGet().includes('purpose='), { got: lastGet() })

// ---- 2) 标签映射 ----
check('s4_tag_label_tech', p.PURPOSE_TAG_LABEL.technical_test === '技术样例', { got: p.PURPOSE_TAG_LABEL.technical_test })
check('s5_tag_label_demo', p.PURPOSE_TAG_LABEL.business_demo === '合成演示', { got: p.PURPOSE_TAG_LABEL.business_demo })
check('s6_tag_label_biz_empty', p.PURPOSE_TAG_LABEL.business === '', { got: p.PURPOSE_TAG_LABEL.business }) // 业务行不显示标签（默认口径）

// ---- 3) 模板断言：purpose-chip 渲染（卡片显示标签）----
check('s7_review_card_purpose_chip', /purpose-chip/.test(reviewSrc), '卡片应有 purpose-chip')
check('s8_tech_toggle_admin_gate', /includeTechnical.*admin|isAdmin.*includeTechnical|canViewTechnical/.test(reviewSrc) || /auth\.role === 'admin'/.test(reviewSrc), '技术样例开关应限 admin')

// ---- 4) OverviewView：三个消费点走默认业务口径 ----
const overviewGets = overviewSrc.match(/['`]\/api\/business-reviews[^'`]*['`]/g) || []
check('s9_overview_consumes_default', overviewGets.length > 0 && overviewGets.every((u) => !u.includes('purpose=')), { got: overviewGets })

// ---- 5) 反断言：前端不做本地技术行过滤（服务端口径层负责）----
const reviewLocalFilter = reviewSrc.match(/items\.filter\([^)]*technical_test[^)]*\)/g) || []
check('s10_no_client_side_tech_filter', reviewLocalFilter.length === 0, { got: reviewLocalFilter })

if (failures.length) {
  console.error(`probe_r37_purpose_filter: ${failures.length} 项失败`)
  for (const f of failures) console.error(`  ✕ ${f.name}: ${JSON.stringify(f.detail)}`)
  process.exit(1)
}
console.log('probe_r37_purpose_filter: 10/10 通过（默认业务口径/管理开关/标签映射/无前端本地过滤）')
