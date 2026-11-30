// L1 — API 连通性验证（对运行中的 dev server 打路由）
// 用法: 先 npm run dev 起服务，再 node scripts/verify-api-connectivity.mjs
// 验证: 数据路由 / 决策路由 / 拒绝原因路由 / 边界
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const BASE = process.env.BASE_URL || 'http://localhost:3000'
const DATA_DIR = path.join(__dirname, '..', '..', 'data', 'credit-approval')

const results = [] // {group, name, pass, evidence}
let pass = 0, fail = 0

function record(group, name, ok, evidence) {
  results.push({ group, name, pass: ok, evidence })
  ok ? pass++ : fail++
}

async function getJson(url, opts = {}) {
  const res = await fetch(BASE + url, opts)
  let body = ''
  try { body = await res.text() } catch {}
  let json = null
  try { json = JSON.parse(body) } catch {}
  return { status: res.status, body, json }
}

// 1. 数据路由：10 条全 GET 200 + 三段齐全
for (let i = 1; i <= 10; i++) {
  const num = 'CR260129' + String(i).padStart(4, '0')
  const { status, json } = await getJson(`/api/credit-approval/${num}`)
  const hasSections = json && json.applicationSummary && json.ruleJudgment && json.materialReview
  const numMatch = json?.applicationSummary?.applicationNumber === num
  record('数据路由', `GET ${num}`, status === 200 && hasSections && numMatch,
    `status=${status} sections=${!!hasSections} numMatch=${numMatch}`)
}

// 2. 决策路由三态
const decisionCases = [
  { num: 'CR2601290001', body: { decision: 'approved', approver: 'YHN' }, label: 'TC01 approved' },
  { num: 'CR2601290002', body: { decision: 'rejected', reason: '收入造假', approver: 'YHN' }, label: 'TC02 rejected' },
  { num: 'CR2601290003', body: { decision: 'adjusted', overrideReason: '客户补充材料', adjustedAmount: 400000, approver: 'YHN' }, label: 'TC03 adjusted' },
]
for (const c of decisionCases) {
  const { status, json } = await getJson(`/api/credit-approval/${c.num}/decision`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(c.body),
  })
  record('决策路由', `POST ${c.label}`, status === 200 && json?.success === true,
    `status=${status} success=${json?.success}`)
}

// 3. 拒绝原因路由
// 3a. 带 TC02 的 exceptionRules → 含「不予批准」
const tc02 = JSON.parse(fs.readFileSync(path.join(DATA_DIR, 'CR2601290002.json'), 'utf-8'))
const exc = tc02.ruleJudgment.exceptionRules.map(r => ({ rule: r, auditPoint: r.audit_point }))
let r3a = await getJson(`/api/credit-approval/CR2601290002/generate-rejection-reason`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ exceptionRules: exc }),
})
record('拒绝原因', `POST 带异常 → 含「不予批准」`,
  r3a.status === 200 && (r3a.json?.reason || '').includes('不予批准'),
  `status=${r3a.status} reason含不予批准=${(r3a.json?.reason||'').includes('不予批准')}`)

// 3b. 带空数组 → 含「未发现异常」
let r3b = await getJson(`/api/credit-approval/CR2601290001/generate-rejection-reason`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ exceptionRules: [] }),
})
record('拒绝原因', `POST 空异常 → 含「未发现异常」`,
  r3b.status === 200 && (r3b.json?.reason || '').includes('未发现异常'),
  `status=${r3b.status} reason含未发现异常=${(r3b.json?.reason||'').includes('未发现异常')}`)

// 4. 边界
const r400 = await getJson(`/api/credit-approval/CRbad`)
record('边界', `GET CRbad → 400`, r400.status === 400, `status=${r400.status}`)
const r404 = await getJson(`/api/credit-approval/CR9999999999`)
record('边界', `GET CR9999999999 → 404`, r404.status === 404, `status=${r404.status}`)

// 输出
console.log('========== L1 API 连通性 ==========')
let curGroup = ''
for (const r of results) {
  if (r.group !== curGroup) { curGroup = r.group; console.log(`\n[${curGroup}]`) }
  console.log(`${r.pass ? '✓' : '✗'} ${r.name}  —  ${r.evidence}`)
}
console.log(`\n通过: ${pass}   失败: ${fail}`)
if (fail) process.exit(1)
