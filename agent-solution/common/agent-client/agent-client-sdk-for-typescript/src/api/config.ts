/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { RetrySettings } from '../core/recovery.js';
import { isObject } from '../platform/values.js';
import { MAX_TIMER_MS } from '../platform/clock.js';
import { agentError } from './errors.js';
import type { AgentClientOptions, EndpointKind, ResourceLimits } from './types.js';

/** 归一化后的客户端配置。 */
export interface ResolvedConfig {
    endpointKind: EndpointKind;
    url: string;
    conversationId: string;
    fetchImpl: typeof globalThis.fetch;
    unaryMs: number;
    sseIdleMs: number;
    blockingObservationMs: number;
    retry: RetrySettings;
    confirmationTimeoutMs?: number;
    limits: ResourceLimits;
}

const MIB = 1024 * 1024;

function invalid(message: string): never {
    throw agentError('INVALID_CONFIG', message);
}

function number(value: unknown, label: string, fallback: number, min: number, max: number): number {
    if (undefined === value) {
        return fallback;
    }
    if (typeof value !== 'number' || !Number.isFinite(value) || value < min || value > max) {
        invalid(`${label} must be a number within [${min}, ${max}]`);
    }
    return value;
}

function integer(value: unknown, label: string, fallback: number, min: number): number {
    const resolved = number(value, label, fallback, min, Number.MAX_SAFE_INTEGER);
    if (!Number.isInteger(resolved)) {
        invalid(`${label} must be an integer`);
    }
    return resolved;
}

function endpointUrl(raw: unknown): string {
    if (typeof raw !== 'string' || '' === raw.trim()) {
        invalid('endpoint.url must be a non-empty string');
    }
    let parsed: URL;
    try {
        parsed = new URL(raw);
    } catch {
        invalid(`endpoint.url must be an absolute URL: ${raw}`);
    }
    if ('http:' !== parsed.protocol && 'https:' !== parsed.protocol) {
        invalid('endpoint.url must use http or https');
    }
    const trimmed = raw.replace(/\/+$/, '');
    return trimmed.endsWith('/a2a') ? trimmed : `${trimmed}/a2a`;
}

function resolveRetry(retry: AgentClientOptions['retry']): RetrySettings {
    const options = retry ?? {};
    const initialDelayMs = integer(options.initialDelayMs, 'retry.initialDelayMs', 200, 1);
    const maxDelayMs = integer(options.maxDelayMs, 'retry.maxDelayMs', 800, 1);
    if (maxDelayMs < initialDelayMs || maxDelayMs > MAX_TIMER_MS) {
        invalid('retry.maxDelayMs must be >= retry.initialDelayMs and fit a timer');
    }
    return {
        initialDelayMs,
        maxDelayMs,
        multiplier: number(options.multiplier, 'retry.multiplier', 2, 1, Number.MAX_VALUE),
        jitter: number(options.jitter, 'retry.jitter', 0, 0, 0.999999),
        maxConsecutiveFailures: integer(options.maxConsecutiveFailures, 'retry.maxConsecutiveFailures', 3, 1),
        maxKnownTaskRecoveryAttempts: integer(options.maxKnownTaskRecoveryAttempts,
            'retry.maxKnownTaskRecoveryAttempts', 6, 1),
    };
}

function resolveLimits(limits: AgentClientOptions['limits']): ResourceLimits {
    const options = limits ?? {};
    return {
        maxFrameBytes: integer(options.maxFrameBytes, 'limits.maxFrameBytes', MIB, 1),
        maxOutputBytesPerInvocation: integer(options.maxOutputBytesPerInvocation,
            'limits.maxOutputBytesPerInvocation', 8 * MIB, 1),
        maxToolRecordsPerTask: integer(options.maxToolRecordsPerTask, 'limits.maxToolRecordsPerTask', 1024, 1),
        maxToolRoundsPerTask: integer(options.maxToolRoundsPerTask, 'limits.maxToolRoundsPerTask', 0, 0),
        maxToolResultBytes: integer(options.maxToolResultBytes, 'limits.maxToolResultBytes', MIB, 1),
        maxToolResultBytesPerTask: integer(options.maxToolResultBytesPerTask,
            'limits.maxToolResultBytesPerTask', 8 * MIB, 1),
        maxHistoryInvocations: integer(options.maxHistoryInvocations, 'limits.maxHistoryInvocations', 64, 1),
    };
}

function resolveFetch(options: AgentClientOptions): typeof globalThis.fetch {
    if (undefined !== options.fetch) {
        if (typeof options.fetch !== 'function') {
            invalid('fetch must be a function');
        }
        return options.fetch;
    }
    const global = (globalThis as { fetch?: typeof globalThis.fetch }).fetch;
    if (typeof global !== 'function') {
        throw agentError('UNSUPPORTED_ENVIRONMENT', 'globalThis.fetch is unavailable; pass options.fetch');
    }
    return global.bind(globalThis);
}

function checkCallbacks(options: AgentClientOptions): void {
    const callbacks: [unknown, string][] = [
        [options.credentials, 'credentials'],
        [options.governance?.policyGuard, 'governance.policyGuard'],
        [options.governance?.approvalProvider, 'governance.approvalProvider'],
        [options.rawObserver, 'rawObserver'],
    ];
    for (const [callback, label] of callbacks) {
        if (undefined !== callback && typeof callback !== 'function') {
            invalid(`${label} must be a function`);
        }
    }
}

/**
 * 校验并补齐 createAgentClient 参数（L2 §6.3）。
 *
 * @param options 宿主参数
 * @returns 归一化配置
 */
export function resolveConfig(options: AgentClientOptions): ResolvedConfig {
    if (!isObject(options) || !isObject(options.endpoint)) {
        invalid('options.endpoint is required');
    }
    const kind = options.endpoint.kind;
    if ('GATEWAY' !== kind && 'RUNTIME' !== kind) {
        invalid('endpoint.kind must be GATEWAY or RUNTIME');
    }
    if (typeof options.conversationId !== 'string' || '' === options.conversationId.trim()) {
        invalid('conversationId must be a non-empty string');
    }
    checkCallbacks(options);
    const timeouts = options.timeouts ?? {};
    const resolved: ResolvedConfig = {
        endpointKind: kind,
        url: endpointUrl(options.endpoint.url),
        conversationId: options.conversationId,
        fetchImpl: resolveFetch(options),
        unaryMs: integer(timeouts.unaryMs, 'timeouts.unaryMs', 60_000, 1),
        sseIdleMs: integer(timeouts.sseIdleMs, 'timeouts.sseIdleMs', 120_000, 1),
        blockingObservationMs: integer(timeouts.blockingObservationMs, 'timeouts.blockingObservationMs', 600_000, 1),
        retry: resolveRetry(options.retry),
        limits: resolveLimits(options.limits),
    };
    for (const [value, label] of [[resolved.unaryMs, 'timeouts.unaryMs'], [resolved.sseIdleMs, 'timeouts.sseIdleMs']]) {
        if ((value as number) > MAX_TIMER_MS) {
            invalid(`${label as string} must not exceed ${MAX_TIMER_MS}`);
        }
    }
    const confirmationTimeout = options.confirmation?.timeoutMs;
    if (undefined !== confirmationTimeout) {
        resolved.confirmationTimeoutMs = integer(confirmationTimeout, 'confirmation.timeoutMs', 0, 1);
        if (resolved.confirmationTimeoutMs > MAX_TIMER_MS) {
            invalid(`confirmation.timeoutMs must not exceed ${MAX_TIMER_MS}`);
        }
    }
    return resolved;
}
