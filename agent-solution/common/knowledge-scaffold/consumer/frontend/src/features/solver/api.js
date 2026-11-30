// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { authFetch } from '../../shared/api/auth.js';

const cleanText = (value) => String(value ?? '').trim();

const networkError = (fallbackMessage, cause) => {
  const error = new Error(`${fallbackMessage}：网络异常或后端服务不可用`, {
    cause,
  });
  error.status = 0;
  error.code = 'network_error';
  error.retryable = true;
  return error;
};

export async function requestSolverJson(
  request,
  url,
  options = {},
  fallbackMessage = '求解器请求失败',
) {
  let response;
  try {
    response = await request(url, options);
  } catch (cause) {
    if (cause?.name === 'AbortError') {
      throw cause;
    }
    throw networkError(fallbackMessage, cause);
  }

  const payload = await response.json().catch(() => ({}));
  if (!response.ok) {
    const error = new Error(
      payload.error ||
        payload.detail ||
        `${fallbackMessage}（HTTP ${response.status}）`,
    );
    error.status = response.status;
    error.code = cleanText(payload.code);
    error.retryable = payload.retryable === true;
    throw error;
  }
  return payload;
}

export function getSolverCandidateResults(
  jobId,
  { request = authFetch, signal } = {},
) {
  const normalizedJobId = cleanText(jobId);
  if (!normalizedJobId) {
    return Promise.reject(new Error('缺少求解 Job 标识'));
  }
  return requestSolverJson(
    request,
    `/api/solver/history/${encodeURIComponent(normalizedJobId)}/candidate-results`,
    { signal },
    '加载候选方案失败',
  );
}
