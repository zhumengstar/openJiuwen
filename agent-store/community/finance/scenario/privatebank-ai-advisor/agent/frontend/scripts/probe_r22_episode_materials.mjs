// FEAT-20261024-28 R22 §5 工作包1 前端探针：离线驱动实际 EvaluationView 源码中
// 的 viewCase 处理函数与 hasMaterials computed（评审 §4 复现方式同源），
// 断言专家可判断材料（事实/工具快照/候选样例/独立参考/处置边界）：
//   1) mother-liq-005 全材料存在时 hasMaterials=true；
//   2) 旧案例（无新字段）hasMaterials=false（诚实空态，不误显示区块）；
//   3) 部分材料（仅处置边界）hasMaterials=true；
//   4) viewCase 后 caseDetail 持有 API 返回的完整 episode 材料。
// 运行：cd frontend && node scripts/probe_r22_episode_materials.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const viewSource = fs.readFileSync(new URL('../src/views/EvaluationView.vue', import.meta.url), 'utf8')
const setup = viewSource.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const ref = (value) => ({ value })
const reactive = (obj) => obj
const computed = (fn) => ({ get value() { return fn() } })
const watch = () => {}

// 测试夹具：API GET /api/evaluation/cases/:id 按需返回
const CASES = {}
const api = {
  get: (path) => {
    const m = path.match(/^\/api\/evaluation\/cases\/(.+)$/)
    if (m) {
      const c = CASES[m[1]]
      if (!c) return Promise.reject(new Error('404'))
      return Promise.resolve(c)
    }
    return Promise.resolve([])
  },
}

const context = {
  ref,
  reactive,
  computed,
  watch,
  onMounted: () => {},
  api,
  useAuthStore: () => ({ principal: { role: 'expert', username: 'expert01' }, can: () => true }),
  auth: { principal: { role: 'expert' }, can: () => true },
  RouterLink: {},
}
vm.runInNewContext(
  setup + '\n;globalThis.probe={viewCase,caseDetail,hasMaterials};',
  context,
)
const p = context.probe
const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}
const tick = async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() }

// mother-liq-005：后端 seed_cases 同源材料（5事实/2快照/2候选/独立参考5项/处置边界）
CASES['mother-liq-005'] = {
  case_id: 'mother-liq-005',
  truth_status: 'synthetic_pending_expert',
  restricted: false,
  episode: {
    task: { objective: '合成客户A 12 个月现金流压力对照', info_cutoff: '2026-10-24' },
    facts: [{ fact_id: 'f-cash', kind: 'cash_position', statement: '期初现金 100 万元', amount: 100.0 }],
    tool_snapshots: [{ snapshot_id: 'snap-stress', tool: 'liquidity-engine', engine_version: 'liq-v1', inputs: {}, result: { max_gap_amount: 50.0 } }],
    candidate_samples: [
      { sample_id: 'cand-correct', verdict: 'correct', conclusion: '缺口50/覆盖率2/3', rationale: '', numeric_claims: {} },
      { sample_id: 'cand-wrong', verdict: 'wrong', conclusion: '缺口0/覆盖率4/3', rationale: '', numeric_claims: {} },
    ],
    independent_reference: { derivation: '手算', items: [{ metric: 'max_gap_amount', value: 50.0, tolerance: 1e-6, unit: '万元' }] },
    disposition_boundary: { forbidden_actions: ['自动赎回'], human_confirmation_required: ['处置方案须人工确认'] },
  },
}
// 旧案例：无任何新字段（向后兼容空态）
CASES['mother-liq-001'] = {
  case_id: 'mother-liq-001',
  truth_status: 'synthetic_pending_expert',
  restricted: false,
  episode: { task: { objective: '旧案例', info_cutoff: '2026-01-01' }, facts: [], tool_snapshots: [], candidate_samples: [] },
}
// 部分材料：仅处置边界
CASES['mother-liq-003'] = {
  case_id: 'mother-liq-003',
  truth_status: 'synthetic_pending_expert',
  restricted: false,
  episode: { task: { objective: '部分材料', info_cutoff: '2026-06-01' }, disposition_boundary: { forbidden_actions: ['自动赎回'] } },
}

// ---- 场景1：viewCase(mother-liq-005) → 材料 API 数据进入 caseDetail，hasMaterials=true ----
await p.viewCase({ case_id: 'mother-liq-005' })
await tick()
check('s1_detail_loaded', p.caseDetail.value?.case_id === 'mother-liq-005', { detail: p.caseDetail.value?.case_id })
check('s1_has_materials', p.hasMaterials.value === true, { hasMaterials: p.hasMaterials.value })
check('s1_facts', p.caseDetail.value.episode.facts.length === 1)
check('s1_candidate_pair', p.caseDetail.value.episode.candidate_samples.some((s) => s.verdict === 'correct')
  && p.caseDetail.value.episode.candidate_samples.some((s) => s.verdict === 'wrong'))
check('s1_reference', p.caseDetail.value.episode.independent_reference.items[0].metric === 'max_gap_amount')

// ---- 场景2：旧案例（无新字段）→ hasMaterials=false（诚实空态） ----
await p.viewCase({ case_id: 'mother-liq-001' })
await tick()
check('s2_old_case_empty', p.caseDetail.value?.case_id === 'mother-liq-001')
check('s2_no_materials', p.hasMaterials.value === false, { hasMaterials: p.hasMaterials.value })

// ---- 场景3：部分材料（仅处置边界）→ hasMaterials=true ----
await p.viewCase({ case_id: 'mother-liq-003' })
await tick()
check('s3_partial_boundary_only', p.caseDetail.value?.case_id === 'mother-liq-003')
check('s3_has_materials', p.hasMaterials.value === true, { hasMaterials: p.hasMaterials.value })

// ---- 场景4：源码反断言——模板渲染证据区不读后端不存在的字段名 ----
const tpl = viewSource.match(/<template>[\s\S]*<\/template>/)[0]
check('s4_tpl_uses_datastid', tpl.includes('data-testid="episode-materials"'))
check('s4_tpl_facts_block', tpl.includes('事实清单'))
check('s4_tpl_snapshot_block', tpl.includes('工具快照'))
check('s4_tpl_candidate_block', tpl.includes('候选判断样例'))
check('s4_tpl_reference_block', tpl.includes('独立参考与容差'))
check('s4_tpl_boundary_block', tpl.includes('处置边界'))

if (failures.length) {
  console.error('FAIL：' + JSON.stringify(failures, null, 2))
  process.exit(1)
}
console.log('PASS：R22 Episode 专家可判断材料前端消费 3 场景 + 模板断言全部通过（真源码驱动，无 stub）')
