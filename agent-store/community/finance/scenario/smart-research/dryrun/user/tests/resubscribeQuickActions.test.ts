import test from 'node:test';
import assert from 'node:assert/strict';
import { resubscribeStream } from '@/services/chat';

/**
 * M1（2026-10-15）：断线重订阅必须重放 quick_actions。
 *
 * 根因：后端 quickActionSink 与 chapterContentSink 同款动态解析 resubscribeEmitters（§10.6 方案A），
 * 断线期间**仍会把动线按钮组推到新 emitter**；而前端 resubscribeStream 只认 token/ping/done/error，
 * quick_actions 落进 else 被静默丢弃 → 网络抖动后质检/评分/优化气泡不出现。
 */

/** 造一条最小 SSE 流（resubscribeStream 只读 resp.ok / resp.body）。 */
function stubSse(body: string) {
  const enc = new TextEncoder();
  const stream = new ReadableStream({
    start(c) { c.enqueue(enc.encode(body)); c.close(); },
  });
  const orig = (globalThis as any).fetch;
  (globalThis as any).fetch = async () => ({ ok: true, body: stream });
  return () => { (globalThis as any).fetch = orig; };
}

const block = (event: string, data: unknown) => `event:${event}\ndata:${JSON.stringify(data)}`;
const sse = (...blocks: string[]) => blocks.join('\n\n') + '\n\n';

test('重订阅_quick_actions事件重放给回调_M1', async () => {
  const restore = stubSse(sse(
    block('token', { text: '章正文', phase: 'chapter_ch1', phase_event: 'replace' }),
    block('quick_actions', { anchor: 'qa_result', actions: [{ id: 'gen_list', label: '⚡ 生成优化清单' }] }),
    block('done', {}),
  ));

  const tokens: unknown[][] = [];
  const groups: any[] = [];
  let dones = 0;
  await resubscribeStream(
    's1', null,
    (d, p, pe) => tokens.push([d, p, pe]),
    () => { dones++; },
    (g) => groups.push(g),
  );
  restore();

  assert.equal(tokens.length, 1, 'token 分支不受影响');
  assert.equal(groups.length, 1, 'quick_actions 必须重放（改前落 else 静默丢弃）');
  assert.equal(groups[0].anchor, 'qa_result');
  assert.equal(groups[0].actions[0].id, 'gen_list');
  assert.equal(dones, 1, 'done 仍正常收流');
});

test('重订阅_未传quick_actions回调_旧调用方零破坏', async () => {
  const restore = stubSse(sse(
    block('quick_actions', { anchor: 'rating_result', actions: [{ id: 're_rate' }] }),
    block('done', {}),
  ));
  let dones = 0;
  await resubscribeStream('s2', null, () => {}, () => { dones++; });
  restore();
  assert.equal(dones, 1, '回调是可选参数，缺省时静默跳过不抛');
});

test('重订阅_缺anchor的quick_actions不误触_与主链同判定', async () => {
  const restore = stubSse(sse(
    block('quick_actions', { actions: [{ id: 'x' }] }),
    block('done', {}),
  ));
  const groups: any[] = [];
  await resubscribeStream('s3', null, () => {}, () => {}, (g) => groups.push(g));
  restore();
  assert.equal(groups.length, 0, '无 anchor 不重放（判定同主链 streamChat）');
});

test('重订阅_error事件仍静默回退_不被quick_actions分支截胡', async () => {
  const restore = stubSse(sse(block('error', { message: '无编排器' })));
  const groups: any[] = [];
  let dones = 0;
  await resubscribeStream('s4', null, () => {}, () => { dones++; }, (g) => groups.push(g));
  restore();
  assert.equal(groups.length, 0);
  assert.equal(dones, 0, 'error 直接 return，不触发 onDone');
});
