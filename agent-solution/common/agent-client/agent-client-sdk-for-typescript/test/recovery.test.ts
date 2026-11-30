/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import { delayForFailure } from '../src/core/recovery.js';
import type { ClientEvent } from '../src/index.js';
import { collect, gatewayClient } from './helpers/client-fixtures.js';
import {
    artifactUpdate, FakeServer, http, json, networkError, rpcError, sse, statusUpdate, task,
} from './helpers/fake-server.js';

describe('create resend', () => {
    it('resends the same params to the Gateway with backoff, using a fresh envelope id', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(http(503), networkError(),
            json(task('t-1', 'TASK_STATE_COMPLETED')));
        const call = gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(199);
        expect(server.requests).toHaveLength(1);
        await vi.advanceTimersByTimeAsync(1);
        expect(server.requests).toHaveLength(2);
        await vi.advanceTimersByTimeAsync(400);
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        const [first, second, third] = server.requests;
        expect(second?.params).toEqual(first?.params);
        expect(third?.params).toEqual(first?.params);
        expect(new Set(server.requests.map((r) => r.id)).size).toBe(3);
    });

    it('reports acceptance unknown on Runtime without resending', async () => {
        const server = new FakeServer().reply(networkError());
        const call = gatewayClient(server, { endpoint: { kind: 'RUNTIME', url: 'http://rt.local/a2a' } })
            .invoke({ mode: 'BLOCKING', input: 'hi' });
        const result = await call.result;
        expect(result.acceptance).toBe('UNKNOWN');
        expect(result.error?.code).toBe('ACCEPTANCE_UNKNOWN');
        expect(server.requests).toHaveLength(1);
        expect(server.requests[0]?.params.metadata).toEqual({});
    });

    it('stops on a definite auth failure', async () => {
        const server = new FakeServer().reply(http(401, { code: 'UNAUTHORIZED', message: 'no', traceId: 'x' }));
        const result = await gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' }).result;
        expect(result.observation).toBe('INTERRUPTED');
        expect(result.error?.code).toBe('AUTH_FAILED');
    });
});

describe('STREAMING', () => {
    it('emits outputs and builds the final text', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('t-1', 'TASK_STATE_WORKING'),
            artifactUpdate('t-1', { artifactId: 'r', parts: [{ text: 'Hel' }] }),
            artifactUpdate('t-1', { artifactId: 'r', parts: [{ text: 'lo' }] }, true, true),
            statusUpdate('t-1', 'TASK_STATE_COMPLETED'),
        ]));
        const events: ClientEvent[] = [];
        const call = gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        call.events(collect(events));
        const result = await call.result;
        await Promise.resolve();
        expect(server.requests[0]?.method).toBe('SendStreamingMessage');
        expect(server.requests[0]?.params.configuration).toBeUndefined();
        expect(result.finalText).toBe('Hello');
        expect(result.outputCompleteness).toBe('FULL_OBSERVED');
        const outputs = events.filter((e) => 'output' === e.type).map((e) => ('output' === e.type ? e.text : ''));
        expect(outputs).toEqual(['Hel', 'lo']);
        expect(events.map((e) => e.type)).toContain('terminal');
        const seqs = events.map((e) => e.seq);
        expect([...seqs].sort((a, b) => a - b)).toEqual(seqs);
    });

    it('recovers a dropped stream with SubscribeToTask and marks output partial', async () => {
        const server = new FakeServer().reply(
            sse([statusUpdate('t-1', 'TASK_STATE_WORKING')], { failAfter: true }),
            sse([statusUpdate('t-1', 'TASK_STATE_COMPLETED', 'ok')]),
        );
        const result = await gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' }).result;
        expect(result.taskState).toBe('COMPLETED');
        expect(result.outputCompleteness).toBe('PARTIAL');
        expect(server.calls('SubscribeToTask')[0]?.params).toEqual({ id: 't-1' });
    });

    it('falls back to GetTask when subscription is unavailable', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(
            sse([statusUpdate('t-1', 'TASK_STATE_WORKING')]),
            rpcError(-32052, 'stream not available', { code: 'STREAM_NOT_AVAILABLE', retryable: true }),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const call = gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(10);
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        expect(server.requests.map((r) => r.method)).toEqual(['SendStreamingMessage', 'SubscribeToTask', 'GetTask']);
    });

    it('builds a call tree from agentEvent artifacts', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('t-1', 'TASK_STATE_WORKING'),
            artifactUpdate('t-1', { artifactId: 'd1', parts: [{ data: { intent: 'search' } }], metadata: { agentEvent: {
                type: 'delegation', source: { agentId: 'root', taskId: 't-1' },
                target: { agentId: 'child', taskId: 'c-1' } } } }),
            artifactUpdate('t-1', { artifactId: 'o1', parts: [{ text: 'child says' }], metadata: { agentEvent: {
                type: 'output', source: { agentId: 'child', taskId: 'c-1' } } } }),
            statusUpdate('t-1', 'TASK_STATE_COMPLETED'),
        ]));
        const call = gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        const trees: unknown[] = [];
        call.callTree((tree) => trees.push(tree));
        const result = await call.result;
        expect(result.callTreeAvailability).toBe('AVAILABLE');
        const last = trees[trees.length - 1] as { root: { children: { key: { taskId: string } }[] } };
        expect(last.root.children[0]?.key.taskId).toBe('c-1');
        expect(result.finalText).toBeUndefined();
    });
});

const empty = () => new Response(null, { status: 200 });

describe('issue501: empty streaming responses', () => {
    it.each(['missing', 'sse'] as const)('retries an empty %s response and accepts cached JSON', async mime => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(() => new Response(null, { status: 200,
            headers: mime === 'sse' ? { 'content-type': 'text/event-stream' } : {} }),
        json(task('t-1', 'TASK_STATE_COMPLETED')));
        const call = gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(2000);
        expect((await call.completion()).taskState).toBe('COMPLETED');
        expect(server.requests).toHaveLength(2);
        expect(server.requests[1]?.params).toEqual(server.requests[0]?.params);
        expect(server.requests[1]?.id).not.toBe(server.requests[0]?.id);
    });

    it.each(['GATEWAY', 'RUNTIME'] as const)('bounds unknown creation at %s', async kind => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(empty, empty, empty, empty);
        const call = gatewayClient(server, { endpoint: { kind, url: 'http://server.local/' } })
            .invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(2000);
        expect(await call.result).toMatchObject({ acceptance: 'UNKNOWN', error: { code: 'ACCEPTANCE_UNKNOWN' } });
        expect(server.requests).toHaveLength(kind === 'GATEWAY' ? 4 : 1);
        expect(new Set(server.requests.map(r => r.params.message.messageId)).size).toBe(1);
    });

    it('reconciles an empty subscription against the known Task', async () => {
        const server = new FakeServer().reply(sse([statusUpdate('t-1', 'TASK_STATE_WORKING')]), empty,
            json(task('t-1', 'TASK_STATE_COMPLETED')));
        const result = await gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' }).result;
        expect(result.taskState).toBe('COMPLETED');
        expect(server.requests.map(r => r.method)).toEqual(['SendStreamingMessage', 'SubscribeToTask', 'GetTask']);
    });

    it('does not retry a nonempty unsupported response', async () => {
        const server = new FakeServer().reply(() => new Response('<html>bad proxy</html>',
            { headers: { 'content-type': 'text/html' } }));
        const result = await gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' }).result;
        expect(result.error).toMatchObject({ code: 'PROTOCOL_ERROR', retryable: false });
        expect(server.requests).toHaveLength(1);
    });
});

describe('issue503: rate limit error surface', () => {
    it.each(['BLOCKING', 'STREAMING', 'ASYNC'] as const)('preserves 429 after bounded %s retries', async mode => {
        vi.useFakeTimers();
        const limited = http(429, { code: 'RATE_LIMITED' });
        const server = new FakeServer().reply(limited, limited, limited, limited);
        const call = gatewayClient(server).invoke({ mode, input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(2000);
        const result = await call.result;
        expect(result).toMatchObject({ acceptance: 'PENDING', observation: 'ENDED',
            error: { code: 'RATE_LIMITED', category: 'TRANSPORT', serverCode: 'RATE_LIMITED',
                retryable: true, httpStatus: 429, operation: 'CREATE' } });
        await expect(call.accepted()).rejects.toMatchObject({ code: 'RATE_LIMITED' });
        await expect(call.completion()).rejects.toMatchObject({ code: 'RATE_LIMITED' });
        expect(server.requests).toHaveLength(4);
        expect(server.requests.every(r => JSON.stringify(r.params) === JSON.stringify(server.requests[0]?.params))).toBe(true);
    });

    it('does not resend Runtime creation on 429', async () => {
        const server = new FakeServer().reply(http(429, { code: 'RATE_LIMITED' }));
        const result = await gatewayClient(server, { endpoint: { kind: 'RUNTIME', url: 'http://rt.local/' } })
            .invoke({ mode: 'BLOCKING', input: 'hi' }).result;
        expect(result).toMatchObject({ acceptance: 'PENDING', error: { code: 'RATE_LIMITED', retryable: true } });
        expect(server.requests).toHaveLength(1);
    });

    it('does not let later rate limits erase an earlier uncertain attempt', async () => {
        vi.useFakeTimers();
        const limited = http(429, { code: 'RATE_LIMITED' });
        const server = new FakeServer().reply(networkError(), limited, limited, limited);
        const call = gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(2000);
        expect(await call.result).toMatchObject({ acceptance: 'UNKNOWN', error: { code: 'RATE_LIMITED' } });
    });
});

describe('issue504: streaming unavailable is operation-specific', () => {
    it.each([false, true])('rejects unsupported creation even with server retryable=%s', async retryable => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(rpcError(-32052, 'stream unavailable',
            { code: 'STREAM_NOT_AVAILABLE', retryable }));
        const call = gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(2000);
        expect((await call.result).error).toMatchObject({ code: 'STREAMING_NOT_SUPPORTED', retryable: false,
            serverCode: 'STREAM_NOT_AVAILABLE', operation: 'CREATE' });
        expect(server.requests).toHaveLength(1);
    });

    it('still reconciles a subscription rejected with retryable=false', async () => {
        const server = new FakeServer().reply(sse([statusUpdate('t-1', 'TASK_STATE_WORKING')]),
            rpcError(-32052, 'stream unavailable', { code: 'STREAM_NOT_AVAILABLE', retryable: false }),
            json(task('t-1', 'TASK_STATE_COMPLETED')));
        expect((await gatewayClient(server).invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' }).result).taskState)
            .toBe('COMPLETED');
        expect(server.requests.map(r => r.method)).toEqual(['SendStreamingMessage', 'SubscribeToTask', 'GetTask']);
    });
});

const RETRY = { initialDelayMs: 200, maxDelayMs: 800, multiplier: 2, jitter: 0, maxConsecutiveFailures: 3,
    maxKnownTaskRecoveryAttempts: 6 };

describe('RetryPolicy.delayForFailure port', () => {
    it('matches the Java defaults', () => {
        expect([1, 2, 3, 4].map((n) => delayForFailure(RETRY, n))).toEqual([200, 400, 800, 800]);
    });

    it('applies jitter within bounds', () => {
        const jittered = { ...RETRY, jitter: 0.5 };
        expect(delayForFailure(jittered, 1, () => 0)).toBe(100);
        expect(delayForFailure(jittered, 1, () => 0.999)).toBeLessThanOrEqual(800);
    });
});
