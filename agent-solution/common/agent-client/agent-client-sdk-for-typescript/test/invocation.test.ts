/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import { gatewayClient, userInput as input, runtimeClient } from './helpers/client-fixtures.js';
import { FakeServer, hang, http, json, networkError, sse, statusUpdate, task } from './helpers/fake-server.js';

describe('BLOCKING', () => {
    it('sends the Java-compatible create request and settles on a terminal task', async () => {
        const server = new FakeServer().reply(json(task('t-1', 'TASK_STATE_COMPLETED', {
            artifacts: [{ artifactId: 'a', parts: [{ text: 'hello ' }, { text: 'world' }] }] })));
        const call = gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'agent-a', invocationId: 'inv-1',
            traceId: 't-1', attributes: { k: 'v' } });
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        expect(result.finalText).toBe('hello world');
        expect(result.acceptance).toBe('ACCEPTED');
        expect(result.callTreeAvailability).toBe('UNAVAILABLE_FOR_MODE');
        const request = server.requests[0];
        expect(request?.method).toBe('SendMessage');
        expect(request?.id).toBe('rpc-1');
        expect(request?.body).toBe(JSON.stringify({ jsonrpc: '2.0', id: 'rpc-1', method: 'SendMessage', params: {
            configuration: { returnImmediately: false },
            message: { role: 'ROLE_USER', messageId: 'inv-1', contextId: 'conv-1', parts: [{ text: 'hi' }] },
            metadata: { agentId: 'agent-a', attributes: { traceId: 't-1', k: 'v' } },
        } }));
    });

    it('polls GetTask after a non-terminal unary response', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_WORKING')),
            json(task('t-1', 'TASK_STATE_WORKING')),
            json(task('t-1', 'TASK_STATE_COMPLETED', { text: 'done' })),
        );
        const call = gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(1000);
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        expect(result.finalText).toBe('done');
        expect(server.calls('GetTask').map((r) => r.params)).toEqual([{ id: 't-1' }, { id: 't-1' }]);
    });
});

describe('user input', () => {
    it('settles on user input and continues with a new invocation', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { kind: 'user_input', toolCallId: 'ask-1',
                message: 'Which city?' } })),
            json(task('t-1', 'TASK_STATE_COMPLETED', { text: 'sunny' })),
        );
        const agent = gatewayClient(server);
        const first = await agent.invoke({ mode: 'BLOCKING', input: 'weather', agentId: 'a' }).result;
        expect(first.pending).toEqual({ kind: 'user_input', items: [{ pendingId: 'ask-1', prompt: 'Which city?' }] });
        const next = agent.continueInput({ relatedInvocationRef: first.invocationRef, answers: 'Paris',
            invocationId: 'inv-2' });
        const second = await next.result;
        expect(second.relatedInvocationRef).toBe(first.invocationRef);
        expect(second.taskState).toBe('COMPLETED');
        expect(server.requests[1]?.params.message).toEqual({ role: 'ROLE_USER', messageId: 'inv-2', taskId: 't-1',
            contextId: 'conv-1', parts: [{ text: 'Paris', metadata: { toolCallId: 'ask-1' } }] });
        expect(() => agent.continueInput({ relatedInvocationRef: first.invocationRef, answers: 'x' }))
            .toThrow(expect.objectContaining({ code: 'INVALID_CONTINUATION' }) as Error);
    });

    it('keeps the new continuation handle and releases the old one when maxHistoryInvocations is 1', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { kind: 'user_input', toolCallId: 'ask-1',
                message: 'Which city?' } })),
            json(task('t-1', 'TASK_STATE_COMPLETED', { text: 'sunny' })),
        );
        const agent = gatewayClient(server, { limits: { maxHistoryInvocations: 1 } });
        const first = await agent.invoke({ mode: 'BLOCKING', input: 'weather', agentId: 'a' }).result;
        const next = agent.continueInput({ relatedInvocationRef: first.invocationRef, answers: 'Paris' });
        await next.result;
        const refreshed = await agent.getInvocation(next.invocationRef);
        expect(refreshed.taskState).toBe('COMPLETED');
        expect(refreshed.finalText).toBe('sunny');
        await expect(agent.getInvocation(first.invocationRef))
            .rejects.toMatchObject({ code: 'INVOCATION_NOT_FOUND' });
    });
});

describe('ASYNC and host query', () => {
    it('settles on acceptance and refreshes through getInvocation', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_WORKING')),
            json(task('t-1', 'TASK_STATE_COMPLETED', { text: 'fin' })),
        );
        const agent = gatewayClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi', agentId: 'a' });
        const accepted = await call.result;
        expect(accepted.taskState).toBe('WORKING');
        expect(server.requests[0]?.params.configuration).toEqual({ returnImmediately: true });
        const refreshed = await agent.getInvocation(call.invocationRef);
        expect(refreshed.taskState).toBe('COMPLETED');
        expect(refreshed.finalText).toBe('fin');
        await expect(agent.getInvocation('nope')).rejects.toMatchObject({ code: 'INVOCATION_NOT_FOUND' });
    });
});

describe('single slot and close', () => {
    it('rejects a second invocation while one is active and closes cleanly', async () => {
        const server = new FakeServer().reply(hang());
        const agent = gatewayClient(server);
        const call = agent.invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        expect(() => agent.invoke({ mode: 'BLOCKING', input: 'again', agentId: 'a' }))
            .toThrow(expect.objectContaining({ code: 'CLIENT_BUSY' }) as Error);
        await vi.waitFor(() => expect(server.requests).toHaveLength(1));
        call.close();
        const result = await call.result;
        expect(result.observation).toBe('CLOSED');
        expect(server.requests[0]?.signal.aborted).toBe(true);
        agent.close();
        expect(() => agent.invoke({ mode: 'BLOCKING', input: 'x', agentId: 'a' }))
            .toThrow(expect.objectContaining({ code: 'CLOSED' }) as Error);
    });

    it('validates configuration', () => {
        const server = new FakeServer();
        expect(() => gatewayClient(server, { endpoint: { kind: 'GATEWAY', url: 'ftp://x' } }))
            .toThrow(expect.objectContaining({ code: 'INVALID_CONFIG' }) as Error);
        expect(() => gatewayClient(server, { conversationId: ' ' }))
            .toThrow(expect.objectContaining({ code: 'INVALID_CONFIG' }) as Error);
        expect(() => gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'x' }))
            .toThrow(expect.objectContaining({ code: 'INVALID_ARGUMENT' }) as Error);
    });

    it('sends a bearer token from the credential provider', async () => {
        const server = new FakeServer().reply(json(task('t-1', 'TASK_STATE_COMPLETED')));
        const operations: string[] = [];
        await gatewayClient(server, { credentials: ({ operation }) => {
            operations.push(operation);
            return 'tok';
        } }).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' }).result;
        expect(server.requests[0]?.headers.Authorization).toBe('Bearer tok');
        expect(operations).toEqual(['CREATE']);
    });
});

describe('separate acceptance and completion entry points', () => {
    it('ASYNC completion waits for host queries and does not alias the initial result', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_WORKING')),
            json(task('t', 'TASK_STATE_COMPLETED', { text: 'done' })));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        const completed = vi.fn();
        void call.completion().then(completed);
        expect(await call.accepted()).toEqual({ invocationRef: call.invocationRef, conversationId: 'conv-1',
            diagnosticTaskRef: 't' });
        expect(await call.result).toMatchObject({ taskState: 'WORKING' });
        expect(completed).not.toHaveBeenCalled();
        expect(server.requests).toHaveLength(1);
        await agent.getInvocation(call.invocationRef);
        expect(await call.completion()).toMatchObject({ taskState: 'COMPLETED', finalText: 'done' });
        expect(await call.result).toMatchObject({ taskState: 'WORKING' });
        expect(call.completion()).toBe(call.completion());
    });

    it('STREAMING accepted is available before the response ends', async () => {
        const server = new FakeServer().reply(sse([statusUpdate('t', 'TASK_STATE_WORKING')], { openEnded: true }));
        const call = runtimeClient(server).invoke({ mode: 'STREAMING', input: 'hi' });
        const resultSettled = vi.fn();
        void call.result.then(resultSettled);
        expect(await call.accepted()).toMatchObject({ diagnosticTaskRef: 't' });
        expect(resultSettled).not.toHaveBeenCalled();
        call.close();
        await expect(call.completion()).rejects.toMatchObject({ code: 'CLOSED' });
    });

    it('accepts a direct Message without inventing a task id', async () => {
        const call = runtimeClient(new FakeServer().reply(json({ messageId: 'm', role: 'ROLE_AGENT',
            parts: [{ text: 'done' }] }))).invoke({ mode: 'BLOCKING', input: 'hi' });
        expect(await call.accepted()).toEqual({ invocationRef: call.invocationRef, conversationId: 'conv-1' });
        expect(await call.completion()).toMatchObject({ taskState: 'COMPLETED', finalText: 'done' });
    });

    it('rejects optional waits on acceptance failure while preserving result', async () => {
        const call = runtimeClient(new FakeServer().reply(networkError())).invoke({ mode: 'BLOCKING', input: 'hi' });
        expect(await call.result).toMatchObject({ acceptance: 'UNKNOWN' });
        await expect(call.accepted()).rejects.toMatchObject({ code: 'ACCEPTANCE_UNKNOWN' });
        await expect(call.completion()).rejects.toMatchObject({ code: 'ACCEPTANCE_UNKNOWN' });
    });

    it('close after ASYNC acceptance rejects only the unfinished completion', async () => {
        const call = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_WORKING'))))
            .invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        call.close();
        await expect(call.accepted()).resolves.toMatchObject({ diagnosticTaskRef: 't' });
        await expect(call.completion()).rejects.toMatchObject({ code: 'CLOSED' });
        expect(await call.result).toMatchObject({ taskState: 'WORKING' });
    });

    it.each(['FAILED', 'CANCELED', 'REJECTED'])('resolves server terminal state %s as a task result', async state => {
        const call = runtimeClient(new FakeServer().reply(json(task('t', `TASK_STATE_${state}`))))
            .invoke({ mode: 'BLOCKING', input: 'hi' });
        await expect(call.completion()).resolves.toMatchObject({ taskState: state });
    });

    it('settles at user input and creates independent waits for the continuation', async () => {
        const agent = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: input })),
            json(task('t', 'TASK_STATE_COMPLETED'))));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
        expect(await call.completion()).toMatchObject({ pending: { kind: 'user_input' } });
        const next = agent.continueInput({ relatedInvocationRef: call.invocationRef, input: 'yes' });
        expect(await next.accepted()).toMatchObject({ invocationRef: next.invocationRef, diagnosticTaskRef: 't' });
        expect(await next.completion()).toMatchObject({ taskState: 'COMPLETED' });
        expect(await call.completion()).toMatchObject({ taskState: 'INPUT_REQUIRED' });
    });

    it('rejects ambiguous input/answers without consuming the waiting call', async () => {
        const agent = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: input })),
            json(task('t', 'TASK_STATE_COMPLETED'))));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
        await call.result;
        // @ts-expect-error Both properties are intentionally invalid at compile time and runtime.
        expect(() => agent.continueInput({ relatedInvocationRef: call.invocationRef, input: 'a', answers: 'b' }))
            .toThrow(expect.objectContaining({ code: 'INVALID_ARGUMENT' }));
        expect(await agent.continueInput({ relatedInvocationRef: call.invocationRef, input: 'yes' }).completion())
            .toMatchObject({ taskState: 'COMPLETED' });
    });
});

describe('issue505: query requires a Task association', () => {
    it('rejects query after failed creation but keeps the local snapshot readable', async () => {
        const server = new FakeServer().reply(http(400, { code: 'VALIDATION_FAILED' }));
        const agent = gatewayClient(server);
        const call = agent.invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await call.result;
        await expect(agent.getInvocation(call.invocationRef)).rejects.toMatchObject({ code: 'NO_TASK_ASSOCIATION' });
        expect(call.snapshot().error?.code).toBe('PROTOCOL_ERROR');
        await expect(agent.getInvocation('missing')).rejects.toMatchObject({ code: 'INVOCATION_NOT_FOUND' });
        expect(server.requests).toHaveLength(1);
    });

    it('prioritizes CLIENT_BUSY during creation before a Task is known', async () => {
        const server = new FakeServer().reply(hang());
        const agent = gatewayClient(server);
        const call = agent.invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        await expect(agent.getInvocation(call.invocationRef)).rejects.toMatchObject({ code: 'CLIENT_BUSY' });
        agent.close();
        await call.result;
        await expect(agent.getInvocation(call.invocationRef)).rejects.toMatchObject({ code: 'CLOSED' });
    });

    it('allows a successful Message without a Task, but cannot query it remotely', async () => {
        const server = new FakeServer().reply(json({ message: { messageId: 'reply-1', role: 'ROLE_AGENT',
            parts: [{ text: 'done' }] } }));
        const agent = gatewayClient(server);
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        expect((await call.completion()).taskState).toBe('COMPLETED');
        await expect(agent.getInvocation(call.invocationRef)).rejects.toMatchObject({ code: 'NO_TASK_ASSOCIATION' });
        expect(server.requests).toHaveLength(1);
    });

    it('keeps completed history with a known Task locally readable', async () => {
        const server = new FakeServer().reply(json(task('t-1', 'TASK_STATE_COMPLETED')),
            json(task('t-2', 'TASK_STATE_COMPLETED')));
        const agent = gatewayClient(server);
        const first = agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await first.result;
        await agent.invoke({ mode: 'BLOCKING', input: 'again', agentId: 'a' }).result;
        expect((await agent.getInvocation(first.invocationRef)).taskId).toBe('t-1');
        expect(server.requests).toHaveLength(2);
    });
});
