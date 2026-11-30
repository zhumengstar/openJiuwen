import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { renderHook, act, cleanup } from '@testing-library/react';
import React from 'react';
import { useWritingCitations } from '@/components/writingKit/useWritingCitations';
import { __setRequestGet } from '@/services/request';
import { cachedGet, MAX_FETCH_RETRIES, RETRY_INTERVAL } from '@/components/writingKit/citationsCache';
import type { Message, Thread } from '@/types';

/**
 * useWritingCitations 状态机补测（renderHook + node:test mock timers）。
 *
 * 补测 2026-09-23 溯源根治遗留未验②:真实会话「池失败→占位→恢复真角标」动态切换的
 * **hook 状态层**——服务端真实会话不便自动跑,这里锁状态机序列(纯逻辑已由
 * citationsCache.test.ts C1-C6 锁,这里锁 hook 接线 + 重试时序):
 *   1. 失败 → status 'failed' + 失败结果**不进缓存**(重挂/重试自动重拉,不误用旧空池);
 *   2. 定时重试(RETRY_INTERVAL)→ 成功 → status 'ready' + items 就绪(等价正文角标恢复);
 *   3. 连续失败超过 MAX_FETCH_RETRIES → 停在 'failed' 不再空转;
 *   4. 成功 → 缓存可读(8s TTL 内重挂同 URL 直读,不发重复请求)。
 * 状态机 + 渲染层已分别锁,本测试串起 hook 接线层。
 */
test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
});

const THREAD: Thread = {
  id: 'thread-1',
  agent_type: 'edd-report',
  ticket_no: 'TICKET001',
  title: '',
} as Thread;

function threadOf(ticketNo: string): Thread {
  return { id: `thread-${ticketNo}`, agent_type: 'edd-report', ticket_no: ticketNo, title: '' } as Thread;
}
function urlOf(ticketNo: string): string {
  return `/api/citations/${ticketNo}?agentId=edd-report&sessionId=thread-${ticketNo}`;
}

const URL = urlOf('TICKET001');

function webSource(citeId = 'web:abc', domain = 'example-source.com', title = '示例平台A-企业信用档案', link = 'https://www.example-source.com/company/00000000.html') {
  return { source: 'web', citeId, domain, title, snippet: `企业信用档案编号00000000 ${link}`, link };
}

test('① 失败 → status failed + 不写缓存;重试成功 → ready + items 就绪', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const T1 = 'TICKET001';
  let calls = 0;
  __setRequestGet(async () => {
    calls += 1;
    if (calls === 1) throw new Error('net down'); // 第1次失败
    return { data: { traceabilityKeys: ['web_link'], sources: [webSource()] } };
  });

  const { result } = renderHook(() => useWritingCitations([], threadOf(T1)));
  await act(async () => { await Promise.resolve(); }); // 让 fetch 失败落定

  assert.equal(result.current.status, 'failed');
  assert.equal(result.current.items.length, 0);
  assert.equal(calls, 1);
  // 失败结果不进缓存:失败后重挂同 URL 不应命中缓存
  assert.equal(cachedGet(urlOf(T1)), null, '失败不得写入缓存');

  // 推进重试定时器 → 第2次成功
  await act(async () => { t.mock.timers.tick(RETRY_INTERVAL); });
  await act(async () => { await Promise.resolve(); });

  assert.equal(result.current.status, 'ready');
  assert.equal(result.current.items.length, 1);
  assert.equal(calls, 2);
  t.mock.timers.reset();
});

test('② 连续失败超过上限 → 停在 failed,不再重试空转', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const T2 = 'TICKET002';
  let calls = 0;
  __setRequestGet(async () => {
    calls += 1;
    throw new Error('always down');
  });

  const { result } = renderHook(() => useWritingCitations([], threadOf(T2)));
  await act(async () => { await Promise.resolve(); });
  assert.equal(result.current.status, 'failed');
  assert.equal(calls, 1);

  // 推进到重试上限:每次 tick 触发一次重试
  for (let i = 0; i < MAX_FETCH_RETRIES; i++) {
    await act(async () => { t.mock.timers.tick(RETRY_INTERVAL); });
    await act(async () => { await Promise.resolve(); });
  }
  assert.equal(calls, 1 + MAX_FETCH_RETRIES, '只应发生 初始+上限 次请求');
  assert.equal(result.current.status, 'failed', '超次后停在 failed');

  // 再推一个周期:不应再发请求(无定时器残留)
  await act(async () => { t.mock.timers.tick(RETRY_INTERVAL); });
  await act(async () => { await Promise.resolve(); });
  assert.equal(calls, 1 + MAX_FETCH_RETRIES, '超次后不得继续重试');
  t.mock.timers.reset();
});

test('③ 成功 → 写缓存;TTL 内重挂同 URL 直读缓存,不发重复请求', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const T3 = 'TICKET003';
  let calls = 0;
  __setRequestGet(async () => {
    calls += 1;
    return { data: { traceabilityKeys: ['web_link'], sources: [webSource()] } };
  });

  const { result, unmount } = renderHook(() => useWritingCitations([], threadOf(T3)));
  await act(async () => { await Promise.resolve(); });
  assert.equal(result.current.status, 'ready');
  assert.equal(calls, 1);
  assert.ok(cachedGet(urlOf(T3)), '成功后缓存应可读');
  unmount();

  // 重挂(同 URL):effect 命中缓存直读,不再发请求
  const { result: result2 } = renderHook(() => useWritingCitations([], threadOf(T3)));
  await act(async () => { await Promise.resolve(); });
  assert.equal(result2.current.status, 'ready');
  assert.equal(result2.current.items.length, 1);
  assert.equal(calls, 1, 'TTL 内重挂应直读缓存,不重复请求');
  t.mock.timers.reset();
});
