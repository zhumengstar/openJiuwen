// FEAT-20261031-57（R47 §页面建议1—3）前端源码驱动探针。
// 离线读取并执行实际 SFC 源码（非截图主观判断）：
//   1) AlternativesView 方法参数折叠区突出“用户输入 · 未核验”，来源截止绑定 ws.cutoff，
//      且默认参数值未被改动；
//   2) EvaluationView 案例清单行内确认下拉显示中文业务含义，技术枚举仍在工作台详情保留；
//   3) 案例清单业务名称列前置，取消独立大号 case_id 列，改为短 ID（完整值在 title/详情）；
//      原始 payload 仍折叠在 details 中。
// 运行：cd frontend && node scripts/probe_r47_experience.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const read = (p) => fs.readFileSync(new URL(p, import.meta.url), 'utf8')
const altSrc = read('../src/views/AlternativesView.vue')
const evalSrc = read('../src/views/EvaluationView.vue')

const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

// ---- 1) AlternativesView：参数来源标注 ----
const altTpl = altSrc.match(/<template>[\s\S]*<\/template>/)[0]
check('alt_summary_badge', altTpl.includes('用户输入 · 未核验'), {})
check('alt_source_note_testid', altTpl.includes('data-testid="param-source-note"'), {})
check('alt_note_unverified', altTpl.includes('用户声明输入，未经系统核验'), {})
check('alt_note_cutoff_binding', /来源截止\s*\{\{\s*\(ws\.cutoff \|\| ''\)\.slice\(0, 10\)/.test(altTpl), {})
check('alt_note_no_hardcoded_date', !/来源截止\s*2026-/.test(altTpl), {})
// 默认参数值不得因体验优化而变化
check('alt_default_book_value', altSrc.includes('book_value: 1000'), {})
check('alt_default_comps', altSrc.includes("comps: [{ asset_id: 'C1', multiple: 10.0, metric_value: 100.0 }]"), {})
check('alt_default_dcf', altSrc.includes('{ period: 1, amount: 120 }') && altSrc.includes('{ period: 3, amount: 120 }'), {})
check('alt_default_discount_rate', altSrc.includes('discount_rate: 0.12'), {})

// ---- 2/3) EvaluationView：执行真实 setup 中的辅助函数 ----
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
vm.runInNewContext(setup + '\n;globalThis.probe={shortCaseId,DECISION_ZH};', context)
const p = context.probe

check('eval_short_id_unchanged_when_short', p.shortCaseId('mother-liq-005') === 'mother-liq-005', { got: p.shortCaseId('mother-liq-005') })
const longId = 'mother-liq-005-variant-0001'
const short = p.shortCaseId(longId)
check('eval_short_id_folds_long', short.endsWith('…') && short.length === 16, { got: short })
check('eval_short_id_keeps_prefix', short === longId.slice(0, 15) + '…', { got: short })
check('eval_short_id_empty', p.shortCaseId('') === '—', {})
check('eval_decision_zh_approved', p.DECISION_ZH.approved === '正确（确认入库）', { got: p.DECISION_ZH.approved })
check('eval_decision_zh_rejected', p.DECISION_ZH.rejected === '拒绝（不合规）', {})
check('eval_decision_zh_second', p.DECISION_ZH.second_review === '资料不足（转二次复核）', {})

const evalTpl = evalSrc.match(/<template>[\s\S]*<\/template>/)[0]
// 业务名称前置、取消独立 Case 列
check('eval_no_case_header', !evalTpl.includes('<th>Case</th>'), {})
check('eval_biz_header_before_objective', evalTpl.indexOf('<th>业务名称</th>') > 0
  && evalTpl.indexOf('<th>业务名称</th>') < evalTpl.indexOf('<th>事实描述</th>'), {})
check('eval_biz_cell_uses_short_id', evalTpl.includes('shortCaseId(c.case_id)'), {})
check('eval_biz_cell_full_id_title', evalTpl.includes('：${c.case_id}'), {})
check('eval_checkbox_value_unchanged', evalTpl.includes(':value="c.case_id" v-model="selectedCaseIds"'), {})
// 行内下拉中文为主，技术枚举仍在工作台详情保留
const rowSelect = evalTpl.match(/<select v-model="draftFor\(c\)\.decision"[\s\S]*?<\/select>/)
check('eval_row_select_exists', Boolean(rowSelect), {})
check('eval_row_select_uses_zh', Boolean(rowSelect && rowSelect[0].includes('{{ DECISION_ZH.approved }}')), { got: rowSelect && rowSelect[0] })
check('eval_row_select_no_raw_enum_label', Boolean(rowSelect && !rowSelect[0].includes('>approved<') && !rowSelect[0].includes('>rejected<')), { got: rowSelect && rowSelect[0] })
check('eval_workbench_keeps_tech_value', evalTpl.includes('{{ DECISION_ZH.approved }}（approved）'), {})
// 原始 payload / 详细哈希仍折叠
check('eval_raw_payload_folded', evalTpl.includes('<details class="cb-raw">') && evalTpl.includes('JSON.stringify(caseDetail.episode'), {})

if (failures.length) {
  console.error('FAIL：' + JSON.stringify(failures, null, 2))
  process.exit(1)
}
console.log('PASS：FEAT-57 R47 三项页面体验优化源码驱动断言全部通过（估值来源标注 / 评测中文操作 / 案例列表业务名称优先）')
