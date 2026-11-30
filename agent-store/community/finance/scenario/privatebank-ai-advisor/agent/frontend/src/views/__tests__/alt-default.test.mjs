// FEAT-20261031-58 / ALT-DEFAULT（T2.2）：
// 默认参数不得漂移：可比 10×100、DCF 三期 120、折现 0.12；
// 请求结构固定为 POST /api/analysis/valuation（计划文本写的 /api/alternatives/run 为历史名，
// 已在 plan-and-task.md 记录偏差，本用例以真实端点为断言依据）。
// 运行：cd frontend && node --test "src/views/__tests__/alt-default.test.mjs"
import test from 'node:test'
import assert from 'node:assert/strict'
import { mountSetup } from './harness.mjs'

const VIEW = new URL('../AlternativesView.vue', import.meta.url)

function fresh(postImpl) {
  return mountSetup(VIEW, {
    expose: ['form', 'run', 'state', 'result', 'resultInputs', 'resultEpoch', 'stale', 'errorText'],
    post: postImpl || (() => Promise.resolve({
      result: { weighted_central: 1234.5, methods: [{ method: 'comparables', applicable: true, value: 1000 }] },
    })),
  })
}

const json = (v) => JSON.parse(JSON.stringify(v))

test('默认参数：可比 10×100、DCF 三期 120、折现 0.12、账面 1000', () => {
  const { probe } = fresh()
  const f = probe.form
  assert.equal(f.asset_id, 'PE-1')
  assert.equal(f.book_value, 1000)
  assert.equal(f.discount_rate, 0.12)
  assert.equal(f.quality.max_nav_age_days, 90)
  assert.equal(f.quality.has_market_price, false)
  assert.equal(f.quality.nav_date, '')
  assert.deepEqual(json(f.comps), [{ asset_id: 'C1', multiple: 10, metric_value: 100 }])
  assert.deepEqual(json(f.dcf_cashflows), [
    { period: 1, amount: 120 },
    { period: 2, amount: 120 },
    { period: 3, amount: 120 },
  ])
  assert.equal(f.exit_multiple, null)
  assert.equal(f.exit_metric_value, null)
  assert.equal(f.terminal_growth, null)
  assert.equal(f.secondary_discount, null)
})

test('run() 提交到 /api/analysis/valuation，body 与默认输入一致（nav_date 空串转 null）', async () => {
  const h = fresh()
  await h.probe.run()
  assert.equal(h.apiCalls.post.length, 1)
  const { url, body } = h.apiCalls.post[0]
  assert.equal(url, '/api/analysis/valuation')

  assert.equal(body.asset_id, 'PE-1')
  assert.equal(body.book_value, 1000)
  assert.equal(body.discount_rate, 0.12)
  assert.equal(body.quality.as_of_date, '2026-10-31')
  assert.equal(body.quality.nav_date, null)
  assert.deepEqual(json(body.comps), [{ asset_id: 'C1', multiple: 10, metric_value: 100 }])
  assert.deepEqual(json(body.dcf_cashflows), [
    { period: 1, amount: 120 },
    { period: 2, amount: 120 },
    { period: 3, amount: 120 },
  ])
  assert.equal(body.exit_multiple, null)
  assert.equal(body.terminal_growth, null)
})

test('结果与输入快照绑定：成功后可读 result，再改表单不污染 resultInputs', async () => {
  const h = fresh()
  await h.probe.run()
  assert.equal(h.probe.state.value, 'ok')
  assert.equal(h.probe.result.value.weighted_central, 1234.5)
  assert.deepEqual(json(h.probe.resultInputs.value.comps), [{ asset_id: 'C1', multiple: 10, metric_value: 100 }])

  h.probe.form.comps[0].multiple = 99
  h.probe.form.dcf_cashflows.push({ period: 4, amount: 120 })
  assert.deepEqual(json(h.probe.resultInputs.value.comps), [{ asset_id: 'C1', multiple: 10, metric_value: 100 }])
  assert.equal(h.probe.resultInputs.value.dcf_cashflows.length, 3)
})

test('结果过期：跑完后未改参数不算过期；ws.bumpEpoch() 后立即过期', async () => {
  const h = fresh()
  await h.probe.run()
  assert.equal(h.probe.resultEpoch.value, 0)
  assert.equal(h.probe.stale.value, false)
  h.ws.bumpEpoch()
  assert.equal(h.probe.stale.value, true)
})

test('接口失败：state=error 并保留错误文本，不产生假结果', async () => {
  const h = fresh(() => Promise.reject(Object.assign(new Error('输入非法'), { code: 'validation_error', status: 422 })))
  await h.probe.run()
  assert.equal(h.probe.state.value, 'error')
  assert.equal(h.probe.result.value, null)
  assert.equal(h.probe.errorText.value, 'validation_error: 输入非法')
})
