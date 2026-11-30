// FEAT-20261031-59（R48 §第4类中文成功提示优化）前端源码驱动探针。
// 离线读取并执行 EvaluationView 真实 <script setup>，断言成功提示已中文化：
//   1) 评审提交提示：decision 中文、案例流转中文，未知枚举回退原值；
//   2) 裁决提交提示：五个判决值中文，保留 @r 修订号与裁决人；
//   3) Pair 资格提示：两种资格状态中文，保留 pair_id 与修订号；
//   4) 演示导入提示：truth_status 中文，幂等分支文案不变；
//   5) 四条调用点不再直拼技术枚举。
// 运行：cd frontend && node scripts/probe_r48_decision_msg.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const read = (p) => fs.readFileSync(new URL(p, import.meta.url), 'utf8')
const evalSrc = read('../src/views/EvaluationView.vue')

const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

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
  setup + '\n;globalThis.probe={CASE_STATUS_ZH,DECISION_ZH,ADJUDICATION_ZH,PAIR_QUAL_STATUS_ZH,zhLabel,reviewSubmittedMsg,adjudicationSubmittedMsg,pairQualificationMsg,demoImportedMsg};',
  context,
)
const p = context.probe

// ---- 1) 评审提交提示 ----
check('msg_review_approved', p.reviewSubmittedMsg({ review: { decision: 'approved' } }) === '评审已提交：正确（确认入库）', {
  got: p.reviewSubmittedMsg({ review: { decision: 'approved' } }),
})
check(
  'msg_review_second_review',
  p.reviewSubmittedMsg({ review: { decision: 'second_review' }, case_transition: { to: 'expert_second_review' } })
    === '评审已提交：资料不足（转二次复核），案例流转 → 专家二次复核',
  {},
)
check(
  'msg_review_rejected',
  p.reviewSubmittedMsg({ review: { decision: 'rejected' }, case_transition: { to: 'rejected' } })
    === '评审已提交：拒绝（不合规），案例流转 → 已拒绝',
  {},
)
check('msg_review_no_transition_tail', !p.reviewSubmittedMsg({ review: { decision: 'approved' } }).includes('案例流转'), {})

// ---- 2) 裁决提交提示（五个判决值） ----
const adjudications = { yes: '一致（确认）', no: '不一致（否定）', disputed: '有争议', arbitrated_yes: '仲裁确认', arbitrated_no: '仲裁否定' }
for (const [decision, zh] of Object.entries(adjudications)) {
  const msg = p.adjudicationSubmittedMsg({ adjudication: { decision, pair_revision: 3, adjudicator: 'expert-01' } })
  check(`msg_adjudication_${decision}`, msg === `裁决已提交：${zh}@r3（expert-01）`, { got: msg })
}

// ---- 3) Pair 资格提示 ----
check(
  'msg_qualification_qualified',
  p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'qualified' } })
    === 'Pair 资格已查询：p-1@r2 → 具备正式资格',
  {},
)
check(
  'msg_qualification_not_established',
  p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'not_established' } })
    === 'Pair 资格已查询：p-1@r2 → 未建立',
  {},
)

// ---- 4) 演示导入提示 ----
check(
  'msg_demo_imported',
  p.demoImportedMsg({ imported: true, case_id: 'demo-1', truth_status: 'synthetic_pending_expert' })
    === '演示候选已导入：demo-1（合成待专家确认；由专家判断后流转，不预填通过）',
  {},
)
check(
  'msg_demo_idempotent',
  p.demoImportedMsg({ imported: false, case_id: 'demo-1' }) === '演示候选已存在：demo-1（幂等，不重复导入）',
  {},
)

// ---- 未知/缺失枚举不产生空提示 ----
check('msg_unknown_enum_passthrough', p.reviewSubmittedMsg({ review: { decision: 'weird_state' } }) === '评审已提交：weird_state', {})
check('msg_missing_value_dash', p.zhLabel({}, undefined) === '—', {})

// ---- R49/FEAT59-UNKNOWN-ENUM-PROTOTYPE：原型属性名也必须原样回退 ----
// 映射只能查自有属性，不能命中 Object.prototype 的 constructor/toString/__proto__。
for (const key of ['constructor', 'toString', '__proto__']) {
  check(`msg_proto_zhlabel_${key}`, p.zhLabel({ approved: '正确（确认入库）' }, key) === key, {
    got: String(p.zhLabel({ approved: '正确（确认入库）' }, key)),
  })
}
check(
  'msg_proto_review',
  p.reviewSubmittedMsg({ review: { decision: 'constructor' }, case_transition: { to: 'toString' } })
    === '评审已提交：constructor，案例流转 → toString',
  {},
)
check(
  'msg_proto_adjudication',
  p.adjudicationSubmittedMsg({ adjudication: { decision: '__proto__', pair_revision: 3, adjudicator: 'expert-01' } })
    === '裁决已提交：__proto__@r3（expert-01）',
  {},
)
check(
  'msg_proto_qualification',
  p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'constructor' } })
    === 'Pair 资格已查询：p-1@r2 → constructor',
  {},
)
check(
  'msg_proto_demo',
  p.demoImportedMsg({ imported: true, case_id: 'demo-1', truth_status: 'toString' })
    === '演示候选已导入：demo-1（toString；由专家判断后流转，不预填通过）',
  {},
)
check('msg_null_value_dash', p.zhLabel({}, null) === '—' && p.zhLabel({}, '') === '—', {})

// ---- 说明：技术真值仍在详情/下拉/折叠快照可查，本次不改下拉选项 ----
const evalTpl = evalSrc.match(/<template>[\s\S]*<\/template>/)[0]
const adjSelect = evalTpl.match(/<select v-model="adjudicateDecision">[\s\S]*?<\/select>/)
check('tpl_adjudication_select_exists', Boolean(adjSelect), {})
check('tpl_adjudication_select_values_unchanged', Boolean(adjSelect
  && ['yes', 'no', 'disputed', 'arbitrated_yes', 'arbitrated_no']
    .every((v) => adjSelect[0].includes(`value="${v}"`))), { got: adjSelect && adjSelect[0] })
const rowSelect = evalTpl.match(/<select v-model="draftFor\(c\)\.decision"[\s\S]*?<\/select>/)
check('tpl_row_select_still_zh', Boolean(rowSelect && !rowSelect[0].includes('>approved<')), {})

// ---- 5) 调用点已用提示函数，且不再直拼枚举 ----
check('call_site_review', evalSrc.includes('actionMsg.value = reviewSubmittedMsg(r)'), {})
check('call_site_demo', evalSrc.includes('actionMsg.value = demoImportedMsg(r)'), {})
check('call_site_adjudication', evalSrc.includes('actionMsg.value = adjudicationSubmittedMsg(r)'), {})
check('call_site_qualification', evalSrc.includes('actionMsg.value = pairQualificationMsg(r)'), {})
check('no_raw_review_decision_concat', !evalSrc.includes('${r.review.decision}'), {})
check('no_raw_adjudication_decision_concat', !evalSrc.includes('${r.adjudication.decision}'), {})
check('no_raw_qualification_status_concat', !evalSrc.includes('${r.qualification.status}'), {})
check('no_raw_truth_status_concat', !evalSrc.includes('${r.truth_status}'), {})

if (failures.length) {
  console.error('FAIL：' + JSON.stringify(failures, null, 2))
  process.exit(1)
}
console.log('PASS：FEAT-59 评测成功提示中文化断言全部通过（评审 / 演示导入 / 裁决 / Pair 资格；未知枚举回退原值）')
