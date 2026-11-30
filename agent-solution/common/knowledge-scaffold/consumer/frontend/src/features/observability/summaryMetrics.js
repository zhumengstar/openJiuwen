// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// Counts may be zero; ratios and percentiles require observations.
export function formatSampleMetric(value, sampleCount, formatter) {
  if (!(Number(sampleCount) > 0) || value === null || value === undefined ||
      value === '' || !Number.isFinite(Number(value))) {
    return '—';
  }
  return formatter(value);
}
