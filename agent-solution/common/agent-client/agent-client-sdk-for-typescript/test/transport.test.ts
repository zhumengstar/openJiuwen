/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import type { CredentialProvider } from '../src/api/types.js';
import { isAgentClientError } from '../src/index.js';
import { systemClock } from '../src/platform/clock.js';
import {
    ControlledTransport, type ExchangeRequest, type TransportConfig,
} from '../src/transport/controlled-transport.js';
import { fromFlatError, fromHttpStatus, fromRpcError } from '../src/transport/http-errors.js';
import { SseDecoder, type SseEvent } from '../src/transport/sse-decoder.js';
import { runtimeClient } from './helpers/client-fixtures.js';
import { FakeServer, http, json, rpcError, sse, statusUpdate, task, type Reply } from './helpers/fake-server.js';

/** Identical wire bytes, with only the network chunk boundary varied. */
function oversizedStream(combined: boolean, firstData?: string): Reply {
    return request => {
        const first = `data: ${firstData ?? JSON.stringify({ id: request.id,
            result: statusUpdate('known-task', 'TASK_STATE_WORKING') })}\n\n`;
        const oversized = `data: ${'x'.repeat(2000)}\n\n`;
        const chunks = (combined ? [first + oversized] : [first, oversized]).map(text => new TextEncoder().encode(text));
        return new Response(new ReadableStream<Uint8Array>({ pull(controller) {
            const chunk = chunks.shift();
            if (chunk) controller.enqueue(chunk); else controller.close();
        } }), { headers: { 'content-type': 'text/event-stream' } });
    };
}

describe('SSE valid prefix delivery', () => {
    it.each([true, false])('retains task acceptance before a later oversized frame (combined=%s)', async combined => {
        const server = new FakeServer().reply(oversizedStream(combined));
        const agent = runtimeClient(server, { limits: { maxFrameBytes: 512 } });
        try {
            const call = agent.invoke({ mode: 'STREAMING', input: 'hi' });
            expect(await call.result).toMatchObject({ taskId: 'known-task', acceptance: 'ACCEPTED',
                error: { code: 'RESOURCE_LIMIT' } });
            expect(server.requests).toHaveLength(1);
        } finally { agent.close(); }
    });

    it.each([true, false])('preserves an earlier protocol error (combined=%s)', async combined => {
        const server = new FakeServer().reply(oversizedStream(combined, '{'));
        const sut = new ControlledTransport({ url: 'http://runtime.local', conversationId: 'conv-1',
            fetchImpl: server.fetch as typeof fetch, unaryMs: 60_000, sseIdleMs: 60_000,
            maxFrameBytes: 512, clock: systemClock });
        const onResult = vi.fn();
        await expect(sut.stream({ call: { method: 'GetTask', params: { id: 't' } }, operation: 'GET_TASK',
            signal: new AbortController().signal }, { onResult }))
            .rejects.toMatchObject({ code: 'PROTOCOL_ERROR', serverCode: 'MALFORMED_PAYLOAD' });
        expect(onResult).not.toHaveBeenCalled();
    });
});

it('treats HTTP 425 as retryable with both plain and JSON-RPC bodies', () => {
    expect(fromHttpStatus(425, 'retry later', 'CREATE').retryable).toBe(true);
    expect(fromHttpStatus(425, '{"error":{"code":-32603,"message":"retry later"}}', 'CREATE').retryable).toBe(true);
});

describe('SseDecoder', () => {
    function decode(chunks: string[], max = 1024): { events: SseEvent[]; comments: number } {
        const events: SseEvent[] = [];
        let comments = 0;
        const decoder = new SseDecoder({ onEvent: (event) => events.push(event), onComment: () => comments++ }, max);
        const encoder = new TextEncoder();
        chunks.forEach((chunk) => decoder.push(encoder.encode(chunk)));
        decoder.end();
        return { events, comments };
    }

    it('handles CR, LF and CRLF split across chunks', () => {
        const { events, comments } = decode([': ping\r', '\nevent: jsonrpc\r\ndata: {"a"', ':1}\r', '\n\r\n',
            'data: line1\ndata: line2\n\n', 'event: x\rdata: y\r\r']);
        expect(comments).toBe(1);
        expect(events.map((e) => [e.event, e.data])).toEqual([['jsonrpc', '{"a":1}'], ['message', 'line1\nline2'],
            ['x', 'y']]);
    });

    it('rejects oversized events with RESOURCE_LIMIT', () => {
        let thrown: unknown;
        try {
            decode([`data: ${'x'.repeat(64)}\n\n`], 16);
        } catch (error) {
            thrown = error;
        }
        expect(isAgentClientError(thrown) && thrown.code).toBe('RESOURCE_LIMIT');
    });
});

describe('error mapping', () => {
    it('maps Gateway HTTP and method errors', () => {
        expect(fromHttpStatus(409, '{"code":"IDEMPOTENCY_IN_FLIGHT"}', 'CREATE')).toMatchObject(
            { code: 'SERVICE_UNAVAILABLE', retryable: true });
        expect(fromHttpStatus(409, '{"code":"IDEMPOTENCY_KEY_REUSED"}', 'CREATE').code)
            .toBe('IDEMPOTENCY_PAYLOAD_MISMATCH');
        expect(fromHttpStatus(429, '{}', 'CREATE').code).toBe('RATE_LIMITED');
        expect(fromRpcError({ code: -32050, message: 'x', data: { code: 'PROJECTION_TIMEOUT_UNKNOWN' } }, 'CREATE'))
            .toMatchObject({ code: 'ACCEPTANCE_UNKNOWN', retryable: true });
        expect(fromRpcError({ code: -32001, message: 'gone' }, 'GET_TASK').code).toBe('TASK_NOT_FOUND');
        expect(fromRpcError({ code: -32603, message: 'targets do not match pending' }, 'TOOL_RESULTS').code)
            .toBe('CONTINUATION_REJECTED');
    });

    it('unwraps RUNTIME_JSONRPC_ERROR', () => {
        const error = fromFlatError({ code: 'RUNTIME_JSONRPC_ERROR', message: JSON.stringify({ jsonrpc: '2.0',
            id: 1, error: { code: -32001, message: 'no task' } }) }, 'GET_TASK');
        expect(error?.code).toBe('TASK_NOT_FOUND');
    });
});

function transport(server: FakeServer, overrides: { credentials?: CredentialProvider; unaryMs?: number;
    rawObserver?: TransportConfig['rawObserver'] } = {}) {
    return new ControlledTransport({
        url: 'http://gw.local/',
        conversationId: 'conv-1',
        fetchImpl: server.fetch as typeof fetch,
        credentials: overrides.credentials,
        rawObserver: overrides.rawObserver,
        unaryMs: overrides.unaryMs ?? 60_000,
        sseIdleMs: 60_000,
        maxFrameBytes: 1024 * 1024,
        clock: systemClock,
    });
}

/** 记录 signal 上尚未移除的 abort 监听器（不考虑 once 触发后的自动移除）。 */
function abortListeners(signal: AbortSignal): Set<unknown> {
    const attached = new Set<unknown>();
    const natives = {
        addEventListener: signal.addEventListener,
        removeEventListener: signal.removeEventListener,
    };

    const rewrite = (method: keyof typeof natives, active: boolean): void => {
        const forward = natives[method];
        const wrapped = (type: string, listener: EventListener, options?: AddEventListenerOptions | EventListenerOptions) => {
            if (type === 'abort') {
                if (active) {
                    attached.add(listener);
                } else {
                    attached.delete(listener);
                }
            }
            forward.call(signal, type, listener, options as AddEventListenerOptions);
        };
        if (method === 'addEventListener') {
            signal.addEventListener = wrapped as typeof signal.addEventListener;
            return;
        }
        signal.removeEventListener = wrapped as typeof signal.removeEventListener;
    };

    rewrite('addEventListener', true);
    rewrite('removeEventListener', false);
    return attached;
}

function request(signal: AbortSignal): ExchangeRequest {
    return { call: { method: 'GetTask', params: { id: 't-1' } }, operation: 'GET_TASK', signal };
}

describe('ControlledTransport', () => {
    describe.each(['text/plain', 'text/event-stream'])('error payload boundaries in %s', mime => {
        it.each([
            ['mismatched id', JSON.stringify({ id: 'wrong', error: { code: -32001, message: 'gone' } }), 'RPC_ID_MISMATCH'],
            ['invalid JSON', '{', 'PROTOCOL_ERROR'],
            ['bare numeric error', JSON.stringify({ code: -32001, message: 'gone' }),
                mime === 'text/event-stream' ? 'TASK_NOT_FOUND' : 'PROTOCOL_ERROR'],
            ['flat error', JSON.stringify({ code: 'GOVERNANCE_DENIED', message: 'denied' }), 'SERVER_ERROR'],
        ])('preserves %s', async (_name, payload, code) => {
            const sut = transport(new FakeServer().reply(() => new Response(
                mime === 'text/event-stream' ? `event: error\ndata: ${payload}\n\n` : payload,
                { headers: { 'content-type': mime } })));
            await expect(sut.stream(request(new AbortController().signal), { onResult: () => undefined }))
                .rejects.toMatchObject({ code, operation: 'GET_TASK' });
        });
    });

    it.each(['text/plain', 'text/html', 'application/jsonp'])('rejects unsupported streaming MIME %s', async mime => {
        const sut = transport(new FakeServer().reply(() => new Response('not a stream', {
            headers: { 'content-type': mime },
        })));
        await expect(sut.stream(request(new AbortController().signal), { onResult: () => undefined }))
            .rejects.toMatchObject({ code: 'PROTOCOL_ERROR', retryable: false, operation: 'GET_TASK' });
    });

    it('preserves a structured server error even with the wrong MIME', async () => {
        const sut = transport(new FakeServer().reply(req => new Response(JSON.stringify({ jsonrpc: '2.0', id: req.id,
            error: { code: -32001, message: 'task gone' } }), { headers: { 'content-type': 'text/plain' } })));
        await expect(sut.stream(request(new AbortController().signal), { onResult: () => undefined }))
            .rejects.toMatchObject({ code: 'TASK_NOT_FOUND', message: expect.stringContaining('task gone') });
    });

    it.each([
        { code: -32001, message: 'task gone' },
        { error: { code: -32001, message: 'task gone' } },
    ])('maps SSE error events to the actual server failure', async body => {
        const sut = transport(new FakeServer().reply(() => new Response(`event: error\ndata: ${JSON.stringify(body)}\n\n`,
            { headers: { 'content-type': 'text/event-stream; charset=utf-8' } })));
        await expect(sut.stream(request(new AbortController().signal), { onResult: () => undefined }))
            .rejects.toMatchObject({ code: 'TASK_NOT_FOUND', operation: 'GET_TASK' });
    });

    it('diagnoses unknown SSE events and continues with recognised business frames', async () => {
        const server = new FakeServer().reply(req => new Response(`event: extension\ndata: {}\n\n` +
            `data: ${JSON.stringify({ id: req.id, result: task('t-1', 'TASK_STATE_COMPLETED') })}\n\n`,
        { headers: { 'content-type': 'text/event-stream' } }));
        const onDiagnostic = vi.fn();
        const onResult = vi.fn();
        await transport(server).stream(request(new AbortController().signal), { onResult, onDiagnostic });
        expect(onDiagnostic).toHaveBeenCalledWith('UNKNOWN_SSE_EVENT', expect.stringContaining('extension'));
        expect(onResult).toHaveBeenCalledTimes(1);
    });

    it('handles a credential rejection even when the provider synchronously closes the session', async () => {
        const server = new FakeServer();
        const session = new AbortController();
        const sut = transport(server, { credentials: () => {
            session.abort();
            return Promise.reject(new Error('credentials unavailable'));
        } });
        await expect(sut.unary(request(session.signal))).rejects.toMatchObject({ code: 'CLOSED' });
        expect(server.requests).toHaveLength(0);
    });

    describe.each(['unary', 'stream'] as const)('%s JSON response handling', mode => {
        async function receive(sut: ControlledTransport): Promise<unknown> {
            const req = request(new AbortController().signal);
            if (mode === 'unary') {
                return sut.unary(req);
            }
            const results: unknown[] = [];
            await sut.stream(req, { onResult: result => results.push(result) });
            expect(results).toHaveLength(1);
            return results[0];
        }

        it('returns the result and observes the JSON response once', async () => {
            const response = task('t-1', 'TASK_STATE_COMPLETED');
            const rawObserver = vi.fn();
            const sut = transport(new FakeServer().reply(json(response)), { rawObserver });
            expect(await receive(sut)).toEqual(response);
            expect(rawObserver).toHaveBeenCalledTimes(1);
            expect(rawObserver.mock.calls[0]?.[0]).toMatchObject({ phase: 'response', httpStatus: 200 });
        });

        it.each<[string, Reply, string]>([
            ['HTTP authentication error', http(401), 'AUTH_FAILED'],
            ['RPC error', rpcError(-32001, 'gone'), 'TASK_NOT_FOUND'],
            ['mismatched response id', () => new Response(JSON.stringify({ id: 'wrong', result: {} }),
                { headers: { 'content-type': 'application/json' } }), 'RPC_ID_MISMATCH'],
            ['malformed JSON', () => new Response('{',
                { headers: { 'content-type': 'application/json' } }), 'PROTOCOL_ERROR'],
        ])('preserves %s', async (_name, reply, code) => {
            await expect(receive(transport(new FakeServer().reply(reply)))).rejects.toMatchObject({
                code, operation: 'GET_TASK' });
        });
    });

    it('removes its abort listener from the session signal after every request', async () => {
        const server = new FakeServer();
        for (let i = 0; i < 12; i++) {
            server.reply(json(task('t-1', 'TASK_STATE_WORKING')));
        }
        server.reply(sse([statusUpdate('t-1', 'TASK_STATE_COMPLETED')]));
        const session = new AbortController();
        const live = abortListeners(session.signal);
        const sut = transport(server);
        for (let i = 0; i < 12; i++) {
            await sut.unary(request(session.signal));
        }
        await sut.stream(request(session.signal), { onResult: () => undefined });
        expect(live.size).toBe(0);
    });

    it('stops waiting for a hanging credential provider when the request times out', async () => {
        const server = new FakeServer();
        const session = new AbortController();
        const live = abortListeners(session.signal);
        const sut = transport(server, { unaryMs: 5, credentials: () => new Promise<string>(() => undefined) });
        await expect(sut.unary(request(session.signal))).rejects.toMatchObject({ code: 'REQUEST_TIMEOUT' });
        expect(server.requests).toHaveLength(0);
        expect(live.size).toBe(0);
    });

    it('stops waiting for a hanging credential provider when the session closes', async () => {
        const server = new FakeServer();
        const session = new AbortController();
        const sut = transport(server, { credentials: () => new Promise<string>(() => undefined) });
        const pending = sut.unary(request(session.signal));
        session.abort();
        await expect(pending).rejects.toMatchObject({ code: 'CLOSED' });
        expect(server.requests).toHaveLength(0);
    });
});
