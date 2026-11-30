// FEAT-20261025-32（R25/UI-MISSING-METRICS）前端探针：离线驱动实际 ReviewView 源码
// 中的 saaSummary/adoptedMetricsSummary/fmtPctOrMissing 处理函数（评审 §5.1 复现
// 方式同源：缺失原始指标不再显示 NaN%），并驱动 OverviewView metricCards 卡名：
//   1) 缺失原始指标（expected_return/volatility 为 undefined/null）→ "未提供"；
//   2) 合法有限值 → 正常百分比格式（不回归）；
//   3) 已决策卡采用指标单列：metrics 存在 + metrics_status=recomputed → "采用指标（已复算）：收益 …%"；
//   4) metrics_status=not_recomputed → "未复算"文案（诚实展示，不冒充）；
//   5) 模板反断言：NaN 直转写法不再出现于 saaSummary/候选下拉；卡名"业务复核待办"。
// 运行：cd frontend && node scripts/probe_r32_ui_metrics.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const reviewSrc = fs.readFileSync(new URL('../src/views/ReviewView.vue', import.meta.url), 'utf8')
const setup = reviewSrc.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const ref = (value) => ({ value })
const reactive = (obj) => obj
const computed = (fn) => ({ get value() { return fn() } })
const watch = () => {}
const context = {
  ref, reactive, computed, watch,
  onMounted: () => {},
  api: { get: () => Promise.resolve({ items: [] }), post: () => Promise.resolve({}) },
  StateBox: {}, RouterLink: {},
  useWorkspaceStore: () => ({ currentId: null }),
  useAuthStore: () => ({ can: () => true }),
  window: {},
}
vm.runInNewContext(
  setup + '\n;globalThis.probe={fmtPctOrMissing,saaSummary,adoptedMetricsSummary};',
  context,
)
const p = context.probe
const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

// ---- 场景1：缺失原始指标 → "未提供"（评审反例：NaN% 不再现） ----
const rMissing = {
  source_type: 'saa',
  material: { outputs: { candidate_1: { weights: { cash: 1.0 }, expected_return: undefined, volatility: null } } },
  revision: null,
}
check('s1_missing_er', p.fmtPctOrMissing(undefined) === '未提供', { got: p.fmtPctOrMissing(undefined) })
check('s1_missing_null', p.fmtPctOrMissing(null) === '未提供', { got: p.fmtPctOrMissing(null) })
const s1 = p.saaSummary(rMissing)
check('s1_summary_no_nan', !s1.includes('NaN'), { got: s1 })
check('s1_summary_shows_missing', s1.includes('未提供'), { got: s1 })

// ---- 场景2：合法有限值 → 正常百分比（不回归） ----
const rNormal = {
  source_type: 'saa',
  material: { outputs: { candidate_1: { weights: { cash: 0.5, bond: 0.5 }, expected_return: 0.0612, volatility: 0.0834 } } },
  revision: null,
}
const s2 = p.saaSummary(rNormal)
check('s2_normal_fmt', s2.includes('6.12%') && s2.includes('8.34%'), { got: s2 })
check('s2_no_missing_word', !s2.includes('未提供'), { got: s2 })

// ---- 场景3：已决策卡采用指标单列（recomputed） ----
const rDecided = {
  source_type: 'saa',
  material: rNormal.material,
  revision: {
    selected_candidate_id: 'candidate_1',
    adopted_allocation: {
      metrics: { expected_return: 0.055, volatility: 0.09, cvar: 0.15 },
      metrics_status: 'recomputed',
    },
  },
}
const s3 = p.adoptedMetricsSummary(rDecided)
check('s3_shows_recomputed', s3.includes('已复算'), { got: s3 })
check('s3_metrics_values', s3.includes('5.50%') && s3.includes('9.00%') && s3.includes('15.00%'), { got: s3 })
check('s3_label', s3.startsWith('采用指标'), { got: s3 })

// ---- 场景4：not_recomputed → "未复算"（诚实展示，缺失指标"未提供"不冒充） ----
const rNotRe = {
  source_type: 'saa',
  material: rNormal.material,
  revision: {
    selected_candidate_id: 'candidate_1',
    adopted_allocation: {
      metrics: { expected_return: 0.05 },
      metrics_status: 'not_recomputed',
    },
  },
}
const s4 = p.adoptedMetricsSummary(rNotRe)
check('s4_shows_not_recomputed', s4.includes('未复算'), { got: s4 })
check('s4_missing_cvar', s4.includes('未提供'), { got: s4 })

// ---- 场景4b：估值材料/SaaS 无 adopted → 空串（不误挂采用指标行） ----
check('s4b_valuation_empty', p.adoptedMetricsSummary({ source_type: 'valuation', revision: { adopted_allocation: null } }) === '')

// ---- 场景5：模板反断言 ----
const tpl = reviewSrc.match(/<template>[\s\S]*<\/template>/)[0]
check('s5_tpl_no_nan_pattern', !/\(Number\(c\.expected_return\) \* 100\)/.test(tpl), '候选下拉仍存在 NaN 直转写法')
check('s5_tpl_adopted_line', tpl.includes('采用口径') || tpl.includes('采用指标'), '采用指标单列行缺失')

const overviewSrc = fs.readFileSync(new URL('../src/views/OverviewView.vue', import.meta.url), 'utf8')
check('s5_card_renamed', overviewSrc.includes("name: '业务复核待办'"), '总览卡名未改为 业务复核待办')
check('s5_card_old_gone', !overviewSrc.includes('估值复核待办'), '残留旧卡名 估值复核待办')

if (failures.length) {
  console.error('FAIL：' + JSON.stringify(failures, null, 2))
  process.exit(1)
}
console.log('PASS：R32 缺失指标诚实展示 + 采用指标单列 + 卡名更名 5 场景全部通过（真源码驱动，无 stub）')
