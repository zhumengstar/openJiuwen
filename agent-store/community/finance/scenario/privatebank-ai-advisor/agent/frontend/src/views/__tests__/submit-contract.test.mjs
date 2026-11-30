// FEAT-20261031-58 / CASE-CN + CASE-DRAFT（T2.1/T2.3）：
// 捕获逐行提交的真实 POST body：pool/case_id/decision/blinded/reason 均不得被中文化或截断。
// 运行：cd frontend && node --test "src/views/__tests__/submit-contract.test.mjs"
import test from 'node:test'
import assert from 'node:assert/strict'
import { mountSetup } from './harness.mjs'

const VIEW = new URL('../EvaluationView.vue', import.meta.url)

async function waitFor(cond, label) {
  const start = Date.now()
  while (!cond()) {
    if (Date.now() - start > 1000) throw new Error(`等待超时：${label}`)
    await new Promise((r) => setTimeout(r, 5))
  }
}

function fresh(postImpl) {
  return mountSetup(VIEW, {
    expose: ['draftFor', 'confirmDrafts', 'submitConfirm', 'selectedCaseIds', 'fillRunFromSelection',
      'runCaseIds', 'actionMsg', 'actionErr', 'cases'],
    post: postImpl || ((url, body) => Promise.resolve({ review: { decision: body.decision }, case_transition: null })),
  })
}

const LONG_A = 'case-2026-10-31-alpha-liquidity'
const LONG_B = 'case-2026-10-31-beta-liquidity'

test('提交合同：pool/case_id/decision/blinded/reason 五字段原样，blinded 恒为 true', async () => {
  const h = fresh()
  h.probe.draftFor({ case_id: LONG_A }).reason = '事实与冻结快照一致'
  h.probe.submitConfirm({ case_id: LONG_A })
  await waitFor(() => h.apiCalls.post.length === 1, 'POST 发出')

  const call = h.apiCalls.post[0]
  assert.equal(call.url, '/api/evaluation/expert-reviews')
  assert.equal(call.body.pool, 'definition_pool')
  assert.equal(call.body.case_id, LONG_A)
  assert.equal(call.body.decision, 'approved')
  assert.equal(call.body.blinded, true)
  assert.equal(call.body.reason, '事实与冻结快照一致')
})

test('三枚举分别提交原值，不做中文化替换；理由逐行保留', async () => {
  const cases = [
    ['approved', '正确性依据充分'],
    ['rejected', '必须做项未覆盖'],
    ['second_review', '缺少独立参考'],
  ]
  for (const [decision, reason] of cases) {
    const h = fresh()
    const d = h.probe.draftFor({ case_id: LONG_A })
    d.decision = decision
    d.reason = reason
    h.probe.submitConfirm({ case_id: LONG_A })
    await waitFor(() => h.apiCalls.post.length === 1, `${decision} POST 发出`)
    assert.equal(h.apiCalls.post[0].body.decision, decision)
    assert.equal(h.apiCalls.post[0].body.reason, reason)
  }
})

test('理由为空时按后端约定回退“定义池<枚举原值>”，不发送中文结论', async () => {
  const h = fresh()
  h.probe.draftFor({ case_id: LONG_A }).decision = 'rejected'
  h.probe.submitConfirm({ case_id: LONG_A })
  await waitFor(() => h.apiCalls.post.length === 1, 'POST 发出')
  assert.equal(h.apiCalls.post[0].body.reason, '定义池rejected')
})

test('同 15 字符前缀的两行长 ID：提交 body 中的 case_id 仍是各自的完整 ID', async () => {
  const h = fresh()
  h.probe.draftFor({ case_id: LONG_A }).reason = 'A 理由'
  h.probe.draftFor({ case_id: LONG_B }).reason = 'B 理由'
  h.probe.submitConfirm({ case_id: LONG_A })
  h.probe.submitConfirm({ case_id: LONG_B })
  await waitFor(() => h.apiCalls.post.length === 2, '两次 POST 发出')
  assert.deepEqual(h.apiCalls.post.map((c) => c.body.case_id), [LONG_A, LONG_B])
  assert.deepEqual(h.apiCalls.post.map((c) => c.body.reason), ['A 理由', 'B 理由'])
})

test('提交成功后提示使用中文结论，但不改变已发送的枚举值', async () => {
  const h = fresh((url, body) => Promise.resolve({
    review: { decision: body.decision },
    case_transition: { to: 'expert_second_review' },
  }))
  h.probe.draftFor({ case_id: LONG_A }).decision = 'second_review'
  h.probe.submitConfirm({ case_id: LONG_A })
  await waitFor(() => h.probe.actionMsg.value !== '', '提示写入')
  assert.equal(h.apiCalls.post[0].body.decision, 'second_review')
  assert.equal(h.probe.actionMsg.value, '评审已提交：资料不足（转二次复核），案例流转 → 专家二次复核')
})

test('选中集合→Run 表单：完整 case_id 逗号连接，不出现折叠短 ID', async () => {
  const h = fresh()
  h.probe.selectedCaseIds.value = [LONG_A, LONG_B]
  h.probe.fillRunFromSelection()
  assert.equal(h.probe.runCaseIds.value, `${LONG_A},${LONG_B}`)
  assert.equal(h.probe.runCaseIds.value.includes('…'), false)
  assert.equal(h.probe.runCaseIds.value.split(',').length, 2)
})

test('提交失败不吞错：错误进入 actionErr，且不写入成功提示', async () => {
  const h = fresh(() => Promise.reject(new Error('403 权限不足')))
  h.probe.submitConfirm({ case_id: LONG_A })
  await waitFor(() => h.probe.actionErr.value !== '', '错误写入')
  assert.equal(h.probe.actionErr.value, '403 权限不足')
  assert.equal(h.probe.actionMsg.value, '')
})
