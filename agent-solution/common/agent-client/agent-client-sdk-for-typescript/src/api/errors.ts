/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { OperationKind } from './types.js';

/** 错误类别。 */
export type ErrorCategory = 'CONFIG' | 'ARGUMENT' | 'ASSOCIATION' | 'AUTH' | 'TRANSPORT' | 'PROTOCOL'
    | 'OBSERVATION' | 'TOOL' | 'CONFIRMATION' | 'RESOURCE' | 'SERVER';

const CATEGORY_BY_CODE = {
    INVALID_CONFIG: 'CONFIG',
    INVALID_ARGUMENT: 'ARGUMENT',
    UNSUPPORTED_ENVIRONMENT: 'CONFIG',
    CLIENT_BUSY: 'ASSOCIATION',
    INVOCATION_NOT_FOUND: 'ASSOCIATION',
    NO_TASK_ASSOCIATION: 'ASSOCIATION',
    INVALID_CONTINUATION: 'ASSOCIATION',
    CLOSED: 'ASSOCIATION',
    AUTH_FAILED: 'AUTH',
    NETWORK_ERROR: 'TRANSPORT',
    REQUEST_TIMEOUT: 'TRANSPORT',
    HTTP_ERROR: 'TRANSPORT',
    RATE_LIMITED: 'TRANSPORT',
    SERVICE_UNAVAILABLE: 'TRANSPORT',
    PROTOCOL_ERROR: 'PROTOCOL',
    STREAMING_NOT_SUPPORTED: 'PROTOCOL',
    MIXED_PENDING_KINDS: 'PROTOCOL',
    RPC_ID_MISMATCH: 'PROTOCOL',
    ACCEPTANCE_UNKNOWN: 'OBSERVATION',
    OBSERVATION_INTERRUPTED: 'OBSERVATION',
    RECOVERY_EXHAUSTED: 'OBSERVATION',
    BLOCKING_WINDOW_ENDED: 'OBSERVATION',
    SUBMISSION_UNKNOWN: 'OBSERVATION',
    INVALID_CONFIRMATION: 'CONFIRMATION',
    ACTION_NOT_AVAILABLE: 'CONFIRMATION',
    ROUND_ALREADY_ANSWERED: 'CONFIRMATION',
    STALE_CONFIRMATION_ROUND: 'CONFIRMATION',
    RESOURCE_LIMIT: 'RESOURCE',
    TASK_NOT_FOUND: 'SERVER',
    CONTINUATION_REJECTED: 'SERVER',
    SERVER_ERROR: 'SERVER',
    IDEMPOTENCY_PAYLOAD_MISMATCH: 'SERVER',
} as const satisfies Record<string, ErrorCategory>;

/** SDK 错误码。 */
export type ErrorCode = keyof typeof CATEGORY_BY_CODE;

/** SDK 对外错误。 */
export interface AgentClientError extends Error {
    readonly code: ErrorCode;
    readonly category: ErrorCategory;
    readonly retryable: boolean;
    /** Gateway / Runtime 稳定错误码原值。 */
    readonly serverCode?: string;
    readonly httpStatus?: number;
    readonly invocationRef?: string;
    readonly operation?: OperationKind;
}

/** 构造错误时的可选字段。 */
export interface ErrorDetail {
    retryable?: boolean;
    serverCode?: string;
    httpStatus?: number;
    invocationRef?: string;
    operation?: OperationKind;
    cause?: unknown;
}

const BRAND = Symbol.for('openjiuwen.agent-client.error');

class AgentClientErrorImpl extends Error implements AgentClientError {
    readonly code: ErrorCode;
    readonly category: ErrorCategory;
    readonly retryable: boolean;
    readonly serverCode?: string;
    readonly httpStatus?: number;
    readonly invocationRef?: string;
    readonly operation?: OperationKind;
    readonly [BRAND] = true;

    constructor(code: ErrorCode, message: string, detail: ErrorDetail) {
        super(message);
        this.name = 'AgentClientError';
        this.code = code;
        this.category = CATEGORY_BY_CODE[code];
        this.retryable = detail.retryable ?? false;
        if (undefined !== detail.serverCode) {
            this.serverCode = detail.serverCode;
        }
        if (undefined !== detail.httpStatus) {
            this.httpStatus = detail.httpStatus;
        }
        if (undefined !== detail.invocationRef) {
            this.invocationRef = detail.invocationRef;
        }
        if (undefined !== detail.operation) {
            this.operation = detail.operation;
        }
        if (undefined !== detail.cause) {
            Object.defineProperty(this, 'cause', { value: detail.cause, enumerable: false });
        }
    }
}

/**
 * 创建 SDK 错误。
 *
 * @param code 错误码
 * @param message 说明
 * @param detail 附加字段
 * @returns 错误对象
 */
export function agentError(code: ErrorCode, message: string, detail: ErrorDetail = {}): AgentClientError {
    return new AgentClientErrorImpl(code, message, detail);
}

/**
 * 复制错误并补充调用归属。
 *
 * @param error 原错误
 * @param invocationRef 调用引用
 * @param operation 操作类别
 * @returns 新错误
 */
export function withAttribution(error: AgentClientError, invocationRef: string,
    operation?: OperationKind): AgentClientError {
    return agentError(error.code, error.message, {
        retryable: error.retryable,
        serverCode: error.serverCode,
        httpStatus: error.httpStatus,
        invocationRef,
        operation: operation ?? error.operation,
        cause: (error as { cause?: unknown }).cause,
    });
}

/**
 * 判断任意值是否为 SDK 错误。
 *
 * @param value 任意值
 * @returns 是 SDK 错误返回 true
 */
export function isAgentClientError(value: unknown): value is AgentClientError {
    return typeof value === 'object' && null !== value && true === (value as Record<symbol, unknown>)[BRAND];
}
