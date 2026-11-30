// L2 探针 — 证明 mock SSE 引擎能产出事件（client-side，不依赖网络）
import { mockSSEStream, getEnabledAuditPoints } from '../../lib/api/workflow/mock-workflow-data'

const points = getEnabledAuditPoints()
console.log('启用的审核点数:', points.length)

;(async () => {
  const gen = mockSSEStream()
  let count = 0
  let firstEv: any = null
  for await (const ev of gen) {
    count++
    if (count === 1) firstEv = ev
    if (count >= 5) break
  }
  const firstShape = firstEv ? Object.keys(firstEv).join(',') : '(none)'
  console.log(`mockSSEStream 产出 ${count} 个事件，首个事件字段: ${firstShape}`)
  if (count > 0) {
    console.log('MOCK_SSE_OK')
    process.exit(0)
  } else {
    console.log('MOCK_SSE_FAIL')
    process.exit(1)
  }
})()

