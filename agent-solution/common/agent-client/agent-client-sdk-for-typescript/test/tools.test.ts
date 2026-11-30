/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import type { ClientEvent, ToolExposurePolicy } from '../src/index.js';
import { frozenCopy } from '../src/platform/values.js';
import { effectivePolicy } from '../src/tools/exposure.js';
import { renderObservation } from '../src/tools/observation-text.js';
import { collect, gatewayClient, runtimeClient } from './helpers/client-fixtures.js';
import {
    clientTool, FakeServer, json, networkError, rpcError, sse, statusUpdate, task,
} from './helpers/fake-server.js';

describe('client tools', () => {
    it('serializes one result per item for both events and batch submission, including cached repeats', async () => {
        const pending = statusUpdate('t-1', 'TASK_STATE_INPUT_REQUIRED', undefined, { items: [
            clientTool('c1', 'echo', { value: 1 }), clientTool('c2', 'echo', { value: 2 }) ] });
        const server = new FakeServer().reply(sse([pending]), sse([pending]),
            sse([statusUpdate('t-1', 'TASK_STATE_COMPLETED')]));
        const agent = gatewayClient(server);
        const order: string[] = [];
        let running = 0;
        agent.registerTool({ toolId: 'echo', kind: 'OBSERVATION' }, async args => {
            expect(++running).toBe(1);
            expect(server.requests).toHaveLength(1);
            order.push(`start:${args.value}`);
            await Promise.resolve();
            order.push(`end:${args.value}`);
            running--;
            return { result: { value: args.value, text: '中文\n"quoted"' } };
        });
        const call = agent.invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a', toolExposure: { type: 'all' } });
        const results: { text: string; metadata: { toolCallId: string } }[] = [];
        call.events(event => {
            if (event.type === 'tool.result') results.push({ text: event.content, metadata: { toolCallId: event.toolCallId } });
        });
        expect((await call.result).taskState).toBe('COMPLETED');
        expect(order).toEqual(['start:1', 'end:1', 'start:2', 'end:2']);
        expect(server.requests).toHaveLength(3);
        expect(results).toHaveLength(4);
        expect(server.requests[1]?.params.message.parts).toEqual(results.slice(0, 2));
        expect(server.requests[2]?.params.message.parts).toEqual(results.slice(2));
        expect(results.slice(2)).toEqual(results.slice(0, 2));
        agent.close();
    });

    it('runs declared tools serially and submits targeted results in one request', async () => {
        const server = new FakeServer().reply(
            sse([statusUpdate('t-1', 'TASK_STATE_INPUT_REQUIRED', undefined, { items: [
                clientTool('c1', 'lookup', { q: 'a' }), clientTool('c2', 'missing') ] })]),
            sse([statusUpdate('t-1', 'TASK_STATE_COMPLETED', 'all done')]),
        );
        const agent = gatewayClient(server);
        const order: string[] = [];
        agent.registerTool({ toolId: 'lookup', kind: 'OBSERVATION', description: 'find', required: ['q'] },
            async (args) => {
                order.push(`lookup:${String(args.q)}`);
                return { result: { found: true } };
            });
        agent.setToolExposure({ type: 'all' });
        const result = await agent.invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' }).result;
        expect(result.taskState).toBe('COMPLETED');
        expect(order).toEqual(['lookup:a']);
        const create = server.requests[0];
        expect(create?.params.metadata.clientTools).toEqual([
            { name: 'lookup', description: 'find', inputSchema: { type: 'object' } }]);
        const submit = server.requests[1];
        expect(submit?.params.message.taskId).toBe('t-1');
        expect(submit?.params.message.messageId).toMatch(/^msg-/);
        expect(submit?.params.message.parts).toEqual([
            { text: '{"toolCallId":"c1","status":"ok","result":{"found":true}}', metadata: { toolCallId: 'c1' } },
            { text: '{"toolCallId":"c2","status":"rejected","errorCode":"tool_not_declared",'
                + '"message":"tool not in the ToolView declared for this invocation: missing"}',
            metadata: { toolCallId: 'c2' } },
        ]);
        expect(agent.toolRecords().map((r) => [r.toolCallId, r.status, r.delivery])).toEqual([
            ['c1', 'OK', 'SENT'], ['c2', 'REJECTED', 'SENT']]);
    });

    it('verifies an uncertain submission and resends it once with the same message', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'echo') })),
            networkError(),
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'echo') })),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const agent = gatewayClient(server);
        let runs = 0;
        agent.registerTool({ toolId: 'echo', kind: 'OBSERVATION' }, () => {
            runs++;
            return { result: 'x' };
        });
        const result = await agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a',
            toolExposure: { type: 'all' } }).result;
        expect(result.taskState).toBe('COMPLETED');
        expect(runs).toBe(1);
        const sends = server.calls('SendMessage');
        expect(sends).toHaveLength(3);
        expect(sends[2]?.params).toEqual(sends[1]?.params);
    });

    it('does not resubmit after CONTINUATION_REJECTED when the same tools are still pending', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'echo') })),
            rpcError(-32051, 'REMOTE_TOOL_INPUT_TARGET mismatch', { code: 'CONTINUATION_FAILED' }),
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'echo') })),
        );
        const agent = gatewayClient(server);
        agent.registerTool({ toolId: 'echo', kind: 'OBSERVATION' }, () => ({ result: 'x' }));
        const result = await agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a',
            toolExposure: { type: 'all' } }).result;
        expect(result.observation).toBe('INTERRUPTED');
        expect(result.error?.code).toBe('CONTINUATION_REJECTED');
        expect(server.remaining()).toBe(0);
    });

    it('times out a slow tool and records the late completion', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'slow') })),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const agent = gatewayClient(server);
        agent.registerTool({ toolId: 'slow', kind: 'OBSERVATION', timeoutMs: 100 },
            () => new Promise((resolve) => setTimeout(() => resolve({ result: 1 }), 500)));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a', toolExposure: { type: 'all' } });
        await vi.advanceTimersByTimeAsync(1000);
        await call.result;
        expect(server.requests[1]?.params.message.parts[0].text)
            .toBe('{"toolCallId":"c1","status":"timeout","errorCode":"timeout","message":"tool timed out after 100ms"}');
        expect(agent.toolRecords()[0]?.lateCompletion).toBe('OK');
    });
});

describe('cooperative approval cancellation', () => {
    it.each(['call', 'client'] as const)('%s.close aborts the approval context and never starts the handler',
        async target => {
            let signal: AbortSignal | undefined;
            let release: (value: { approved: boolean }) => void = () => undefined;
            const handler = vi.fn(() => ({ result: 'ok' }));
            const agent = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
                interrupt: clientTool('c', 'action'),
            }))), { governance: { approvalProvider: (_req, _desc, ctx) => {
                signal = ctx.signal;
                return new Promise(resolve => { release = resolve; });
            } } });
            agent.registerTool({ toolId: 'action', kind: 'ACTION' }, handler);
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
            await vi.waitFor(() => expect(signal).toBeDefined());
            if (target === 'call') { call.close(); } else { agent.close(); }
            expect(signal?.aborted).toBe(true);
            expect(await call.result).toMatchObject({ observation: 'CLOSED' });
            release({ approved: true });
            await Promise.resolve();
            expect(handler).not.toHaveBeenCalled();
        });
});

describe('tool failure records and wire results', () => {
    it.each([
        ['rejected', 'REJECTED', 'permission_denied', 'blocked'],
        ['error', 'ERROR', 'tool_execution_error', 'handler failed'],
        ['timeout', 'TIMEOUT', 'timeout', 'tool timed out after 10ms'],
    ] as const)('keeps %s status, message and field order consistent', async (status, recordStatus, errorCode, message) => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: clientTool('c', 'tool'),
        })), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { governance: { policyGuard: () => status === 'rejected'
            ? { allowed: false, reason: 'blocked' } : { allowed: true } } });
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION', timeoutMs: 10 }, () => {
            if (status === 'error') { throw new Error('handler failed'); }
            return new Promise(() => undefined);
        });
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        const events: ClientEvent[] = [];
        call.events(collect(events));
        await vi.advanceTimersByTimeAsync(10);
        expect(await call.completion()).toMatchObject({ taskState: 'COMPLETED' });
        const text = JSON.stringify({ toolCallId: 'c', status, errorCode, message });
        expect(server.requests[1]?.params.message.parts).toEqual([{ text, metadata: { toolCallId: 'c' } }]);
        expect(agent.toolRecords(call.invocationRef)).toMatchObject([
            { status: recordStatus, errorCode, message, delivery: 'SENT' },
        ]);
        expect(events.filter(event => event.type === 'tool.result')).toMatchObject([
            { toolCallId: 'c', content: text },
        ]);
        agent.close();
    });
});

describe('Java-style registry and conversation exposure', () => {
    it('shares the same registry and preserves the bound conversation', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: clientTool('c', 'weather'),
        })), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server);
        const tools = agent.tools();
        const handler = vi.fn(() => ({ result: 'sunny' }));
        expect(tools).toBe(agent.tools());
        tools.register({ toolId: 'weather', kind: 'OBSERVATION' }, handler);
        expect(agent.unregisterTool('weather')).toBe(true);
        agent.registerTool({ toolId: 'weather', kind: 'OBSERVATION' }, handler);
        agent.exposeInConversation(agent.conversationId, { type: 'all' });
        expect(() => agent.exposeInConversation('other', { type: 'all' }))
            .toThrow(expect.objectContaining({ code: 'INVALID_ARGUMENT' }));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
        expect(call.conversationId).toBe(agent.conversationId);
        expect(await call.completion()).toMatchObject({ taskState: 'COMPLETED' });
        expect(handler).toHaveBeenCalledTimes(1);
        expect(server.requests[0]?.body).toContain('weather');
        expect(tools.unregister('weather')).toBe(true);
        agent.close();
        expect(() => tools.register({ toolId: 'weather', kind: 'OBSERVATION' }, handler))
            .toThrow(expect.objectContaining({ code: 'CLOSED' }));
        expect(() => agent.tools()).toThrow(expect.objectContaining({ code: 'CLOSED' }));
    });
});

describe('safe JSON copies', () => {
    it('preserves special own keys without altering any prototype', () => {
        const original = JSON.parse('{"__proto__":{"dryRun":true},"constructor":{"prototype":1},"nested":{"__proto__":{"admin":true}}}');
        const copy = frozenCopy(original);
        expect(Object.getPrototypeOf(copy)).toBe(Object.prototype);
        expect(Object.getPrototypeOf(copy.nested)).toBe(Object.prototype);
        expect(copy.dryRun).toBeUndefined();
        expect(copy.nested.admin).toBeUndefined();
        expect(Object.keys(copy)).toContain('__proto__');
        expect(JSON.stringify(copy)).toBe(JSON.stringify(original));
        expect(Object.isFrozen(copy.__proto__)).toBe(true);
        expect(Object.isFrozen(copy.nested)).toBe(true);
    });

    it('passes safe parameter copies to policy, approval and the actual handler', async () => {
        const args = JSON.parse('{"__proto__":{"dryRun":true},"path":"/etc"}');
        const seen: unknown[] = [];
        const agent = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: clientTool('c', 'action', args),
        })), json(task('t', 'TASK_STATE_COMPLETED'))), { governance: {
            policyGuard: request => { seen.push(request.arguments); return { allowed: true }; },
            approvalProvider: async request => { seen.push(request.arguments); return { approved: true }; },
        } });
        agent.registerTool({ toolId: 'action', kind: 'ACTION' }, parameters => {
            seen.push(parameters); return { result: 'ok' };
        });
        await agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } }).completion();
        expect(seen).toHaveLength(3);
        for (const value of seen) {
            expect(Object.getPrototypeOf(value)).toBe(Object.prototype);
            expect((value as Record<string, unknown>).dryRun).toBeUndefined();
            expect(JSON.stringify(value)).toBe(JSON.stringify(args));
        }
    });
});

describe('issue502: expired tool exposure', () => {
    it.each(['session', 'invocation', 'session-earlier', 'invocation-earlier'] as const)(
        'retains expiry for %s without advertising or executing the tool', async scope => {
            const server = new FakeServer().reply(json(task('t-1', 'TASK_STATE_INPUT_REQUIRED',
                { interrupt: clientTool('c1', 'tool') })), json(task('t-1', 'TASK_STATE_COMPLETED')));
            const approval = vi.fn(async () => ({ approved: true }));
            const handler = vi.fn(() => ({ result: 'must not run' }));
            const agent = gatewayClient(server, { governance: { approvalProvider: approval } });
            agent.registerTool({ toolId: 'tool', kind: 'ACTION' }, handler);
            const expired: ToolExposurePolicy = { type: 'allow', toolIds: ['tool'], expiresAt: Date.now() - 10000 };
            const future: ToolExposurePolicy = { type: 'all', expiresAt: Date.now() + 60000 };
            if (scope === 'session' || scope === 'session-earlier') agent.setToolExposure(expired);
            if (scope === 'invocation-earlier') agent.setToolExposure(future);
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a',
                toolExposure: scope === 'session' ? undefined : scope === 'session-earlier' ? future : expired });
            expect((await call.result).taskState).toBe('COMPLETED');
            expect(server.requests[0]?.params.metadata.clientTools ?? []).toEqual([]);
            expect(JSON.parse(server.requests[1]?.params.message.parts[0].text)).toMatchObject({
                toolCallId: 'c1', status: 'rejected', errorCode: 'context_expired' });
            expect(agent.toolRecords()[0]).toMatchObject({ status: 'REJECTED', errorCode: 'context_expired' });
            expect(approval).not.toHaveBeenCalled();
            expect(handler).not.toHaveBeenCalled();
        });
});

describe('observation text', () => {
    it('renders keys in Java order', () => {
        expect(renderObservation({ message: 'm', errorCode: 'e', status: 'error', toolCallId: 'c' }))
            .toBe('{"toolCallId":"c","status":"error","errorCode":"e","message":"m"}');
        const cyclic: Record<string, unknown> = {};
        cyclic.self = cyclic;
        expect(renderObservation({ toolCallId: 'c', status: 'ok', result: cyclic }))
            .toBe('{"toolCallId":"c","status":"error","errorCode":"tool_execution_error",'
                + '"message":"result not serializable"}');
    });
});

describe('tool exposure', () => {
    it('combines two levels with AND and the earliest expiry', () => {
        const policy = effectivePolicy({ type: 'allExcept', toolIds: ['b'], expiresAt: 50 },
            { type: 'allow', toolIds: ['a', 'b'], expiresAt: 10 });
        expect(['a', 'b', 'c'].map((id) => policy.isExposed(id))).toEqual([true, false, false]);
        expect(policy.expiresAt).toBe(10);
        expect(effectivePolicy(undefined, undefined).isExposed('a')).toBe(false);
    });
});
