/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError, isAgentClientError, type AgentClientError } from '../api/errors.js';
import type { CredentialProvider, OperationKind, RawExchange } from '../api/types.js';
import { untilAborted } from '../platform/abort.js';
import type { Clock, TimerHandle } from '../platform/clock.js';
import { isObject, thrownMessage } from '../platform/values.js';
import type { RpcCall } from '../protocol/encode.js';
import { fromFlatError, fromHttpStatus, fromRpcError } from './http-errors.js';
import { SseDecoder, type SseEvent } from './sse-decoder.js';

/** Transport 配置。 */
export interface TransportConfig {
    url: string;
    conversationId: string;
    fetchImpl: typeof globalThis.fetch;
    credentials?: CredentialProvider;
    unaryMs: number;
    sseIdleMs: number;
    maxFrameBytes: number;
    rawObserver?: (exchange: RawExchange) => void;
    clock: Clock;
}

/** 一次交换请求。 */
export interface ExchangeRequest {
    call: RpcCall;
    operation: OperationKind;
    invocationRef?: string;
    /** 会话侧中止信号（关闭时触发）。 */
    signal: AbortSignal;
}

/** 流式结果回调。 */
export interface StreamHandlers {
    onResult(result: unknown): void;
    onDiagnostic?(code: string, message: string): void;
}

interface Attempt {
    readonly request: ExchangeRequest;
    readonly rpcId: string;
    readonly body: string;
    readonly controller: AbortController;
    timer?: TimerHandle;
    abortReason?: AgentClientError;
    detach?: () => void;
}

/**
 * 受控 Transport：自行构造 JSON-RPC envelope、读取 SSE、执行超时与大小限制。
 * 不重试、不维护状态；名额与恢复由 SessionLoop 负责。
 */
export class ControlledTransport {
    private nextId = 1;

    /**
     * 构造 Transport。
     *
     * @param config 配置
     */
    constructor(private readonly config: TransportConfig) {
    }

    /**
     * 单次请求-响应。
     *
     * @param request 交换请求
     * @returns JSON-RPC result
     */
    async unary(request: ExchangeRequest): Promise<unknown> {
        const attempt = this.begin(request);
        try {
            this.arm(attempt, this.config.unaryMs, 'request timed out');
            const response = await this.send(attempt, 'application/json');
            return await this.readJsonReply(attempt, response);
        } catch (thrown) {
            throw this.normalize(attempt, thrown);
        } finally {
            this.finish(attempt);
        }
    }

    /**
     * 流式请求；每个 JSON-RPC result 回调一次。正常结束时 resolve。
     *
     * @param request 交换请求
     * @param handlers 回调
     */
    async stream(request: ExchangeRequest, handlers: StreamHandlers): Promise<void> {
        const attempt = this.begin(request);
        try {
            this.arm(attempt, this.config.unaryMs, 'request timed out before response');
            const response = await this.send(attempt, 'text/event-stream');
            const contentType = (response.headers.get('content-type') ?? '').split(';')[0]?.trim().toLowerCase();
            if (!response.ok || 'application/json' === contentType) {
                handlers.onResult(await this.readJsonReply(attempt, response));
                return;
            }
            if ('text/event-stream' !== contentType) {
                const text = await this.readBody(attempt, response);
                this.observe(attempt, 'response', { body: text, httpStatus: response.status, contentType });
                if ('' === text.trim()) {
                    throw agentError('PROTOCOL_ERROR', 'streaming response contained no business payload',
                        { retryable: true, httpStatus: response.status, operation: request.operation });
                }
                // 代理给错了 MIME 时，仍保留结构化的服务端错误。
                throw this.errorPayload(attempt, text, response.status)
                    ?? agentError('PROTOCOL_ERROR', `unsupported streaming content-type: ${contentType || '(missing)'}`,
                    { httpStatus: response.status, operation: request.operation });
            }
            await this.readSse(attempt, response, handlers);
        } catch (thrown) {
            throw this.normalize(attempt, thrown);
        } finally {
            this.finish(attempt);
        }
    }

    private begin(request: ExchangeRequest): Attempt {
        const rpcId = `rpc-${this.nextId++}`;
        const body = JSON.stringify({ jsonrpc: '2.0', id: rpcId, method: request.call.method,
            params: request.call.params });
        const controller = new AbortController();
        const attempt: Attempt = { request, rpcId, body, controller };
        if (request.signal.aborted) {
            attempt.abortReason = closedError();
            controller.abort();
        } else {
            const onAbort = (): void => {
                attempt.abortReason = attempt.abortReason ?? closedError();
                controller.abort();
            };
            request.signal.addEventListener('abort', onAbort, { once: true });
            attempt.detach = () => request.signal.removeEventListener('abort', onAbort);
        }
        return attempt;
    }

    private finish(attempt: Attempt): void {
        this.disarm(attempt);
        attempt.detach?.();
        attempt.detach = undefined;
    }

    private arm(attempt: Attempt, delayMs: number, message: string): void {
        this.disarm(attempt);
        attempt.timer = this.config.clock.after(delayMs, () => {
            attempt.abortReason = attempt.abortReason ?? agentError('REQUEST_TIMEOUT', message,
                { retryable: true, operation: attempt.request.operation });
            attempt.controller.abort();
        });
    }

    private disarm(attempt: Attempt): void {
        this.config.clock.clear(attempt.timer);
        attempt.timer = undefined;
    }

    private async send(attempt: Attempt, accept: string): Promise<Response> {
        const headers: Record<string, string> = { 'Content-Type': 'application/json', Accept: accept };
        const token = await untilAborted(this.token(attempt.request.operation), attempt.controller.signal,
            () => attempt.abortReason ?? closedError());
        if (undefined !== token && '' !== token) {
            headers.Authorization = `Bearer ${token}`;
        }
        if (attempt.controller.signal.aborted) {
            throw attempt.abortReason ?? closedError();
        }
        return this.config.fetchImpl(this.config.url, {
            method: 'POST',
            headers,
            body: attempt.body,
            signal: attempt.controller.signal,
        });
    }

    private async token(operation: OperationKind): Promise<string | undefined> {
        if (undefined === this.config.credentials) {
            return undefined;
        }
        try {
            return await this.config.credentials({ operation });
        } catch (thrown) {
            throw agentError('AUTH_FAILED', `credential provider failed: ${thrownMessage(thrown)}`,
                { operation, cause: thrown });
        }
    }

    private async readBody(attempt: Attempt, response: Response): Promise<string> {
        if (null === response.body) {
            return response.text();
        }
        const reader = response.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let text = '';
        let bytes = 0;
        try {
            for (;;) {
                const { done, value } = await reader.read();
                if (done) {
                    break;
                }
                bytes += value.byteLength;
                if (bytes > this.config.maxFrameBytes) {
                    throw agentError('RESOURCE_LIMIT', `response exceeds ${this.config.maxFrameBytes} bytes`,
                        { operation: attempt.request.operation });
                }
                text += decoder.decode(value, { stream: true });
            }
        } finally {
            releaseQuietly(reader);
        }
        return text + decoder.decode();
    }

    private resultOf(attempt: Attempt, text: string): unknown {
        const operation = attempt.request.operation;
        let root: unknown;
        try {
            root = JSON.parse(text);
        } catch {
            throw agentError('PROTOCOL_ERROR', 'response is not valid JSON',
                { retryable: true, serverCode: 'MALFORMED_PAYLOAD', operation });
        }
        const flat = fromFlatError(root, operation);
        if (undefined !== flat) {
            throw flat;
        }
        if (!isObject(root)) {
            throw agentError('PROTOCOL_ERROR', 'response is not a JSON object',
                { retryable: true, serverCode: 'MALFORMED_PAYLOAD', operation });
        }
        this.checkId(attempt, root);
        if (isObject(root.error)) {
            throw fromRpcError(root.error, operation);
        }
        return 'result' in root ? root.result : root;
    }

    private checkId(attempt: Attempt, root: Record<string, unknown>): void {
        const id = root.id;
        if (undefined !== id && null !== id && String(id) !== attempt.rpcId) {
            throw agentError('RPC_ID_MISMATCH', `response id ${String(id)} does not match ${attempt.rpcId}`,
                { retryable: true, operation: attempt.request.operation });
        }
    }

    private async readJsonReply(attempt: Attempt, response: Response): Promise<unknown> {
        const text = await this.readBody(attempt, response);
        this.observe(attempt, 'response', { httpStatus: response.status, body: text,
            contentType: response.headers.get('content-type') ?? undefined });
        if (!response.ok) {
            throw fromHttpStatus(response.status, text, attempt.request.operation);
        }
        return this.resultOf(attempt, text);
    }

    private async readSse(attempt: Attempt, response: Response, handlers: StreamHandlers): Promise<void> {
        if (null === response.body) {
            throw agentError('PROTOCOL_ERROR', 'streaming response contained no business payload',
                { retryable: true, httpStatus: response.status, operation: attempt.request.operation });
        }
        const pending: SseEvent[] = [];
        const decoder = new SseDecoder({
            onEvent: (event) => pending.push(event),
            onComment: () => undefined,
        }, this.config.maxFrameBytes);
        const reader = response.body.getReader();
        try {
            for (;;) {
                this.arm(attempt, this.config.sseIdleMs, 'SSE idle timeout');
                const { done, value } = await reader.read();
                if (done) {
                    try {
                        decoder.end();
                    } catch (thrown) {
                        // end() 可能先交出完整事件，再发现末尾片段超限。先投递这段有效前缀。
                        this.drain(attempt, pending, handlers);
                        throw thrown;
                    }
                    this.drain(attempt, pending, handlers);
                    return;
                }
                try {
                    decoder.push(value);
                } catch (thrown) {
                    // 一个网络块里可能有多个事件。后面的事件超限时，前面已经完整的事件仍然有效。
                    this.drain(attempt, pending, handlers);
                    throw thrown;
                }
                this.drain(attempt, pending, handlers);
            }
        } finally {
            releaseQuietly(reader);
        }
    }

    private drain(attempt: Attempt, pending: SseEvent[], handlers: StreamHandlers): void {
        while (0 < pending.length) {
            const event = pending.shift() as SseEvent;
            this.observe(attempt, 'sse', { body: event.data });
            if ('error' === event.event) {
                throw this.errorPayload(attempt, event.data, 'sse')
                    ?? agentError('PROTOCOL_ERROR', 'SSE error event has no recognised error payload',
                        { operation: attempt.request.operation });
            }
            if ('jsonrpc' !== event.event && 'message' !== event.event) {
                handlers.onDiagnostic?.('UNKNOWN_SSE_EVENT', `ignored SSE event: ${event.event.slice(0, 128)}`);
                continue;
            }
            handlers.onResult(this.resultOf(attempt, event.data));
        }
    }

    /** 异常 MIME 与 SSE error 共用识别；仅后者接受没有 envelope 的数字 RPC 错误。 */
    private errorPayload(attempt: Attempt, text: string, origin: number | 'sse'): AgentClientError | undefined {
        let body: unknown;
        try { body = JSON.parse(text); } catch { return undefined; }
        if (isObject(body) && isObject(body.error)) {
            this.checkId(attempt, body);
            return fromRpcError(body.error, attempt.request.operation, 'sse' === origin ? undefined : origin);
        }
        if ('sse' === origin && isObject(body) && typeof body.code === 'number') {
            return fromRpcError(body, attempt.request.operation);
        }
        return fromFlatError(body, attempt.request.operation);
    }

    private normalize(attempt: Attempt, thrown: unknown): AgentClientError {
        if (undefined !== attempt.abortReason) {
            return attempt.abortReason;
        }
        if (isAgentClientError(thrown)) {
            return thrown;
        }
        this.observe(attempt, 'error', { errorMessage: thrownMessage(thrown) });
        return agentError('NETWORK_ERROR', `network error: ${thrownMessage(thrown)}`,
            { retryable: true, operation: attempt.request.operation, cause: thrown });
    }

    private observe(attempt: Attempt, phase: RawExchange['phase'], extra: Partial<RawExchange>): void {
        const observer = this.config.rawObserver;
        if (undefined === observer) {
            return;
        }
        const exchange: RawExchange = {
            conversationId: this.config.conversationId,
            operation: attempt.request.operation,
            method: attempt.request.call.method,
            url: this.config.url,
            requestBody: attempt.body,
            phase,
            at: this.config.clock.now(),
            ...stripUndefined(extra),
        };
        if (undefined !== attempt.request.invocationRef) {
            exchange.invocationRef = attempt.request.invocationRef;
        }
        try {
            observer(exchange);
        } catch {
            return;
        }
    }
}

function stripUndefined(extra: Partial<RawExchange>): Partial<RawExchange> {
    const out: Record<string, unknown> = {};
    for (const [key, value] of Object.entries(extra)) {
        if (undefined !== value) {
            out[key] = value;
        }
    }
    return out as Partial<RawExchange>;
}

function closedError(): AgentClientError {
    return agentError('CLOSED', 'request aborted because the invocation was closed');
}

function releaseQuietly(reader: ReadableStreamDefaultReader<Uint8Array>): void {
    reader.cancel().catch(() => undefined);
    try {
        reader.releaseLock();
    } catch {
        return;
    }
}
