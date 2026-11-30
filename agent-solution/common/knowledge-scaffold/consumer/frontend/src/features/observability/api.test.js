// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { loadObservabilityConfig, requestObservabilityJson, saveObservabilityConfig } from './api.js';

test('request adapter returns parsed successful payload', async () => {
  const request = async () => ({
    ok: true,
    status: 200,
    json: async () => ({ runs: [{ run_id: 'run-a' }] }),
  });
  assert.deepEqual(await requestObservabilityJson(request, '/runs'), {
    runs: [{ run_id: 'run-a' }],
  });
});

test('request adapter preserves server error, status and code', async () => {
  const request = async () => ({
    ok: false,
    status: 403,
    json: async () => ({ error: '无权查看', code: 'FORBIDDEN' }),
  });
  await assert.rejects(
    () => requestObservabilityJson(request, '/overview'),
    (error) => error.message === '无权查看' && error.status === 403 && error.code === 'FORBIDDEN',
  );
});

test('request adapter supplies a stable fallback for non-JSON failures', async () => {
  const request = async () => ({
    ok: false,
    status: 502,
    json: async () => {
      throw new Error('invalid json');
    },
  });
  await assert.rejects(
    () => requestObservabilityJson(request, '/overview', {}, '加载失败'),
    { message: '加载失败（HTTP 502）' },
  );
});

test('configuration adapter sends only the given patch to the global endpoint', async () => {
  const calls = [];
  const request = async (url, options = {}) => {
    calls.push({ url, options });
    return { ok: true, status: 200, json: async () => ({ enabled: false }) };
  };
  assert.deepEqual(await saveObservabilityConfig(request, { enabled: false }), { enabled: false });
  assert.equal(calls[0].url, '/api/local-observability/config');
  assert.equal(calls[0].options.method, 'PATCH');
  assert.equal(calls[0].options.body, '{"enabled":false}');
  await loadObservabilityConfig(request);
  assert.equal(calls[1].url, '/api/local-observability/config');
  assert.equal(calls[1].options.method, undefined);
});
