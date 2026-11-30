// FEAT-20261031-58 / CASE-DETAIL（T1.4，辅助证据）：
// 中文映射与“中文旁技术枚举可查”的模板结构；唯一证据仍是 P3 的接口回读与 P4 的 SSR。
// 运行：cd frontend && node scripts/probe_r48_scenarios.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const evalSrc = fs.readFileSync(new URL('../src/views/EvaluationView.vue', import.meta.url), 'utf8')
const failures = []
const check = (name, cond, detail) => { if (!cond) failures.push({ name, detail }) }

const setup = evalSrc.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
const context = {
  ref: (value) => ({ value }),
  reactive: (o) => o,
  computed: (fn) => ({ get value() { return fn() } }),
  watch: () => {},
  onMounted: () => {},
  api: { get: () => Promise.resolve([]), post: () => Promise.resolve({}) },
  useAuthStore: () => ({ principal: { role: 'expert' }, can: () => true }),
  auth: { principal: { role: 'expert' }, can: () => true },
  StateBox: {},
  RouterLink: {},
}
vm.runInNewContext(
  setup + '\n;globalThis.probe={CASE_STATUS_ZH,DECISION_ZH,SUITE_BIZ_NAME,caseBizName,shortCaseId};',
  context,
)
const p = context.probe
const tpl = evalSrc.match(/<template>[\s\S]*<\/template>/)[0]
const ZH = /[\u4e00-\u9fa5]/

// ---- 1) 四个治理状态、三个裁决枚举均有中文，键仍为后端原值 ----
const statusKeys = Object.keys(p.CASE_STATUS_ZH).sort()
check('map_status_keys', JSON.stringify(statusKeys) === JSON.stringify(
  ['expert_confirmed', 'expert_second_review', 'rejected', 'synthetic_pending_expert']), { got: statusKeys })
check('map_status_all_zh', Object.values(p.CASE_STATUS_ZH).every((v) => ZH.test(v)), { got: p.CASE_STATUS_ZH })
const decisionKeys = Object.keys(p.DECISION_ZH).sort()
check('map_decision_keys', JSON.stringify(decisionKeys) === JSON.stringify(['approved', 'rejected', 'second_review']), { got: decisionKeys })
check('map_decision_all_zh', Object.values(p.DECISION_ZH).every((v) => ZH.test(v)), { got: p.DECISION_ZH })

// ---- 2) 业务名称：优先后端 biz_title（快照投影），旧数据回退套件映射 ----
check('biz_name_prefers_biz_title',
  p.caseBizName({ task: { biz_title: '客户甲回款延迟' }, suite: 'liquidity-alert' }) === '客户甲回款延迟', {})
check('biz_name_fallback_suite',
  p.caseBizName({ suite: 'alternative-valuation' }) === '另类资产估值', {})
check('biz_name_pending_suffix',
  p.caseBizName({ suite: 'liquidity-alert', truth_status: 'synthetic_pending_expert' }) === '现金流回款延迟反例（合成·待专家确认）', {})
check('biz_name_unknown_dash', p.caseBizName({}) === '—', {})

// ---- 3) 列表行：三枚举原值 + 中文文案并存；长 ID 视觉折叠但 title 完整 ----
const rowSelect = tpl.match(/<select v-model="draftFor\(c\)\.decision"[\s\S]*?<\/select>/)
check('tpl_row_select_exists', Boolean(rowSelect), {})
check('tpl_row_select_keeps_enums', Boolean(rowSelect
  && ['approved', 'rejected', 'second_review'].every((v) => rowSelect[0].includes(`value="${v}"`))), {})
check('tpl_row_select_zh_text', Boolean(rowSelect
  && ['approved', 'rejected', 'second_review'].every((v) => rowSelect[0].includes(`{{ DECISION_ZH.${v} }}`))), {})
check('tpl_row_shows_biz_name', tpl.includes('{{ caseBizName(c) }}'), {})
check('tpl_row_title_full_id', tpl.includes(':title="`完整 case_id：${c.case_id}`"'), {})

// ---- 4) 详情：完整 ID / 修订 / 当前状态 / 事实四块 ----
check('tpl_detail_full_id', tpl.includes('<b class="cb-title">{{ caseDetail.case_id }}</b>'), {})
check('tpl_detail_revision', tpl.includes('r{{ caseDetail.case_revision }}'), {})
check('tpl_detail_current_status', tpl.includes('CASE_STATUS_ZH[caseDetail.truth_status]'), {})
for (const label of ['任务（事实描述）', '信息截止：', '允许解域（可接受终态）', '必须做', '禁止', '处置边界（禁止/需人工确认）']) {
  check(`tpl_detail_block_${label}`, tpl.includes(label), {})
}
check('tpl_detail_materials', tpl.includes('data-testid="episode-materials"'), {})

// ---- 5) 原始快照折叠：口径分离提示 + 差异行，技术枚举仍可查 ----
const rawFold = tpl.match(/<details class="cb-raw">[\s\S]*?<\/details>/)
check('tpl_raw_fold_exists', Boolean(rawFold), {})
check('tpl_raw_fold_summary', Boolean(rawFold && rawFold[0].includes('冻结快照 r{{ caseDetail.case_revision }}')), {})
check('tpl_raw_caliber_note', Boolean(rawFold
  && rawFold[0].includes('不代表当前治理状态') && rawFold[0].includes('原始提交时状态')), {})
check('tpl_raw_diff_line', Boolean(rawFold
  && rawFold[0].includes('口径差异') && rawFold[0].includes('caseDetail.episode.truth_status !== caseDetail.truth_status')), {})
check('tpl_raw_json', Boolean(rawFold && rawFold[0].includes('JSON.stringify(caseDetail.episode')), {})

// ---- 6) 详情确认入口：中文旁保留技术枚举（approved/rejected/second_review） ----
const detailSelect = tpl.match(/<select v-model="draftFor\(caseDetail\)\.decision">[\s\S]*?<\/select>/)
check('tpl_detail_select_exists', Boolean(detailSelect), {})
check('tpl_detail_select_enum_suffix', Boolean(detailSelect
  && ['approved', 'rejected', 'second_review'].every((v) => detailSelect[0].includes(`（${v}）`))), {})

if (failures.length) {
  console.error('FAIL：' + JSON.stringify(failures, null, 2))
  process.exit(1)
}
console.log('PASS：FEAT-58 CASE-DETAIL 中文映射与模板结构断言通过（状态/裁决 4+3 枚举、业务名投影、完整 ID、口径分离、技术枚举可查）')
