// L0 — 测试用例数据有效性静态校验
// 用法: node scripts/verify-test-cases.mjs
// 校验 data/credit-approval/CR2601290001..0010.json 的 schema + 语义自洽
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const DATA_DIR = path.join(__dirname, '..', '..', 'data', 'credit-approval')

const VALID_AUDIT_POINTS = new Set([
  '借款人主体资格核实',
  '收入水平交叉验证',
  '资产与负债状况核实',
  '个人偿债能力计算',
])
const VALID_SEVERITY = new Set(['严重', '警告', '提示'])

const NUM_RE = /^CR\d{10}$/

let pass = 0
let fail = 0
const failures = []

function check(id, cond, msg) {
  if (cond) {
    pass++
  } else {
    fail++
    failures.push(`  ✗ [${id}] ${msg}`)
  }
  return cond
}

for (let i = 1; i <= 10; i++) {
  const num = 'CR260129' + String(i).padStart(4, '0')
  const file = path.join(DATA_DIR, `${num}.json`)
  if (!fs.existsSync(file)) { check(num, false, '文件不存在'); continue }
  let d
  try { d = JSON.parse(fs.readFileSync(file, 'utf-8')) }
  catch (e) { check(num, false, 'JSON 解析失败: ' + e.message); continue }

  // 1. 编号
  check(num, NUM_RE.test(num), `编号格式不符: ${num}`)
  check(num, d.applicationSummary?.applicationNumber === num, `applicationNumber 与文件名不符`)

  // 2. 顶层三段
  const as = d.applicationSummary
  const rj = d.ruleJudgment
  const mr = d.materialReview
  check(num, !!as && !!rj && !!mr, '缺少顶层段 applicationSummary/ruleJudgment/materialReview')
  check(num, !!rj.summary && Array.isArray(rj.auditPoints) && Array.isArray(rj.exceptionRules), 'ruleJudgment 结构不全')

  // 3. totalRules = passedRules + exceptionRules
  const s = rj.summary
  check(num, s.totalRules === s.passedRules + s.exceptionRules,
    `summary 数不自洽: total=${s.totalRules} passed=${s.passedRules} exc=${s.exceptionRules}`)

  // 4. exceptionRules.length = summary.exceptionRules
  check(num, rj.exceptionRules.length === s.exceptionRules,
    `exceptionRules 数(${rj.exceptionRules.length}) ≠ summary.exceptionRules(${s.exceptionRules})`)

  // 5. severity / audit_point 合法性
  rj.exceptionRules.forEach((r, idx) => {
    check(num, VALID_SEVERITY.has(r.severity), `exceptionRules[${idx}].severity 非法: ${r.severity}`)
    check(num, VALID_AUDIT_POINTS.has(r.audit_point), `exceptionRules[${idx}].audit_point 非法: ${r.audit_point}`)
  })

  // 6. materialReview 计数自洽
  check(num, mr.passedMaterials <= mr.totalMaterials, `passedMaterials(${mr.passedMaterials})>totalMaterials(${mr.totalMaterials})`)
  let sumPassed = 0
  let catOk = true
  mr.categories.forEach(c => {
    if (c.passedCount > c.totalCount) catOk = false
    sumPassed += c.passedCount
  })
  check(num, catOk, '某 category passedCount>totalCount')
  check(num, sumPassed === mr.passedMaterials, `各 category passedCount 之和(${sumPassed})≠passedMaterials(${mr.passedMaterials})`)

  // 7. 金额/期限
  check(num, Number.isInteger(as.applicationTerm) && as.applicationTerm > 0, `applicationTerm 非正整数: ${as.applicationTerm}`)
  check(num, typeof as.applicationAmount === 'number' && as.applicationAmount > 0, `applicationAmount 非正数`)
}

console.log('========== L0 数据有效性校验 ==========')
console.log(`通过: ${pass}   失败: ${fail}`)
if (failures.length) {
  console.log('失败项:')
  console.log(failures.join('\n'))
  process.exit(1)
} else {
  console.log('✓ 10 条用例全部有效')
}
