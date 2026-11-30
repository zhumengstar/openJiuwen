// FEAT-20261031-58 / CASE-PAGE（T1.2）：
// >10 条分两页；按完整 ID 搜索不改变身份；过滤后页码归 1；选中仍保存全 ID。
// 运行：cd frontend && node --test "src/views/__tests__/case-page.test.mjs"
import test from 'node:test'
import assert from 'node:assert/strict'
import { mountSetup } from './harness.mjs'

const VIEW = new URL('../EvaluationView.vue', import.meta.url)

function makeCases(n = 12) {
  return Array.from({ length: n }, (_, i) => ({
    case_id: `case-2026-10-31-${String(i + 1).padStart(3, '0')}-long-identifier`,
    suite: 'liquidity-alert',
    truth_status: i < 10 ? 'synthetic_pending_expert' : 'expert_confirmed',
    task: { objective: `objective ${i + 1}` },
  }))
}

function fresh(cases = makeCases()) {
  const h = mountSetup(VIEW, {
    expose: ['cases', 'caseStatusFilter', 'caseSearch', 'casePage', 'CASE_PAGE_SIZE',
      'filteredCases', 'caseTotalPages', 'pagedCases', 'selectedCaseIds'],
  })
  h.probe.cases.value = cases
  return h
}

test('12 条分两页：首页 10 条、第二页 2 条，页数按过滤后条数计算', () => {
  const { probe } = fresh()
  assert.equal(probe.CASE_PAGE_SIZE, 10)
  assert.equal(probe.filteredCases.value.length, 12)
  assert.equal(probe.caseTotalPages.value, 2)
  assert.equal(probe.pagedCases.value.length, 10)
  probe.casePage.value = 2
  const second = probe.pagedCases.value
  assert.equal(second.length, 2)
  assert.equal(second[0].case_id, 'case-2026-10-31-011-long-identifier')
})

test('按完整 ID 搜索第二页的案例：仍能命中且身份是完整 ID', () => {
  const { probe } = fresh()
  const target = 'case-2026-10-31-011-long-identifier'
  probe.casePage.value = 2
  probe.caseSearch.value = target
  assert.equal(probe.filteredCases.value.length, 1)
  assert.equal(probe.filteredCases.value[0].case_id, target)
  assert.equal(probe.caseTotalPages.value, 1)
  assert.equal(probe.pagedCases.value.length, 1)
  assert.equal(probe.pagedCases.value[0].case_id, target)
})

test('业务事实（task.objective）与 suite 参与搜索，且大小写不敏感', () => {
  const { probe } = fresh()
  probe.caseSearch.value = 'OBJECTIVE 12'
  assert.deepEqual(probe.filteredCases.value.map((c) => c.case_id), ['case-2026-10-31-012-long-identifier'])
  probe.caseSearch.value = 'LIQUIDITY-ALERT'
  assert.equal(probe.filteredCases.value.length, 12)
})

test('状态过滤与搜索同时生效；过滤后条数下降，页数随之为 1', () => {
  const { probe } = fresh()
  probe.caseStatusFilter.value = 'expert_confirmed'
  assert.equal(probe.filteredCases.value.length, 2)
  assert.equal(probe.caseTotalPages.value, 1)
  probe.caseSearch.value = 'objective 11'
  assert.equal(probe.filteredCases.value.length, 1)
  assert.equal(probe.pagedCases.value.length, 1)
})

test('筛选/搜索变化时 watch 复位页码为 1（真实 Vue 响应式触发）', async () => {
  const h = fresh()
  assert.equal(h.watchCount, 1)
  h.probe.casePage.value = 2
  h.probe.caseSearch.value = 'objective 11'
  await h.nextTick()
  assert.equal(h.probe.casePage.value, 1)
  assert.equal(h.probe.pagedCases.value[0].case_id, 'case-2026-10-31-011-long-identifier')
  // 状态过滤同样会触发复位（不是只对搜索值碰巧生效）
  h.probe.casePage.value = 2
  h.probe.caseStatusFilter.value = 'expert_confirmed'
  await h.nextTick()
  assert.equal(h.probe.casePage.value, 1)
})

// R49/FEAT58-WATCH-SOURCE-DISCRIMINATION：受控副本把 watch 来源改成 [cases]，
// 搜索变化不应复位页码；只有 cases 真变化才复位。旧的手动 triggerWatch 无法区分这种错接。
test('辨错：watch 订阅错误来源的副本不得被搜索变化复位页码', async () => {
  let replaced = false
  const h = mountSetup(VIEW, {
    transformSetup: (s) => {
      const out = s.replace('watch([caseStatusFilter, caseSearch]', 'watch([cases]')
      replaced = out !== s
      return out
    },
    expose: ['cases', 'caseStatusFilter', 'caseSearch', 'casePage', 'pagedCases'],
  })
  assert.equal(replaced, true, '受控变异必须真实发生')
  h.probe.cases.value = makeCases()
  // 错误来源（cases）的变更本身会合法触发一次复位，先结算，避免其异步回调干扰断言
  await h.nextTick()
  h.probe.casePage.value = 2
  h.probe.caseSearch.value = 'objective 11'
  await h.nextTick()
  assert.equal(h.probe.casePage.value, 2, '错误订阅来源不应因搜索变化复位页码')
  // 证明该副本的 watch 仍然活着：只有它订阅的 cases 变化才复位
  h.probe.cases.value = makeCases(13)
  await h.nextTick()
  assert.equal(h.probe.casePage.value, 1)
})

test('页码超出范围时按最后一页切片，不产生空白页崩溃', () => {
  const { probe } = fresh()
  probe.casePage.value = 9
  assert.equal(probe.caseTotalPages.value, 2)
  assert.equal(probe.pagedCases.value.length, 2)
})

test('翻页与搜索不改变已选集合：仍保存完整 case_id', () => {
  const { probe } = fresh()
  const picked = ['case-2026-10-31-001-long-identifier', 'case-2026-10-31-011-long-identifier']
  probe.selectedCaseIds.value = [...picked]
  probe.casePage.value = 2
  probe.caseSearch.value = 'case-2026-10-31-011'
  probe.caseSearch.value = ''
  assert.deepEqual(probe.selectedCaseIds.value, picked)
})

test('空列表：页数为 1 且当前页为空，不抛错', () => {
  const { probe } = fresh([])
  assert.equal(probe.filteredCases.value.length, 0)
  assert.equal(probe.caseTotalPages.value, 1)
  assert.deepEqual(probe.pagedCases.value, [])
})
