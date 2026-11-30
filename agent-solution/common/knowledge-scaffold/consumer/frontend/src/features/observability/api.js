// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
const OBSERVABILITY_CONFIG_URL = '/api/local-observability/config';

export async function requestObservabilityJson(
  request,
  url,
  options = {},
  fallbackMessage = '请求观测数据失败',
) {
  const response = await request(url, options);
  const payload = await response.json().catch(() => ({}));
  if (!response.ok) {
    const error = new Error(
      payload.error ||
        payload.detail ||
        `${fallbackMessage}（HTTP ${response.status}）`,
    );
    error.status = response.status;
    error.code = payload.code || '';
    throw error;
  }
  return payload;
}

export function loadObservabilityConfig(request, options = {}) {
  return requestObservabilityJson(request, OBSERVABILITY_CONFIG_URL, options, '读取观测配置失败');
}

export function saveObservabilityConfig(request, patch) {
  return requestObservabilityJson(
    request,
    OBSERVABILITY_CONFIG_URL,
    {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(patch),
    },
    '保存观测配置失败',
  );
}
