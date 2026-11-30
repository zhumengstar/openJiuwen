/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import type { ClientEvent } from '../src/index.js';
import { ToolLedger } from '../src/tools/ledger.js';
import { collect, runtimeClient } from './helpers/client-fixtures.js';
import { clientTool, FakeServer, json, task } from './helpers/fake-server.js';

describe('bounded tool results and ledger lifetime', () => {
    it('keeps the cumulative result budget across a user-input continuation', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'tool') })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { kind: 'user_input', toolCallId: 'p' } })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c2', 'tool') })),
            json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { limits: { maxHistoryInvocations: 1, maxToolResultBytesPerTask: 4 } });
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, () => ({ result: 'ok' }));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        await call.completion();
        await agent.continueInput({ relatedInvocationRef: call.invocationRef, input: 'yes' }).completion();
        expect(server.requests[3]?.body).toContain('resource_limit');
    });

    it('closes pending approval records and never executes after a late approval', async () => {
        let approve: ((value: { approved: boolean }) => void) | undefined;
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })));
        const agent = runtimeClient(server, { governance: { approvalProvider: () => new Promise(resolve => { approve = resolve; }) } });
        const handler = vi.fn(() => ({ result: 'ok' }));
        agent.registerTool({ toolId: 'tool', kind: 'ACTION' }, handler);
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        await vi.waitFor(() => expect(approve).toBeDefined());
        call.close();
        expect(agent.toolRecords()[0]).toMatchObject({ status: 'ERROR', delivery: 'STOPPED' });
        approve?.({ approved: true });
        await Promise.resolve();
        expect(handler).not.toHaveBeenCalled();
        expect(server.requests).toHaveLength(1);
    });

    it('does not recreate a ledger when a policy callback closes the client synchronously', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })));
        const approval = vi.fn(async () => ({ approved: true }));
        const agent = runtimeClient(server, { governance: { policyGuard: () => {
            agent.close(); return { allowed: true };
        }, approvalProvider: approval } });
        agent.registerTool({ toolId: 'tool', kind: 'ACTION' }, () => ({ result: 'ok' }));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        expect(await call.result).toMatchObject({ observation: 'CLOSED' });
        expect(agent.toolRecords()).toHaveLength(0);
        expect(approval).not.toHaveBeenCalled();
    });

    it.each([{ result: 'x'.repeat(40) }, { resultRef: 'x'.repeat(40) }, { result: { a: '1234', b: '5678' } }])(
        'rejects an oversized result or reference without truncating or submitting its payload', async value => {
            const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
                interrupt: clientTool('c', 'tool'),
            })), json(task('t', 'TASK_STATE_COMPLETED')));
            const agent = runtimeClient(server, { limits: { maxToolResultBytes: 16 } });
            agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, () => value);
            await agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } }).completion();
            expect(agent.toolRecords()[0]).toMatchObject({ status: 'REJECTED', errorCode: 'resource_limit', delivery: 'SENT' });
            expect(server.requests[1]?.body).toContain('resource_limit');
            expect(server.requests[1]?.body).not.toContain('xxxx');
            expect(server.requests[1]?.body).not.toContain('1234');
        });

    it('counts UTF-8 bytes across rounds but does not recharge or execute a repeated tool call', async () => {
        const server = new FakeServer().reply(
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'tool') })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c1', 'tool') })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c2', 'tool') })),
            json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { limits: { maxToolResultBytes: 8, maxToolResultBytesPerTask: 8 } });
        const handler = vi.fn(() => ({ result: '你好' })); // 8 bytes including JSON quotes.
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, handler);
        await agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } }).completion();
        expect(handler).toHaveBeenCalledTimes(2);
        expect(server.requests[1]?.body).toContain('你好');
        expect(server.requests[2]?.body).toContain('你好');
        expect(server.requests[3]?.body).toContain('resource_limit');
    });

    it('emits rejection for a record-cap overflow without growing the ledger', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { items: [clientTool('c1', 'tool'), clientTool('c2', 'tool')] },
        })), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { limits: { maxToolRecordsPerTask: 1 } });
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, () => ({ result: 'ok' }));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        const events: ClientEvent[] = [];
        call.events(collect(events));
        await call.completion();
        expect(agent.toolRecords()).toHaveLength(1);
        expect(events.filter(event => event.type === 'tool.execution' && event.record.toolCallId === 'c2'))
            .toMatchObject([{ record: { status: 'REJECTED', errorCode: 'resource_limit' } }]);
    });

    it('prunes completed Task records with their last history handle and clears them on client close', async () => {
        const server = new FakeServer();
        for (let i = 0; i < 3; i++) {
            server.reply(json(task(`t${i}`, 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })),
                json(task(`t${i}`, 'TASK_STATE_COMPLETED')));
        }
        const agent = runtimeClient(server, { limits: { maxHistoryInvocations: 1 } });
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, () => ({ result: 'ok' }));
        for (let i = 0; i < 3; i++) {
            const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
            await call.completion();
            expect(agent.toolRecords()).toMatchObject([{ invocationRef: call.invocationRef }]);
        }
        agent.close();
        expect(agent.toolRecords()).toHaveLength(0);
    });

    it('retains deduplication through continuation even when the original handle is pruned', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { kind: 'user_input', toolCallId: 'p' } })),
            json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })),
            json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { limits: { maxHistoryInvocations: 1 } });
        const handler = vi.fn(() => ({ result: 'ok' }));
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, handler);
        const first = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        await first.completion();
        await agent.continueInput({ relatedInvocationRef: first.invocationRef, input: 'yes' }).completion();
        expect(handler).toHaveBeenCalledTimes(1);
        expect(server.requests[3]?.body).toContain('ok');
    });

    it.each(['call', 'client'] as const)('%s close retires execution without late ledger resurrection', async target => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: clientTool('c', 'tool') })));
        const agent = runtimeClient(server);
        let resolve: ((value: { result: string }) => void) | undefined;
        agent.registerTool({ toolId: 'tool', kind: 'OBSERVATION' }, () => new Promise(done => { resolve = done; }));
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', toolExposure: { type: 'all' } });
        await vi.waitFor(() => expect(resolve).toBeDefined());
        if (target === 'call') {
            call.close();
            expect(agent.toolRecords()[0]).toMatchObject({ status: 'ERROR', errorCode: 'execution_stopped', delivery: 'STOPPED' });
        } else {
            agent.close();
            expect(agent.toolRecords()).toHaveLength(0);
        }
        resolve?.({ result: 'late' });
        await Promise.resolve();
        await Promise.resolve();
        expect(server.requests).toHaveLength(1);
        expect(agent.toolRecords().some(record => record.status === 'RUNNING')).toBe(false);
        if (target === 'client') expect(agent.toolRecords()).toHaveLength(0);
        agent.close();
    });

    it('drops full results while retaining diagnostic summaries', () => {
        const ledger = new ToolLedger();
        ledger.put('t', { record: { invocationRef: 'i', toolCallId: 'c', toolName: 'tool', status: 'OK',
            delivery: 'SENT', resultSummary: 'summary' }, outcome: { toolCallId: 'c', status: 'ok', result: 'payload' },
        resultBytes: 9 });
        ledger.releaseResults('t');
        expect(ledger.get('t', 'c')?.outcome).toBeUndefined();
        expect(ledger.resultBytesFor('t')).toBe(0);
        expect(ledger.records()[0]?.resultSummary).toBe('summary');
    });

    it('keeps global insertion order and old records across updates, release and task eviction', () => {
        const ledger = new ToolLedger();
        for (const [taskId, toolCallId] of [['a', 'same'], ['b', 'same'], ['a', 'last']]) {
            ledger.put(taskId, { record: Object.freeze({ invocationRef: taskId, toolCallId, toolName: 'tool',
                status: 'OK', delivery: 'NOT_SENT' }), outcome: { toolCallId, status: 'ok', result: taskId },
            resultBytes: 1 });
        }
        const before = ledger.records();
        ledger.markDelivery('a', ['same'], 'SENT');
        ledger.markLate('b', 'same', 'OK');
        expect(ledger.records().map(r => [r.invocationRef, r.toolCallId, r.delivery])).toEqual([
            ['a', 'same', 'SENT'], ['b', 'same', 'NOT_SENT'], ['a', 'last', 'NOT_SENT']]);
        expect(before.every(r => r.delivery === 'NOT_SENT' && r.lateCompletion === undefined)).toBe(true);
        ledger.releaseResults('a');
        expect(ledger.resultBytesFor('a')).toBe(0);
        expect(ledger.get('b', 'same')?.outcome?.result).toBe('b');
        ledger.retainTasks(new Set(['b']));
        expect(ledger.records()).toEqual([expect.objectContaining({ invocationRef: 'b', lateCompletion: 'OK' })]);
        expect(ledger.countFor('a')).toBe(0);
        ledger.markLate('a', 'same', 'ERROR');
        ledger.clear();
        ledger.markLate('b', 'same', 'ERROR');
        ledger.markDelivery('b', ['same'], 'SENT');
        expect(ledger.records()).toEqual([]);
        expect(before).toHaveLength(3);
    });
});
