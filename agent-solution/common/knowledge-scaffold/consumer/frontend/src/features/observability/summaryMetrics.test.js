// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import test from 'node:test';
import assert from 'node:assert/strict';
import { formatSampleMetric } from './summaryMetrics.js';
import { formatDuration, formatPercent } from './model.js';
test('zero observations never become measured zero percent or zero latency', () => {
  assert.equal(formatSampleMetric(0, 0, formatPercent), '—');
  assert.equal(formatSampleMetric(0, 0, formatDuration), '—');
});
test('actual zero values remain valid when samples exist', () => {
  assert.equal(formatSampleMetric(0, 8, formatPercent), '0%');
  assert.equal(formatSampleMetric(0, 8, formatDuration), '0s');
});
test('missing and invalid values do not masquerade as measurements', () => {
  for (const value of [undefined, null, '', 'invalid', Infinity]) {
    assert.equal(formatSampleMetric(value, 8, formatDuration), '—');
  }
  assert.equal(formatSampleMetric(.75, 8, formatPercent), '75%');
});
