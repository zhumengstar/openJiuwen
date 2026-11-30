// FEAT-20261025-37（R26 §4.2）前端探针：ReviewView 补证 UI 贯通——
// 离线驱动实际源码中的 authorityStatus/canRebind/rebindAuthority（评审 §5.1
// 复现方式同源：缺证旧材料在页面上必须有可解释的补证路径）：
//   1) 缺证 pending SAA → 状态 key=missing（"权威约束未绑定"文案）；
//   2) 已绑定（server_constraints.source=authoritative_snapshot）→ bound + 快照时点；
//   3) frozen 且缺证 → legacy_frozen（只读解释，无补证按钮）；
//   4) 估值材料 → null（不涉及约束身份）；
//   5) rebindAuthority：POST rebind-authority 成功后读回同一 review_id、
//      显示快照时点+来源、并 reload 列表；
//   6) 422/409 失败：显示服务端原因，不静默；
//   7) 模板断言：frozen 卡无补证按钮（authorityStatus.key==='missing' 才出按钮）、
//      "重新分析并送审"导航入口存在。
// 运行：cd frontend && node scripts/probe_r37_rebind_ui.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const reviewSrc = fs.readFileSync(new URL('../src/views/ReviewView.vue', import.meta.url), 'utf8')
const setup = reviewSrc.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

const calls = []
let mockResp = null
let mockErr = null
const context = {
  ref: (v) => ({ value: v }),
  reactive: (o) => o,
  computed: (fn) => ({ get value() { return fn() } }),
  watch: () => {},
  onMounted: () => {},
  URLSearchParams,
  api: {
    get: (path) => { calls.push(['GET', path]); return Promise.resolve({ items: [] }) },
    post: (path, body) => {
      calls.push(['POST', path, body])
      if (mockErr) return Promise.reject(mockErr)
      return Promise.resolve(mockResp)
    },
  },
  StateBox: {},
  useWorkspaceStore: () => ({ currentId: null }),
  useAuthStore: () => ({ can: () => true }),
  window: {},
}
vm.runInNewContext(
  setup + ';var __msg = actionMsg; var __err = actionError;' +
    '\n;globalThis.probe={authorityStatus,canRebind,rebindAuthority,load,actionMsg:__msg,actionError:__err,openForms,filter};',
  context,
)
const p = context.probe

// ---- 1) 缺证 pending SAA → missing ----
const rMissing = {
  id: 'brv-x1', source_type: 'saa', state: 'pending',
  material: { outputs: { candidate_1: { weights: { cash: 1 } } } }, // 无 server_constraints
}
const st1 = p.authorityStatus(rMissing)
check('s1_missing_key', st1?.key === 'missing', { got: st1 })
check('s1_missing_text', st1?.text.includes('权威约束未绑定'), { got: st1?.text })

// ---- 2) 已绑定 → bound + 快照时点 ----
const rBound = {
  id: 'brv-x2', source_type: 'saa', state: 'pending',
  material: { server_constraints: { source: 'authoritative_snapshot', snapshot_as_of: '2026-10-01T00:00:00+08:00' } },
}
const st2 = p.authorityStatus(rBound)
check('s2_bound_key', st2?.key === 'bound', { got: st2 })
check('s2_bound_snapshot', st2?.text.includes('2026-10-01'), { got: st2?.text })

// ---- 3) frozen 缺证 → legacy_frozen（只读解释） ----
const rFrozen = { ...rMissing, state: 'frozen' }
const st3 = p.authorityStatus(rFrozen)
check('s3_frozen_key', st3?.key === 'legacy_frozen', { got: st3 })
check('s3_frozen_readonly_text', st3?.text.includes('不改写'), { got: st3?.text })

// ---- 4) 估值材料 → null ----
check('s4_valuation_null', p.authorityStatus({ ...rMissing, source_type: 'valuation' }) === null)

// ---- 5) rebind 成功：POST + 读回同一 review_id + 快照时点/来源 + reload ----
calls.length = 0
mockErr = null
mockResp = {
  review: {
    id: 'brv-x1',
    material: { server_constraints: { source: 'authoritative_snapshot', snapshot_as_of: '2026-09-15T00:00:00+08:00' } },
  },
}
await p.rebindAuthority(rMissing)
const posts = calls.filter((c) => c[0] === 'POST')
check('s5_post_rebind_endpoint', posts.length === 1 && posts[0][1].includes('/api/business-reviews/brv-x1/rebind-authority'), { got: posts })
check('s5_same_review_id_readback', p.actionMsg.value.includes('brv-x1'), { got: p.actionMsg.value })
check('s5_snapshot_shown', p.actionMsg.value.includes('2026-09-15') && p.actionMsg.value.includes('authoritative_snapshot'), { got: p.actionMsg.value })
check('s5_reload_after_rebind', calls.some((c) => c[0] === 'GET' && c[1].includes('/api/business-reviews')), { got: calls.map((c) => c[0] + ' ' + c[1]) })
check('s5_no_error_on_success', !p.actionError.value, { got: p.actionError.value })

// ---- 6) 失败：422/409 显示服务端原因，不静默 ----
calls.length = 0
p.actionMsg.value = ''
p.actionError.value = ''
mockResp = null
mockErr = { status: 422, code: 'validation_error', message: '自报约束放宽，拒绝补证' }
await p.rebindAuthority(rMissing)
check('s6_422_shown', p.actionError.value.includes('自报约束放宽'), { got: p.actionError.value })
mockErr = { status: 409, code: 'conflict', message: '已冻结材料不可补证' }
p.actionError.value = ''
await p.rebindAuthority(rFrozen)
check('s6_409_shown', p.actionError.value.includes('已冻结材料不可补证'), { got: p.actionError.value })

// ---- 7) 模板断言：按钮守卫 + 重新分析入口 ----
check('s7_button_guard_missing_only', /authorityStatus\(r\)\?\.key === 'missing'/.test(reviewSrc) || /st\.key === 'missing'/.test(reviewSrc), '补证按钮应仅在 missing 状态出现')
check('s7_frozen_no_button', !/frozen.*按原截止补证|按原截止补证.*frozen/.test(reviewSrc.replace(/<!--[\s\S]*?-->/g, '')), 'frozen 卡不应有补证按钮文案')
check('s7_reanalyze_nav', /重新分析并送审/.test(reviewSrc), '应提供重新分析并送审导航入口')
check('s7_permission_gate', /canRebind/.test(reviewSrc), '补证按钮应挂权限守卫（canRebind）')

if (failures.length) {
  console.error(`probe_r37_rebind_ui: ${failures.length} 项失败`)
  for (const f of failures) console.error(`  ✕ ${f.name}: ${JSON.stringify(f.detail)}`)
  process.exit(1)
}
console.log('probe_r37_rebind_ui: 14/14 通过（缺证状态/绑定状态/frozen 只读/估值不涉及/成功读回/失败显错/按钮守卫）')
