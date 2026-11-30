// FEAT-20261031-58 / CASE-DRAFT（T1.3）：
// 逐行草稿按完整 case_id 隔离——两行的选择/理由互不串写；
// 同 15 字符前缀（显示为同一短 ID）的两行也不得共享草稿。
// 运行：cd frontend && node --test "src/views/__tests__/case-draft.test.mjs"
import test from 'node:test'
import assert from 'node:assert/strict'
import { mountSetup } from './harness.mjs'

const VIEW = new URL('../EvaluationView.vue', import.meta.url)
const { probe } = mountSetup(VIEW, { expose: ['draftFor', 'confirmDrafts'] })

const A = { case_id: 'case-2026-10-31-alpha-liquidity' }
const B = { case_id: 'case-2026-10-31-beta-liquidity' }

test('默认草稿为 approved + 空理由，不预填通过理由', () => {
  const d = probe.draftFor(A)
  assert.equal(d.decision, 'approved')
  assert.equal(d.reason, '')
})

test('同一行重复取草稿返回同一对象（输入不丢）', () => {
  const d1 = probe.draftFor(A)
  d1.reason = '事实与快照一致'
  const d2 = probe.draftFor(A)
  assert.equal(d1, d2)
  assert.equal(d2.reason, '事实与快照一致')
})

test('两行草稿互不串写：改 A 的 decision/reason 不影响 B', () => {
  const a = probe.draftFor(A)
  a.decision = 'rejected'
  a.reason = '必须做项未覆盖'
  const b = probe.draftFor(B)
  assert.equal(b.decision, 'approved')
  assert.equal(b.reason, '')
  assert.notEqual(a, b)
})

test('同 15 字符前缀的两行长 ID：短 ID 相同但草稿必须隔离', () => {
  assert.equal(A.case_id.slice(0, 15), B.case_id.slice(0, 15))
  probe.draftFor(A).decision = 'second_review'
  assert.equal(probe.draftFor(B).decision, 'approved')
  assert.equal(Object.keys(probe.confirmDrafts).includes(A.case_id), true)
  assert.equal(Object.keys(probe.confirmDrafts).includes(B.case_id), true)
})

test('三枚举原值都能存入草稿（提交合同依赖原值，不做中文化替换）', () => {
  for (const decision of ['approved', 'rejected', 'second_review']) {
    probe.draftFor(B).decision = decision
    assert.equal(probe.draftFor(B).decision, decision)
  }
})

test('提交成功后删除该行草稿：重新取回默认值，其他行不受影响', () => {
  probe.draftFor(A).reason = '已提交'
  probe.draftFor(B).reason = '未提交'
  delete probe.confirmDrafts[A.case_id]
  // 跨 vm realm 的对象原型不同，逐字段比较而非 deepStrictEqual
  assert.equal(probe.draftFor(A).decision, 'approved')
  assert.equal(probe.draftFor(A).reason, '')
  assert.equal(probe.draftFor(B).reason, '未提交')
})
