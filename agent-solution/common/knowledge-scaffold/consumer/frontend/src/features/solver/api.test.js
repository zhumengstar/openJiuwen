// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import assert from 'node:assert/strict';
import test from 'node:test';

import { getSolverCandidateResults, requestSolverJson } from './api.js';

const response = (payload, { ok = true, status = 200 } = {}) => ({
  ok,
  status,
  json: async () => payload,
});

test('solver candidate results query encodes the job identifier', async () => {
  const calls = [];
  const request = async (url) => {
    calls.push(url);
    return response({ schema_version: 'solver.candidate-results.v1' });
  };

  await getSolverCandidateResults('job/synthetic', { request });

  assert.equal(
    calls[0],
    '/api/solver/history/job%2Fsynthetic/candidate-results',
  );
});

test('solver API errors expose stable status, code and retryability', async () => {
  const request = async () =>
    response(
      {
        code: 'verification_runtime_failed',
        retryable: true,
        error: '验证运行时暂不可用',
      },
      { ok: false, status: 503 },
    );

  await assert.rejects(
    () => requestSolverJson(request, '/api/solver/history/job/candidate-results', {}, '求解失败'),
    (error) =>
      error.message === '验证运行时暂不可用' &&
      error.status === 503 &&
      error.code === 'verification_runtime_failed' &&
      error.retryable === true,
  );
});

test('network failures become retryable normalized solver errors', async () => {
  const request = async () => {
    throw new TypeError('Failed to fetch');
  };

  await assert.rejects(
    () => getSolverCandidateResults('job_synthetic_001', { request }),
    (error) =>
      error.status === 0 &&
      error.code === 'network_error' &&
      error.retryable === true &&
      /网络/.test(error.message),
  );
});
