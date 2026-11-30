import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, screen, waitFor, act, cleanup } from '@testing-library/react';
import React from 'react';
import TraceTabBadge from '@/components/writingKit/TraceTabBadge';
import { __setRequestGet } from '@/services/request';
import type { Message, Thread } from '@/types';

/**
 * 溯源页签计数 badge 组件层测试(jsdom 真挂载 + request mock)。
 *
 * 2026-09-24 需求:溯源页签补「标注条数」数字(对齐质检/可解释性 badge 形态)。
 * 计数口径=溯源池总条数 items.length(与溯源卡统计条/分组「N 条」同端点同映射)。锁三件事:
 *   1. 池就绪 → 渲染池总条数;池空(成功 0 条)/拉取失败 → 不渲染(宁缺勿错,同 qaCount>0 门);
 *   2. refreshKey 自增 → 重拉计数更新——常驻 badge 实例的唯一新鲜度通道,红绿锚:
 *      失败结果不进缓存,首次失败后 refreshKey++ 必须发起第二次请求
 *      (旧实现 hook 无 refreshKey 依赖,常驻实例停在 failed,此用例红);
 *   3. 8s TTL 内 refreshKey 自增 → 直读缓存不重复请求(请求收敛语义不破)。
 */
test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
});

const MSGS: Message[] = [];

function threadOf(id: string): Thread {
  return { id: `thread-${id}`, agent_type: 'edd-report', ticket_no: id, title: '' } as Thread;
}

function webSource(citeId: string) {
  return {
    source: 'web', citeId, domain: 'example.com', title: '示例信用-企业信用档案',
    snippet: `企业信用档案 https://example.com/${citeId}`, link: `https://example.com/${citeId}`,
  };
}

test('① 池就绪 → 渲染池总条数;池空/失败 → 不渲染', async () => {
  // 就绪:3 条 web 源(toCitationItems 1:1)→ badge 显示 3
  __setRequestGet(async () => ({
    data: { traceabilityKeys: ['web_link'], sources: [webSource('a'), webSource('b'), webSource('c')] },
  }));
  const { unmount } = render(<TraceTabBadge messages={MSGS} thread={threadOf('TICKETB01')} active={false} />);
  await waitFor(() => assert.ok(screen.queryByText('3'), '就绪后应显示池条数 3'));
  unmount();

  // 池空(成功 0 条) → 不渲染
  __setRequestGet(async () => ({ data: { traceabilityKeys: [], sources: [] } }));
  const empty = render(<TraceTabBadge messages={MSGS} thread={threadOf('TICKETB02')} active={false} />);
  await act(async () => { await new Promise((r) => setTimeout(r, 50)); }); // 让拉取落定
  assert.equal(empty.container.textContent, '', '池空不得渲染计数');
  empty.unmount();

  // 拉取失败 → 不渲染(重试定时器由 unmount cleanup 清理)
  __setRequestGet(async () => { throw new Error('net down'); });
  const failed = render(<TraceTabBadge messages={MSGS} thread={threadOf('TICKETB02B')} active={false} />);
  await act(async () => { await new Promise((r) => setTimeout(r, 50)); });
  assert.equal(failed.container.textContent, '', '失败不得渲染计数');
});

test('② 首拉失败 → refreshKey 自增 → 重拉成功,计数出现(红绿锚)', async () => {
  let calls = 0;
  __setRequestGet(async () => {
    calls += 1;
    if (calls === 1) throw new Error('net down');
    return { data: { traceabilityKeys: ['web_link'], sources: [webSource('a'), webSource('b'), webSource('c'), webSource('d'), webSource('e')] } };
  });
  const thread = threadOf('TICKETB03');
  const view = (k: number) => <TraceTabBadge messages={MSGS} thread={thread} active={false} refreshKey={k} />;
  const { rerender } = render(view(0));
  await act(async () => { await new Promise((r) => setTimeout(r, 50)); }); // 首拉失败落定:badge 不渲染(重试定时器挂起)
  assert.equal(calls, 1);

  // refreshKey 自增 → effect 重跑(旧 effect cleanup 清掉重试定时器)→ 重拉成功 → 计数出现
  rerender(view(1));
  await waitFor(() => assert.ok(screen.queryByText('5'), 'refreshKey 自增后应重拉并显示 5'));
  assert.equal(calls, 2, 'refreshKey 自增必须发起第二次请求');
});

test('③ 8s TTL 内 refreshKey 自增 → 直读缓存,不重复请求', async () => {
  let calls = 0;
  __setRequestGet(async () => {
    calls += 1;
    return { data: { traceabilityKeys: ['web_link'], sources: [webSource('a'), webSource('b'), webSource('c')] } };
  });
  const thread = threadOf('TICKETB04');
  const view = (k: number) => <TraceTabBadge messages={MSGS} thread={thread} active={true} refreshKey={k} />;
  const { rerender } = render(view(0));
  await waitFor(() => assert.ok(screen.queryByText('3'), '首次应显示 3'));

  // TTL 内 refreshKey 自增:effect 重跑但命中缓存 → 不发第二个请求,计数仍正确
  rerender(view(1));
  await act(async () => { await new Promise((r) => setTimeout(r, 50)); });
  assert.ok(screen.queryByText('3'), '缓存命中后计数仍应显示');
  assert.equal(calls, 1, 'TTL 内 refreshKey 自增不得重复请求');
});
