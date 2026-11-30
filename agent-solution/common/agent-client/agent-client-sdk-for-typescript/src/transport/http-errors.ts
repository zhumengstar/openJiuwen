/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError, type AgentClientError, type ErrorCode } from '../api/errors.js';
import type { OperationKind } from '../api/types.js';
import { isObject, path, scalarText, str } from '../platform/values.js';

const SERVER_CODE_BY_RPC: Readonly<Record<number, string>> = {
    [-32001]: 'TASK_NOT_FOUND',
    [-32004]: 'UNSUPPORTED_OPERATION',
    [-32050]: 'PROJECTION_TIMEOUT_UNKNOWN',
    [-32051]: 'CONTINUATION_FAILED',
    [-32052]: 'STREAM_NOT_AVAILABLE',
    [-32053]: 'DIRECT_TRANSPORT_UNKNOWN',
    [-32054]: 'PAYLOAD_REF_UNAVAILABLE',
    [-32601]: 'VALIDATION_METHOD',
    [-32602]: 'VALIDATION_FAILED',
    [-32603]: 'INTERNAL_ERROR',
};

const RPC_MAPPING: Readonly<Record<string, { code: ErrorCode; retryable: boolean }>> = {
    TASK_NOT_FOUND: { code: 'TASK_NOT_FOUND', retryable: false },
    PROJECTION_TIMEOUT_UNKNOWN: { code: 'ACCEPTANCE_UNKNOWN', retryable: true },
    DIRECT_TRANSPORT_UNKNOWN: { code: 'ACCEPTANCE_UNKNOWN', retryable: true },
    CONTINUATION_FAILED: { code: 'CONTINUATION_REJECTED', retryable: false },
    STREAM_NOT_AVAILABLE: { code: 'OBSERVATION_INTERRUPTED', retryable: true },
    PAYLOAD_REF_UNAVAILABLE: { code: 'SERVICE_UNAVAILABLE', retryable: true },
    UNSUPPORTED_OPERATION: { code: 'PROTOCOL_ERROR', retryable: false },
    VALIDATION_METHOD: { code: 'PROTOCOL_ERROR', retryable: false },
    VALIDATION_FAILED: { code: 'PROTOCOL_ERROR', retryable: false },
    INTERNAL_ERROR: { code: 'SERVER_ERROR', retryable: false },
};

function isContinuationMismatch(text: string): boolean {
    return text.includes('REMOTE_TOOL_INPUT_TARGET') || text.includes('targets do not match pending');
}

/**
 * JSON-RPC error 对象映射为 SDK 错误（§5.9）。
 *
 * @param error error 节点
 * @param operation 操作类别
 * @param httpStatus HTTP 状态
 * @returns SDK 错误
 */
export function fromRpcError(error: unknown, operation: OperationKind, httpStatus?: number): AgentClientError {
    const rpcCode = typeof path(error, 'code') === 'number' ? path(error, 'code') as number : 0;
    const message = scalarText(path(error, 'message')) ?? '';
    const declared = str(error, 'data', 'code');
    let serverCode = undefined !== declared && '' !== declared ? declared : SERVER_CODE_BY_RPC[rpcCode];
    if (-32602 === rpcCode && message.toLowerCase().includes('invalid task state for subscription')) {
        serverCode = 'SUBSCRIPTION_UNAVAILABLE';
    }
    serverCode = serverCode ?? `JSONRPC_${rpcCode}`;
    const httpRetryable = undefined !== httpStatus && isRetryableStatus(httpStatus);
    const detail = { serverCode, httpStatus, operation };
    // 创建不能退回成非流式提交。已知 Task 的订阅不可用，仍走 GetTask 对账。
    if ('STREAM_NOT_AVAILABLE' === serverCode && 'CREATE' === operation) {
        return agentError('STREAMING_NOT_SUPPORTED', `JSON-RPC error ${rpcCode}: ${message}`,
            { ...detail, retryable: false });
    }
    if (isContinuationMismatch(`${serverCode} ${message}`)) {
        return agentError('CONTINUATION_REJECTED', `JSON-RPC error ${rpcCode}: ${message}`,
            { ...detail, retryable: false });
    }
    const mapped = RPC_MAPPING[serverCode] ?? { code: 'SERVER_ERROR' as ErrorCode, retryable: false };
    const declaredRetryable = true === path(error, 'data', 'retryable');
    return agentError(mapped.code, `JSON-RPC error ${rpcCode}: ${message}`,
        { ...detail, retryable: mapped.retryable || declaredRetryable || httpRetryable });
}

function isRetryableStatus(status: number): boolean {
    return 408 === status || 425 === status || 429 === status || status >= 500;
}

function parseJson(text: string): unknown {
    try {
        return JSON.parse(text);
    } catch {
        return undefined;
    }
}

/**
 * HTTP 非 2xx 响应映射为 SDK 错误。
 *
 * @param status HTTP 状态
 * @param bodyText 响应体
 * @param operation 操作类别
 * @returns SDK 错误
 */
export function fromHttpStatus(status: number, bodyText: string, operation: OperationKind): AgentClientError {
    const body = parseJson(bodyText);
    if (isObject(body) && isObject(body.error)) {
        return fromRpcError(body.error, operation, status);
    }
    const serverCode = str(body, 'code');
    const message = str(body, 'message') ?? bodyText.slice(0, 512);
    const detail = { serverCode, httpStatus: status, operation };
    const text = `HTTP ${status}${undefined === serverCode ? '' : `/${serverCode}`}: ${message}`;
    if (401 === status || 403 === status) {
        return agentError('AUTH_FAILED', text, detail);
    } else if (400 === status || 413 === status) {
        return agentError('PROTOCOL_ERROR', text, detail);
    } else if (409 === status && 'IDEMPOTENCY_IN_FLIGHT' === serverCode) {
        return agentError('SERVICE_UNAVAILABLE', text, { ...detail, retryable: true });
    } else if (409 === status) {
        return agentError('IDEMPOTENCY_PAYLOAD_MISMATCH', text, detail);
    } else if (429 === status) {
        return agentError('RATE_LIMITED', text, { ...detail, retryable: true });
    } else if (408 === status) {
        return agentError('REQUEST_TIMEOUT', text, { ...detail, retryable: true });
    } else if (425 === status) {
        return agentError('HTTP_ERROR', text, { ...detail, retryable: true });
    } else if (status >= 500) {
        return agentError('SERVICE_UNAVAILABLE', text, { ...detail, retryable: true });
    } else {
        return agentError('HTTP_ERROR', text, detail);
    }
}

/**
 * HTTP 200 但 JSON 体不是 JSON-RPC 的治理错误（如 RUNTIME_JSONRPC_ERROR 透传）。
 *
 * @param body 已解析的响应体
 * @param operation 操作类别
 * @returns SDK 错误；不是治理错误时返回 undefined
 */
export function fromFlatError(body: unknown, operation: OperationKind): AgentClientError | undefined {
    if (!isObject(body) || 'jsonrpc' in body || 'result' in body || typeof body.code !== 'string') {
        return undefined;
    }
    const inner = typeof body.message === 'string' ? parseJson(body.message) : undefined;
    if (isObject(inner) && isObject(inner.error)) {
        return fromRpcError(inner.error, operation, 200);
    }
    return agentError('SERVER_ERROR', `server error ${body.code}: ${scalarText(body.message) ?? ''}`,
        { serverCode: body.code, httpStatus: 200, operation });
}
