// FEAT-05 F5：SSE 帧解析与事件去重逻辑单测（Node 原生 test runner）
// 验证与后端 stream.py 相同的帧协议：data: {json}\n\n、心跳 ": ping\n\n" 忽略、event_id 去重
import test from 'node:test'
import assert from 'node:assert/strict'

// 与 src/api/index.js 相同的解析逻辑（抽取为可测函数）
export function createSSEParser(onEvent) {
  let buf = ''
  const seenIds = new Set()
  return {
    feed(chunk) {
      buf += chunk
      let idx
      while ((idx = buf.indexOf('\n\n')) >= 0) {
        const frame = buf.slice(0, idx)
        buf = buf.slice(idx + 2)
        for (const line of frame.split('\n')) {
          if (!line.startsWith('data: ')) continue
          try {
            const ev = JSON.parse(line.slice(6))
            const eid = ev.metadata?.event_id
            if (eid) {
              if (seenIds.has(eid)) continue
              seenIds.add(eid)
            }
            onEvent(ev)
          } catch { /* 非完整帧忽略 */ }
        }
      }
    },
  }
}

test('解析 data 帧并忽略心跳注释', () => {
  const events = []
  const p = createSSEParser((e) => events.push(e))
  p.feed(': ping\n\n')
  p.feed('data: {"type":"RUN_STARTED","metadata":{"event_id":"e1"}}\n\n')
  p.feed('data: {"type":"TEXT_MESSAGE_CONTENT","delta":"你好","metadata":{"event_id":"e2"}}\n\n')
  assert.equal(events.length, 2)
  assert.equal(events[0].type, 'RUN_STARTED')
  assert.equal(events[1].delta, '你好')
})

test('跨 chunk 分片帧正确拼接', () => {
  const events = []
  const p = createSSEParser((e) => events.push(e))
  p.feed('data: {"type":"TEXT_ME')
  p.feed('SSAGE_CONTENT","delta":"分片","metadata":{"event_id":"e9"}}\n')
  p.feed('\n')
  assert.equal(events.length, 1)
  assert.equal(events[0].delta, '分片')
})

test('event_id 去重（断线重放不重复消费）', () => {
  const events = []
  const p = createSSEParser((e) => events.push(e))
  p.feed('data: {"type":"A","metadata":{"event_id":"x1"}}\n\n')
  p.feed('data: {"type":"A","metadata":{"event_id":"x1"}}\n\n') // 重放重复
  p.feed('data: {"type":"B","metadata":{"event_id":"x2"}}\n\n')
  assert.equal(events.length, 2)
  assert.deepEqual(events.map((e) => e.type), ['A', 'B'])
})

test('reasoning CUSTOM 事件与 TEXT 分离', () => {
  const events = []
  const p = createSSEParser((e) => events.push(e))
  p.feed('data: {"type":"CUSTOM","value":{"name":"pb.llm.reasoning.v1","value":{"delta":"思考中"}},"metadata":{"event_id":"r1"}}\n\n')
  p.feed('data: {"type":"TEXT_MESSAGE_CONTENT","delta":"正文","metadata":{"event_id":"t1"}}\n\n')
  const reasoning = events.filter((e) => e.type === 'CUSTOM' && e.value?.name === 'pb.llm.reasoning.v1')
  const text = events.filter((e) => e.type === 'TEXT_MESSAGE_CONTENT')
  assert.equal(reasoning.length, 1)
  assert.equal(reasoning[0].value.value.delta, '思考中')
  assert.equal(text.length, 1)
})
