import './jsdomSetup';
import test from 'node:test';
import assert from 'node:assert/strict';
import { render, cleanup, waitFor } from '@testing-library/react';
import React from 'react';
import { useRatingResult, type RatingState } from '@/hooks/useRatingResult';
import { __setRequestGet } from '@/services/request';

/**
 * useRatingResult refreshKey 扩展红绿锁（spec《接下来行合并》v3 §2.5）：
 * refreshKey 进 effect deps——写作视图流结束沿自增 streamEndTick 触发重查，
 * 评分/修订/优化轮跑完重读终态；旧两参调用（RatingCard:164）零破坏。
 */

let ratingState: RatingState | null = null;
function RatingHarness({ threadId, agentId, refreshKey }: {
  threadId?: string; agentId?: string; refreshKey?: number;
}) {
  ratingState = useRatingResult(threadId, agentId, refreshKey);
  return null;
}

test.afterEach(() => {
  cleanup();
  __setRequestGet(null);
  ratingState = null;
});

test('refreshKey自增触发重查（streamEndTick惯例）', async () => {
  const urls: string[] = [];
  __setRequestGet(async (url) => {
    urls.push(url);
    return { data: { ratingEnabled: true, result: { headline: 71 }, events: [] } };
  });
  const { rerender } = render(<RatingHarness threadId="t1" agentId="a1" refreshKey={0} />);
  await waitFor(() => assert.ok(ratingState && !ratingState.loading && ratingState.result !== null));
  assert.equal(urls.length, 1, '首挂载查一次');
  rerender(<RatingHarness threadId="t1" agentId="a1" refreshKey={1} />);
  await waitFor(() => assert.equal(urls.length, 2));
  assert.equal(ratingState!.result!.headline, 71);
});

test('两参旧调用（refreshKey undefined）重渲染不重查——RatingCard现状零破坏', async () => {
  const urls: string[] = [];
  __setRequestGet(async (url) => { urls.push(url); return { data: { ratingEnabled: true, result: {}, events: [] } }; });
  const { rerender } = render(<RatingHarness threadId="t1" agentId="a1" />);
  await waitFor(() => assert.equal(urls.length, 1));
  // 同参重渲染（父组件任意 setState 形态）→ deps 未变不重查
  rerender(<RatingHarness threadId="t1" agentId="a1" />);
  rerender(<RatingHarness threadId="t1" agentId="a1" />);
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(urls.length, 1, 'undefined 恒定=旧行为不变');
});

test('空占位result={}归一null；URL编码threadId+agentId', async () => {
  const urls: string[] = [];
  __setRequestGet(async (url) => {
    urls.push(url);
    return { data: { ratingEnabled: true, result: {}, events: [{ action: 'RATING_COMPLETED', createdAt: '2026-10-14 11:00:00' }] } };
  });
  render(<RatingHarness threadId="t 1" agentId="ag&1" />);
  await waitFor(() => assert.ok(ratingState && !ratingState.loading));
  assert.equal(ratingState!.result, null, '后端空占位 {} → null（rated=false 语义源）');
  assert.equal(ratingState!.ratingEnabled, true);
  assert.deepEqual(ratingState!.events, [{ action: 'RATING_COMPLETED', createdAt: '2026-10-14 11:00:00' }]);
  assert.equal(urls[0], '/api/rating/sessions/t%201?agentId=ag%261');
});

test('缺threadId或agentId→EMPTY零请求', async () => {
  let calls = 0;
  __setRequestGet(async () => { calls++; return { data: {} }; });
  render(<RatingHarness agentId="a1" />);
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(calls, 0);
  assert.deepEqual(ratingState, { ratingEnabled: false, result: null, events: [], loading: false });
});
