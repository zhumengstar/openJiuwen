// FEAT-20261031-59（R48 §第4类）：评测成功提示中文化的可执行断言。
// 直接执行 EvaluationView.vue 的真实 <script setup>（去除 import 后 vm 求值），
// 断言提示纯函数的真实输出，而不是“源码里出现过某字符串”。
// 运行：cd frontend && node --test src/views/__tests__/
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'

const src = fs.readFileSync(new URL('../EvaluationView.vue', import.meta.url), 'utf8')
const setup = src.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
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
  setup + '\n;globalThis.probe={reviewSubmittedMsg,adjudicationSubmittedMsg,pairQualificationMsg,demoImportedMsg,zhLabel};',
  context,
)
const p = context.probe

test('评审提示：三个 decision 枚举均为中文，且保留流转信息', () => {
  assert.equal(p.reviewSubmittedMsg({ review: { decision: 'approved' } }), '评审已提交：正确（确认入库）')
  assert.equal(
    p.reviewSubmittedMsg({ review: { decision: 'second_review' }, case_transition: { to: 'expert_second_review' } }),
    '评审已提交：资料不足（转二次复核），案例流转 → 专家二次复核',
  )
  assert.equal(
    p.reviewSubmittedMsg({ review: { decision: 'rejected' }, case_transition: { to: 'rejected' } }),
    '评审已提交：拒绝（不合规），案例流转 → 已拒绝',
  )
})

test('评审提示：无流转时不追加流转尾巴，单次确认仍不暗示二次复核', () => {
  assert.equal(p.reviewSubmittedMsg({ review: { decision: 'approved' } }).includes('案例流转'), false)
})

test('裁决提示：五个判决值均为中文，并保留 @r 修订与裁决人', () => {
  const cases = {
    yes: '一致（确认）',
    no: '不一致（否定）',
    disputed: '有争议',
    arbitrated_yes: '仲裁确认',
    arbitrated_no: '仲裁否定',
  }
  for (const [decision, zh] of Object.entries(cases)) {
    const msg = p.adjudicationSubmittedMsg({
      adjudication: { decision, pair_revision: 3, adjudicator: 'expert-01' },
    })
    assert.equal(msg, `裁决已提交：${zh}@r3（expert-01）`, decision)
  }
})

test('Pair 资格提示：两种资格状态中文，并保留 pair_id 与修订号', () => {
  assert.equal(
    p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'qualified' } }),
    'Pair 资格已查询：p-1@r2 → 具备正式资格',
  )
  assert.equal(
    p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'not_established' } }),
    'Pair 资格已查询：p-1@r2 → 未建立',
  )
})

test('演示导入提示：状态中文，幂等分支不出现原始枚举', () => {
  assert.equal(
    p.demoImportedMsg({ imported: true, case_id: 'demo-1', truth_status: 'synthetic_pending_expert' }),
    '演示候选已导入：demo-1（合成待专家确认；由专家判断后流转，不预填通过）',
  )
  assert.equal(
    p.demoImportedMsg({ imported: false, case_id: 'demo-1' }),
    '演示候选已存在：demo-1（幂等，不重复导入）',
  )
})

test('未知枚举回退原值、缺失值占位 —，不允许提示变空', () => {
  assert.equal(p.zhLabel({ approved: '正确（确认入库）' }, 'weird_state'), 'weird_state')
  assert.equal(p.zhLabel({}, undefined), '—')
  assert.equal(p.reviewSubmittedMsg({ review: { decision: 'weird_state' } }), '评审已提交：weird_state')
  assert.equal(
    p.pairQualificationMsg({ pair_id: 'p-1', revision: 1, qualification: { status: 'weird_state' } }),
    'Pair 资格已查询：p-1@r1 → weird_state',
  )
})

// R49/FEAT59-UNKNOWN-ENUM-PROTOTYPE：对象原型属性名也是“未知枚举”，
// 映射只能查自有属性，不能命中 Object.prototype 上的 constructor/toString/__proto__。
const PROTO_KEYS = ['constructor', 'toString', '__proto__']

test('原型属性名属于未知枚举：不得命中映射，必须原样回退', () => {
  for (const key of PROTO_KEYS) {
    assert.equal(p.zhLabel({ approved: '正确（确认入库）' }, key), key, `zhLabel(${key})`)
  }
})

test('四个消息函数遇原型属性名：原样回退且保留 ID/修订号/裁决人', () => {
  assert.equal(
    p.reviewSubmittedMsg({ review: { decision: 'constructor' }, case_transition: { to: 'toString' } }),
    '评审已提交：constructor，案例流转 → toString',
  )
  assert.equal(
    p.adjudicationSubmittedMsg({
      adjudication: { decision: '__proto__', pair_revision: 3, adjudicator: 'expert-01' },
    }),
    '裁决已提交：__proto__@r3（expert-01）',
  )
  assert.equal(
    p.pairQualificationMsg({ pair_id: 'p-1', revision: 2, qualification: { status: 'constructor' } }),
    'Pair 资格已查询：p-1@r2 → constructor',
  )
  assert.equal(
    p.demoImportedMsg({ imported: true, case_id: 'demo-1', truth_status: 'toString' }),
    '演示候选已导入：demo-1（toString；由专家判断后流转，不预填通过）',
  )
})

test('缺失/空枚举统一占位 —：仍保留消息骨架与其余信息位', () => {
  assert.equal(p.zhLabel({ approved: 'x' }, null), '—')
  assert.equal(p.zhLabel({ approved: 'x' }, undefined), '—')
  assert.equal(p.zhLabel({ approved: 'x' }, ''), '—')
  assert.equal(p.reviewSubmittedMsg({}), '评审已提交：—')
  assert.equal(p.reviewSubmittedMsg({ review: { decision: '' } }), '评审已提交：—')
  assert.equal(
    p.adjudicationSubmittedMsg({ adjudication: { decision: null, pair_revision: 1, adjudicator: 'a' } }),
    '裁决已提交：—@r1（a）',
  )
  assert.equal(
    p.pairQualificationMsg({ pair_id: 'p-1', revision: 1, qualification: { status: null } }),
    'Pair 资格已查询：p-1@r1 → —',
  )
  assert.equal(
    p.demoImportedMsg({ imported: true, case_id: 'demo-1', truth_status: null }),
    '演示候选已导入：demo-1（—；由专家判断后流转，不预填通过）',
  )
})

test('四个调用点已改用提示函数，不再直拼技术枚举', () => {
  assert.equal(src.includes('actionMsg.value = reviewSubmittedMsg(r)'), true)
  assert.equal(src.includes('actionMsg.value = demoImportedMsg(r)'), true)
  assert.equal(src.includes('actionMsg.value = adjudicationSubmittedMsg(r)'), true)
  assert.equal(src.includes('actionMsg.value = pairQualificationMsg(r)'), true)
  assert.equal(src.includes('${r.review.decision}'), false)
  assert.equal(src.includes('${r.adjudication.decision}'), false)
  assert.equal(src.includes('${r.qualification.status}'), false)
  assert.equal(src.includes('${r.truth_status}'), false)
})
