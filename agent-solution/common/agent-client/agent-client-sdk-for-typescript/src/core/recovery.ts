/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { AgentClientError } from '../api/errors.js';

/** 归一化后的重试配置。 */
export interface RetrySettings {
    initialDelayMs: number;
    maxDelayMs: number;
    multiplier: number;
    jitter: number;
    maxConsecutiveFailures: number;
    maxKnownTaskRecoveryAttempts: number;
}

/**
 * 第 n 次失败后的等待时间（同 Java RetryPolicy.delayForFailure）。
 *
 * @param retry 重试配置
 * @param failure 连续失败次数，从 1 开始
 * @param random 随机源，测试可注入
 * @returns 等待毫秒数
 */
export function delayForFailure(retry: RetrySettings, failure: number, random: () => number = Math.random): number {
    let base = retry.initialDelayMs;
    for (let remaining = failure - 1; 0 < remaining && base < retry.maxDelayMs; remaining--) {
        base = Math.min(retry.maxDelayMs, Math.floor(base * retry.multiplier));
    }
    let delay = base;
    if (0 < retry.jitter) {
        const factor = 1 - retry.jitter + random() * 2 * retry.jitter;
        delay = Math.round(base * factor);
    }
    return Math.min(retry.maxDelayMs, Math.max(1, delay));
}

/** Subscribe 失败时先 GetTask 对账的服务端码（同 Java shouldReconcileSubscriptionFailure）。 */
const RECONCILE_SERVER_CODES = new Set([
    'UNSUPPORTED_OPERATION', 'TASK_NOT_SUBSCRIBABLE_TERMINAL', 'SUBSCRIPTION_UNAVAILABLE',
    'REPLAY_CURSOR_EXPIRED', 'CURSOR_EXPIRED', 'VALIDATION_METHOD', 'METHOD_NOT_SUPPORTED', 'TASK_NOT_FOUND',
    'AGENT_ERROR', 'MALFORMED_PAYLOAD',
]);

/**
 * Subscribe 失败是否先 GetTask 对账。
 *
 * @param error SDK 错误
 * @returns 需要对账返回 true
 */
export function shouldReconcileSubscriptionFailure(error: AgentClientError): boolean {
    if (error.retryable) {
        return true;
    }
    const status = error.httpStatus ?? 0;
    if (408 === status || 429 === status || status >= 500) {
        return true;
    }
    return undefined !== error.serverCode && RECONCILE_SERVER_CODES.has(error.serverCode);
}
