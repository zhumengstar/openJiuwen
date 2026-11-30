import { strict as assert } from 'node:assert';
import { test } from 'node:test';
import {
  cacheIfSucceeded,
  cachedGet,
  cachedSet,
  DEFAULT_EMPTY,
  statusOf,
  type CitationsResp,
} from '@/components/writingKit/citationsCache';

/**
 * Task 3 单测:失败不写缓存 / 成功写缓存 / 状态推导(纯逻辑层,node 可测)。
 * 2026-09-23 根因:失败结果被 respCache.set 缓存 8s → 渲染期内空池被缓存,
 * 后续重挂也拿不到真数据,注记全部裸显。
 */

const URL = '/api/citations/TICKET1?agentId=edd&sessionId=s1';

const sampleData: CitationsResp = {
  traceabilityKeys: ['web:aaa'],
  sources: [{ link: 'https://a.com', title: 'A', snippet: 's', domain: 'a.com' }],
};

test('C1 失败结果不进缓存(core 语义:cacheIfSucceeded 返回 false,缓存保持缺省)', () => {
  cachedSet('__seed__', DEFAULT_EMPTY); // 预置一条,证明失败调用不动其他条目
  const ok = cacheIfSucceeded(URL, { ok: false });
  assert.equal(ok, false);
  assert.equal(cachedGet(URL), null, '失败结果绝不应被缓存');
  assert.equal(cachedGet('__seed__') !== null, true, '既有缓存条目不受失败调用影响');
});

test('C2 成功结果写缓存(core 语义:cacheIfSucceeded 返回 true,可立即读回)', () => {
  const ok = cacheIfSucceeded(URL, { ok: true, data: sampleData });
  assert.equal(ok, true);
  const got = cachedGet(URL);
  assert.deepEqual(got, sampleData, '成功结果应入缓存且可读回');
});

test('C3 成功但缺 data 回落 DEFAULT_EMPTY(后端空响应不 crash)', () => {
  const ok = cacheIfSucceeded(URL, { ok: true });
  assert.equal(ok, true);
  assert.deepEqual(cachedGet(URL), DEFAULT_EMPTY);
});

test('C4 状态推导:成功非空 → ready', () => {
  assert.equal(statusOf({ ok: true, data: sampleData }), 'ready');
});

test('C5 状态推导:成功空 → empty', () => {
  assert.equal(statusOf({ ok: true, data: { traceabilityKeys: [], sources: [] } }), 'empty');
  assert.equal(statusOf({ ok: true, data: DEFAULT_EMPTY }), 'empty');
});

test('C6 状态推导:失败 → failed', () => {
  assert.equal(statusOf({ ok: false }), 'failed');
});
