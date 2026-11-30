/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { runtimeClient } from './helpers/client-fixtures.js';
import { describe, expect, it, vi } from 'vitest';
import type { AgentClientOptions } from '../src/index.js';
import { clientTool, FakeServer, json, networkError, task } from './helpers/fake-server.js';

function client(server: FakeServer, limits?: AgentClientOptions['limits']) {
    return runtimeClient(server, { limits });
}

function pending(id = 'c1') {
    return task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool(id, 'echo') });
}

function register(agent: ReturnType<typeof client>) {
    const handler = vi.fn(() => ({ result: 'ok' }));
    agent.registerTool({ toolId: 'echo', kind: 'OBSERVATION', description: 'echo' }, handler);
    agent.setToolExposure({ type: 'all' });
    return handler;
}

describe('optional Task tool round limit', () => {
    it.each(['BLOCKING', 'STREAMING', 'ASYNC'] as const)(
        'bounds cached-result loops in %s and cannot be bypassed by querying', async (mode) => {
            const server = new FakeServer().reply(json(pending()), json(pending()), json(pending()), json(pending()));
            const agent = client(server, { maxToolRoundsPerTask: 2 });
            const handler = register(agent);
            try {
                const call = agent.invoke({ mode, input: 'hi' });
                await expect(call.completion()).rejects.toMatchObject({ code: 'RESOURCE_LIMIT',
                    invocationRef: call.invocationRef });
                expect(call.snapshot()).toMatchObject({ taskState: 'INPUT_REQUIRED', observation: 'ENDED',
                    pending: { kind: 'client_tool' } });
                expect(handler).toHaveBeenCalledTimes(1);
                expect(server.requests).toHaveLength(3); // create + two result batches
                expect((await agent.getInvocation(call.invocationRef)).observation).toBe('ENDED');
                expect(server.requests).toHaveLength(4); // only the explicit GetTask
                expect(handler).toHaveBeenCalledTimes(1);
            } finally { agent.close(); }
        });

    it('stops before executing new tool IDs and starts a fresh budget for a new Task', async () => {
        const server = new FakeServer().reply(json(pending()), json(pending('c2')), json(pending('c3')),
            json(task('next', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('n1', 'echo') })),
            json(task('next', 'TASK_STATE_COMPLETED')));
        const agent = client(server, { maxToolRoundsPerTask: 2 });
        const handler = register(agent);
        try {
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
            await expect(call.completion()).rejects.toMatchObject({ code: 'RESOURCE_LIMIT' });
            expect(handler).toHaveBeenCalledTimes(2);
            expect(agent.toolRecords().map(r => r.toolCallId)).toEqual(['c1', 'c2']);
            call.close();
            expect((await agent.invoke({ mode: 'BLOCKING', input: 'next' }).completion()).taskState).toBe('COMPLETED');
            expect(handler).toHaveBeenCalledTimes(3);
        } finally { agent.close(); }
    });

    it('inherits the budget through user-input continuation', async () => {
        const server = new FakeServer().reply(json(pending()), json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { kind: 'user_input', toolCallId: 'ask', prompt: 'Which city?' } })), json(pending('c2')));
        const agent = client(server, { maxToolRoundsPerTask: 1 });
        const handler = register(agent);
        try {
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
            const first = await call.completion();
            expect(first.pending?.kind).toBe('user_input');
            const next = agent.continueInput({ relatedInvocationRef: call.invocationRef, input: 'Paris' });
            await expect(next.completion()).rejects.toMatchObject({ code: 'RESOURCE_LIMIT' });
            expect(handler).toHaveBeenCalledTimes(1);
            expect(server.requests).toHaveLength(3);
        } finally { agent.close(); }
    });

    it('counts one batch for multiple tools and does not charge an uncertain submission resend', async () => {
        const waiting = task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { items: [
            clientTool('c1', 'echo'), clientTool('c2', 'echo') ] } });
        const server = new FakeServer().reply(json(waiting), networkError(), json(waiting),
            json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = client(server, { maxToolRoundsPerTask: 1 });
        const handler = register(agent);
        try {
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
            expect((await call.completion()).taskState).toBe('COMPLETED');
            expect(handler).toHaveBeenCalledTimes(2);
            expect(server.requests.map(r => r.method)).toEqual(['SendMessage', 'SendMessage', 'GetTask', 'SendMessage']);
            expect(server.requests[1]?.params).toEqual(server.requests[3]?.params);
        } finally { agent.close(); }
    });

    it.each([undefined, 0])('keeps Java-compatible unlimited rounds when configured as %s', async (limit) => {
        const server = new FakeServer().reply(json(pending()), json(pending()), json(pending()),
            json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = client(server, undefined === limit ? undefined : { maxToolRoundsPerTask: limit });
        const handler = register(agent);
        try {
            expect((await agent.invoke({ mode: 'BLOCKING', input: 'hi' }).completion()).taskState).toBe('COMPLETED');
            expect(handler).toHaveBeenCalledTimes(1);
            expect(server.requests).toHaveLength(4);
        } finally { agent.close(); }
    });

    it.each([-1, 1.5, Infinity, NaN, Number.MAX_SAFE_INTEGER + 1])('rejects invalid limit %s', (limit) => {
        expect(() => client(new FakeServer(), { maxToolRoundsPerTask: limit }))
            .toThrow(expect.objectContaining({ code: 'INVALID_CONFIG' }));
    });
});
