// FEAT-20261031-58 / CASE-ID（T1.1）：
// 长 case_id 视觉折叠，但身份（勾选值/title 提示/详情）必须仍是完整 ID。
// 两个同 15 字符前缀的 ID 允许显示成同一短 ID——正因如此，任何写操作不得用短 ID。
// 运行：cd frontend && node --test "src/views/__tests__/case-id.test.mjs"
import test from 'node:test'
import assert from 'node:assert/strict'
import { mountSetup, readTemplate } from './harness.mjs'

const VIEW = new URL('../EvaluationView.vue', import.meta.url)
const { probe } = mountSetup(VIEW, { expose: ['shortCaseId', 'filteredCases', 'pagedCases', 'caseTotalPages'] })
const tpl = readTemplate(VIEW)

test('空值折叠为占位符 —，不产生 undefined', () => {
  assert.equal(probe.shortCaseId(''), '—')
  assert.equal(probe.shortCaseId(null), '—')
  assert.equal(probe.shortCaseId(undefined), '—')
})

test('短 ID 原样返回；恰好 18 字符不折叠，19 字符折叠为 15 字符 + …', () => {
  const id18 = 'A'.repeat(18)
  assert.equal(probe.shortCaseId(id18), id18)
  const id19 = 'B'.repeat(19)
  assert.equal(probe.shortCaseId(id19), 'B'.repeat(15) + '…')
  assert.equal(probe.shortCaseId(id19).length, 16)
})

test('两个同 15 字符前缀、不同业务名的长 ID：短 ID 必然相同（可辨识性只能靠完整 ID）', () => {
  const prefix = 'case-2026-10-31-'
  const a = `${prefix}alpha-liquidity`
  const b = `${prefix}beta-liquidity`
  assert.equal(probe.shortCaseId(a), probe.shortCaseId(b))
  assert.notEqual(a, b)
})

test('模板：勾选值、行 key、title 提示、详情标题均使用完整 case_id', () => {
  assert.match(tpl, /:key="c\.case_id"/)
  assert.match(tpl, /<input type="checkbox" :value="c\.case_id" v-model="selectedCaseIds"/)
  assert.match(tpl, /:title="`完整 case_id：\$\{c\.case_id\}`"/)
  assert.equal(/\{\{\s*caseDetail\.case_id\s*\}\}/.test(tpl), true)
  assert.equal(tpl.includes('shortCaseId(c.case_id)'), true)
})
