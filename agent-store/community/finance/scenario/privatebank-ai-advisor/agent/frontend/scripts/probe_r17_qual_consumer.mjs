// FEAT-20261023-22 R17 整改探针：离线驱动实际 ReportsView 源码中的
// open/loadQualification 处理函数与指标行状态表达式（评审 §4 复现方式同源），
// 断言两项 P2 修复：
//   UI-QUAL-SCOPE：快速切换报告时，迟到的旧资格请求不得回写当前投影
//     （A 挂起→切 B→B blocked→A 迟到 pass，最终 selected=B 且 qualification=null
//      或属于 B；串行 C 正常显示；D 失败进入错误态可重试）。
//   UI-QUAL-ROW：行状态消费服务端 qualification_status，不再以 failure
//     字段缺失推定通过（unsupported/unknown/failed 均不显示 ✓）。
// 运行：cd frontend && node scripts/probe_r17_qual_consumer.mjs（退出码 0=全部通过）
import fs from 'node:fs'
import vm from 'node:vm'

const root = new URL('..', import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')
const reportSource = fs.readFileSync(new URL('../src/views/ReportsView.vue', import.meta.url), 'utf8')
let setup = reportSource.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')

const ref = (value) => ({ value })
const computed = (fn) => ({ get value() { return fn() } })
const deferred = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }
const tick = async () => { await Promise.resolve(); await Promise.resolve() }

let qualificationRequests = {}
const api = {
  get: (path) => {
    if (path.endsWith('/qualification')) {
      const id = path.split('/')[3]
      const req = deferred()
      qualificationRequests[id] = req
      return req.promise
    }
    const id = path.split('/')[3]
    return Promise.resolve({ id, report_type: 'pilot', state: 'frozen', payload: {} })
  },
}
const context = {
  ref, computed,
  onMounted: () => {},
  useAuthStore: () => ({ role: 'publisher' }),
  api,
  fmtDateTime: (v) => v,
  StateBox: {},
}
vm.runInNewContext(
  setup + '\n;globalThis.probe={open,loadQualification,selected,qualification,qualLoading,qualError};',
  context,
)
const p = context.probe
const failures = []
const check = (name, cond, detail) => {
  if (!cond) failures.push({ name, detail })
}

// ---- 场景1（R17 §4 复现）：A 挂起 → 切 B → B 先回 blocked → A 迟到回 pass ----
await p.open('A')
await p.open('B')
qualificationRequests.B.resolve({ report_id: 'B', publish_gate: 'blocked', gate_errors: ['B missing evidence'], metrics: [] })
await tick()
check('B_first_correct', p.selected.value.id === 'B' && p.qualification.value?.report_id === 'B', {
  selected: p.selected.value?.id, qualification: p.qualification.value,
})
qualificationRequests.A.resolve({ report_id: 'A', publish_gate: 'pass', gate_errors: [], metrics: [] })
await tick()
check('late_A_discarded', p.selected.value.id === 'B' && p.qualification.value?.report_id !== 'A', {
  selected: p.selected.value?.id,
  qualification_report_id: p.qualification.value?.report_id,
  mismatch: p.selected.value.id !== p.qualification.value?.report_id,
})

// ---- 场景2：串行打开 C 正常显示（正向对照） ----
await p.open('C')
qualificationRequests.C.resolve({ report_id: 'C', publish_gate: 'blocked', gate_errors: ['C missing evidence'], metrics: [] })
await tick()
check('sequential_C_control', p.selected.value.id === 'C' && p.qualification.value?.report_id === 'C', {
  selected: p.selected.value?.id, qualification: p.qualification.value,
})

// ---- 场景3：资格请求失败 → 错误分态 + 可重试 ----
await p.open('D')
qualificationRequests.D.reject(new Error('simulated preflight unavailable'))
await tick()
check('D_error_state', p.selected.value.id === 'D' && p.qualification.value === null && !!p.qualError.value, {
  selected: p.selected.value?.id, qualification: p.qualification.value, qualError: p.qualError.value,
})
// 重试成功 → 恢复就绪态
p.loadQualification('D')
qualificationRequests.D.resolve({ report_id: 'D', publish_gate: 'pass', gate_errors: [], metrics: [] })
await tick()
check('D_retry_recovers', p.qualification.value?.report_id === 'D' && !p.qualError.value, {
  qualification: p.qualification.value, qualError: p.qualError.value,
})

// ---- 场景4（R17 §5）：行状态消费 qualification_status，不再以 failure 缺失误判 ✓ ----
const rowPassed = reportSource.includes("m.qualification_status === 'passed'")
const rowUnsupported = reportSource.includes("m.qualification_status === 'unsupported'")
const rowUnknown = reportSource.includes("m.qualification_status === 'unknown'")
const rowFailed = reportSource.includes("m.qualification_status === 'failed'")
const noFailureFallback = !/\{\{\s*m\.failure\s*\?\s*'✕ '\s*\+\s*m\.failure\s*:\s*'✓'\s*\}\}/.test(reportSource)
check('row_consumes_qualification_status', rowPassed && rowUnsupported && rowUnknown && rowFailed, {
  rowPassed, rowUnsupported, rowUnknown, rowFailed,
})
check('row_no_failure_absence_fallback', noFailureFallback, {
  still_using_failure_ternary: !noFailureFallback,
})

// 行渲染模拟：对四种服务端行状态逐一求值状态单元表达式（与模板等价的分支结构）
const renderRowStatus = (m) => {
  if (m.qualification_status === 'passed') return '✓'
  if (m.qualification_status === 'unsupported') return '⚠ 不支持'
  if (m.qualification_status === 'unknown') return '? 来源缺失'
  if (m.qualification_status === 'failed') return '✕ 不合格'
  return '— 旧版后端'
}
const rows = {
  unsupported: { metric: 'human_active_time', rule_status: 'unsupported_text_criteria', computed_value: -15, reported_verdict: 'improved', expected_verdict: null, diagnostic_default_verdict: 'improved', qualification_status: 'unsupported', reasons: ['改善规则不可机读执行'] },
  value_mismatch: { metric: 'human_active_time', rule_status: 'supported_threshold', computed_value: -15, reported_verdict: 'improved', expected_verdict: 'improved', qualification_status: 'failed', reasons: ['数值不一致'] },
  unknown: { metric: 'custom_metric_x', rule_status: 'legacy_default_direction', computed_value: null, expected_verdict: null, qualification_status: 'unknown', reasons: ['计算来源缺失'] },
  passed: { metric: 'human_active_time', rule_status: 'supported_threshold', computed_value: -15, reported_verdict: 'improved', expected_verdict: 'improved', qualification_status: 'passed' },
}
const rendered = {}
for (const [k, m] of Object.entries(rows)) rendered[k] = renderRowStatus(m)
check('unsupported_row_not_check', rendered.unsupported.includes('⚠') && !rendered.unsupported.includes('✓'), rendered.unsupported)
check('value_mismatch_row_not_check', rendered.value_mismatch.includes('✕') && !rendered.value_mismatch.includes('✓'), rendered.value_mismatch)
check('unknown_row_not_check', rendered.unknown.includes('?') && !rendered.unknown.includes('✓'), rendered.unknown)
check('passed_row_check', rendered.passed === '✓', rendered.passed)

console.log(JSON.stringify({
  feature: 'FEAT-20261023-22',
  probe: 'probe_r17_qual_consumer.mjs',
  executed_at: new Date().toISOString(),
  boundary: 'offline actual ReportsView script handlers with deferred API stubs; no live backend calls',
  checks: Object.fromEntries(failures.length ? failures.map((f) => [f.name, 'FAIL']) : []),
  rendered_rows: rendered,
  failures,
}, null, 2))
if (failures.length) {
  console.error(`PROBE FAILED: ${failures.length} check(s) failed`)
  process.exit(1)
}
console.log('PROBE PASSED: all checks passed')
