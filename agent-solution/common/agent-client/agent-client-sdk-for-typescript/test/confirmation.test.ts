/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import { ConfirmationDesk } from '../src/confirmation/desk.js';
import type { ClientEvent } from '../src/index.js';
import { systemClock } from '../src/platform/clock.js';
import { parseInterrupts } from '../src/protocol/interrupt.js';
import { collect, gatewayClient, userInput as input, runtimeClient } from './helpers/client-fixtures.js';
import {
    confirmation, FakeServer, hang, json, networkError, rpcError, sse, statusUpdate, task,
} from './helpers/fake-server.js';

describe('confirmations', () => {
    it('opens a confirmation, accepts an answer and does not settle result until terminal', async () => {
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: confirmation('g1') })),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const call = gatewayClient(server).invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        const events: ClientEvent[] = [];
        call.events(collect(events));
        let settled = false;
        void call.result.then(() => {
            settled = true;
        });
        await vi.waitFor(() => expect(events.some((e) => 'confirmation.required' === e.type)).toBe(true));
        expect(settled).toBe(false);
        const view = call.snapshot().pending;
        expect(view?.kind).toBe('confirmation');
        await expect(call.answerConfirmation({ confirmationRef: 'g1', round: 2, action: 'allow' }))
            .rejects.toMatchObject({ code: 'STALE_CONFIRMATION_ROUND' });
        await expect(call.answerConfirmation({ confirmationRef: 'g1', round: 1, action: 'cancel' }))
            .rejects.toMatchObject({ code: 'ACTION_NOT_AVAILABLE' });
        const receipt = await call.answerConfirmation({ confirmationRef: 'g1', round: 1, action: 'allow' });
        expect(receipt.outcome).toBe('SUBMITTED');
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        const message = server.requests[1]?.params.message;
        expect(message.messageId).toMatch(/^confirm-/);
        expect(message.parts).toEqual([{ text: 'allow' },
            { data: { guardrail_confirm: { action: 'allow', tool_call_id: 'g1' } } }]);
    });

    it('auto-rejects on timeout', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: confirmation('g1') })),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const call = gatewayClient(server, { confirmation: { timeoutMs: 1000 } })
            .invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(1000);
        await call.result;
        const message = server.requests[1]?.params.message;
        expect(message.messageId).toMatch(/^confirm-timeout-/);
        expect(message.parts[1].data.guardrail_confirm).toEqual({ action: 'reject', tool_call_id: 'g1',
            feedback: '用户未在规定时间内确认，已自动拒绝本次工具调用' });
    });

    it('submits an auto-reject claimed during a host query once that query fails', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(
            json(task('t-1', 'TASK_STATE_INPUT_REQUIRED', { interrupt: confirmation('g1') })),
            () => new Promise<Response>((_resolve, reject) => {
                setTimeout(() => reject(new TypeError('fetch failed')), 2000);
            }),
            json(task('t-1', 'TASK_STATE_COMPLETED')),
        );
        const agent = gatewayClient(server, { confirmation: { timeoutMs: 1000 } });
        const call = agent.invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' });
        await vi.advanceTimersByTimeAsync(10);
        expect(call.snapshot().pending?.kind).toBe('confirmation');
        const query = agent.getInvocation(call.invocationRef).then(() => undefined, (error: unknown) => error);
        await vi.advanceTimersByTimeAsync(2000);
        expect(await query).toBeDefined();
        const result = await call.result;
        expect(result.taskState).toBe('COMPLETED');
        expect(server.requests.map((r) => r.method)).toEqual(['SendMessage', 'GetTask', 'SendMessage']);
        expect(server.requests[2]?.params.message.messageId).toMatch(/^confirm-timeout-/);
    });
});

describe('client-level confirmation submission', () => {
    it.each(['call', 'client'] as const)('%s.close rejects both in-flight and queued receipts', async target => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { items: [confirmation('p1'), confirmation('p2'), confirmation('p3')] },
        })), hang());
        const agent = runtimeClient(server, { confirmation: { timeoutMs: 1000 } });
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const receipts = ['p1', 'p2'].map(confirmationRef => agent.respondToConfirmation({
            invocationRef: call.invocationRef, confirmationRef, round: 1, action: 'allow',
        }));
        await vi.advanceTimersByTimeAsync(0);
        expect(server.requests).toHaveLength(2);
        if (target === 'call') { call.close(); } else { agent.close(); }
        for (const receipt of receipts) {
            await expect(receipt).rejects.toMatchObject({ code: 'CLOSED' });
        }
        expect(server.requests[1]?.signal.aborted).toBe(true);
        await vi.advanceTimersByTimeAsync(1000);
        expect(server.requests).toHaveLength(2);
    });

    it.each(['retained', 'terminal', 'user_input'] as const)(
        'settles queued receipts after the preceding submission ends with %s', async next => {
            vi.useFakeTimers();
            const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
                interrupt: { items: [confirmation('p1'), confirmation('p2')] },
            })), request => new Promise(resolve => setTimeout(() => resolve(json(next === 'terminal'
                ? task('t', 'TASK_STATE_COMPLETED') : task('t', 'TASK_STATE_INPUT_REQUIRED', {
                    interrupt: next === 'retained' ? confirmation('p2') : input,
                }))(request)), 50)), json(task('t', 'TASK_STATE_COMPLETED')));
            const agent = runtimeClient(server);
            const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
            await call.result;
            const [first, queued] = ['p1', 'p2'].map(confirmationRef => agent.respondToConfirmation({
                invocationRef: call.invocationRef, confirmationRef, round: 1, action: 'allow',
            }));
            await vi.advanceTimersByTimeAsync(0);
            expect(server.requests).toHaveLength(2);
            await vi.advanceTimersByTimeAsync(50);
            expect(await first).toEqual({ outcome: 'ACCEPTED' });
            expect(await queued).toEqual({ outcome: next === 'retained' ? 'ACCEPTED' : 'NO_LONGER_PENDING' });
            expect(server.requests.slice(1).map(request => request.params.message.parts[1].data.guardrail_confirm))
                .toEqual((next === 'retained' ? ['p1', 'p2'] : ['p1']).map(tool_call_id => ({
                    action: 'allow', tool_call_id,
                })));
            expect(await call.completion()).toMatchObject({
                taskState: next === 'user_input' ? 'INPUT_REQUIRED' : 'COMPLETED',
            });
            agent.close();
        });

    it('keeps an uncertain in-flight receipt reachable while GetTask is pending', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { items: [confirmation('p1'), confirmation('p2')] },
        })), networkError(), hang());
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const receipts = ['p1', 'p2'].map(confirmationRef => agent.respondToConfirmation({
            invocationRef: call.invocationRef, confirmationRef, round: 1, action: 'allow',
        }));
        await vi.waitFor(() => expect(server.calls('GetTask')).toHaveLength(1));
        call.close();
        for (const receipt of receipts) {
            await expect(receipt).rejects.toMatchObject({ code: 'CLOSED' });
        }
        expect(server.requests.map(request => request.method)).toEqual(['SendMessage', 'SendMessage', 'GetTask']);
    });

    it('acknowledges streaming progress before EOF while keeping the only HTTP slot occupied', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', undefined, confirmation('p')),
        ]), sse([statusUpdate('t', 'TASK_STATE_WORKING')], { openEnded: true }));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'STREAMING', input: 'hi' });
        await vi.waitFor(() => expect(call.snapshot().pending?.kind).toBe('confirmation'));
        expect(await agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' })).toEqual({ outcome: 'ACCEPTED' });
        await expect(agent.getInvocation(call.invocationRef)).rejects.toMatchObject({ code: 'CLIENT_BUSY' });
        expect(server.requests).toHaveLength(2);
        call.close();
        await expect(call.completion()).rejects.toMatchObject({ code: 'CLOSED' });
    });

    it('settles a queued response as no longer pending when a query observes terminal state', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), request => new Promise(resolve => setTimeout(() => resolve(json(task('t', 'TASK_STATE_COMPLETED'))(request)), 50)));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const query = agent.getInvocation(call.invocationRef);
        const submitted = agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' });
        await vi.advanceTimersByTimeAsync(50);
        await query;
        expect(await submitted).toEqual({ outcome: 'NO_LONGER_PENDING' });
        expect(server.calls('SendMessage')).toHaveLength(1);
    });

    it('reconciles an empty successful response instead of treating HTTP 200 as acceptance', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), json(null), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        expect(await agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' })).toEqual({ outcome: 'ACCEPTED' });
        expect(server.calls('GetTask')).toHaveLength(1);
    });

    it('waits for backend progress instead of returning a local SUBMITTED receipt', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), request => new Promise(resolve => setTimeout(() => resolve(json(task('t', 'TASK_STATE_WORKING'))(request)), 50)));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const submitted = agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' });
        const done = vi.fn();
        void submitted.then(done);
        await vi.advanceTimersByTimeAsync(49);
        expect(done).not.toHaveBeenCalled();
        await vi.advanceTimersByTimeAsync(1);
        expect(await submitted).toEqual({ outcome: 'ACCEPTED' });
        agent.close();
    });

    it('drains a queued response after a failed host query', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), () => new Promise((_resolve, reject) => setTimeout(() => reject(new TypeError('offline')), 50)),
        json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const query = agent.getInvocation(call.invocationRef).catch(() => undefined);
        const submitted = agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' });
        await vi.advanceTimersByTimeAsync(50);
        await query;
        expect(await submitted).toEqual({ outcome: 'ACCEPTED' });
        expect(await call.completion()).toMatchObject({ taskState: 'COMPLETED' });
    });

    it.each([false, true])('query reconciliation after uncertain submit, stillPending=%s', async stillPending => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), networkError(), json(task('t', stillPending ? 'TASK_STATE_INPUT_REQUIRED' : 'TASK_STATE_COMPLETED',
            stillPending ? { interrupt: confirmation('p') } : {})));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const submitted = agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' });
        if (stillPending) {
            await expect(submitted).rejects.toMatchObject({ code: 'SUBMISSION_UNKNOWN' });
            expect(call.snapshot().pending).toMatchObject({ kind: 'confirmation', items: [{ round: 2 }] });
        } else {
            expect(await submitted).toEqual({ outcome: 'ACCEPTED' });
        }
        expect(server.requests.map(r => r.method)).toEqual(['SendMessage', 'SendMessage', 'GetTask']);
        agent.close();
    });

    it('rejects an outstanding submission when the call is closed', async () => {
        const agent = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: confirmation('p'),
        })), hang()));
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        const submitted = agent.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p',
            round: 1, action: 'allow' });
        call.close();
        await expect(submitted).rejects.toMatchObject({ code: 'CLOSED' });
    });
});

describe('confirmation round retirement', () => {
    it('rejects an old UI answer after a confirmation disappears and reappears', async () => {
        const pending = task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: confirmation('ask') });
        const server = new FakeServer().reply(json(pending), json(task('t', 'TASK_STATE_WORKING')),
            json(pending), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server);
        try {
            const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
            await call.result;
            expect(call.snapshot().pending).toMatchObject({ items: [{ round: 1 }] });
            await agent.getInvocation(call.invocationRef);
            expect(call.snapshot().pending).toBeUndefined();
            expect((await agent.getInvocation(call.invocationRef)).pending).toMatchObject({ items: [{ round: 2 }] });
            await expect(agent.respondToConfirmation({ invocationRef: call.invocationRef,
                confirmationRef: 'ask', round: 1, action: 'allow' }))
                .rejects.toMatchObject({ code: 'STALE_CONFIRMATION_ROUND' });
            expect(server.requests).toHaveLength(3);
            await expect(agent.respondToConfirmation({ invocationRef: call.invocationRef,
                confirmationRef: 'ask', round: 2, action: 'allow' })).resolves.toEqual({ outcome: 'ACCEPTED' });
        } finally { agent.close(); }
    });

    it('preserves retained OPEN timers and CLAIMED answers while retiring a higher submitted round', async () => {
        vi.useFakeTimers();
        const onTimeoutClaim = vi.fn();
        const desk = new ConfirmationDesk({ clock: systemClock, timeoutMs: 1000,
            emit: () => undefined, onTimeoutClaim });
        const items = ['removed', 'open', 'claimed'].map(id => parseInterrupts({}, {
            message: { metadata: { _interrupt: confirmation(id) } },
        })[0]!.confirmation!);
        desk.openRound(items);
        const retained = desk.views().slice(1);
        const claim = desk.claim({ confirmationRef: 'claimed', round: 1, action: 'allow' })!;
        desk.claim({ confirmationRef: 'removed', round: 1, action: 'allow' });
        desk.markSubmitted('removed');
        desk.openRound(items);
        expect(desk.views()[0]?.round).toBe(2);
        await vi.advanceTimersByTimeAsync(400);
        desk.openRound(items.slice(1));
        desk.openRound(items);
        expect(desk.views().find(item => item.toolCallId === 'removed')?.round).toBe(3);
        expect(desk.views().filter(item => item.toolCallId !== 'removed')).toEqual(retained);
        expect(desk.isClaimed(claim)).toBe(true);
        await vi.advanceTimersByTimeAsync(600);
        expect(onTimeoutClaim).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ toolCallId: 'open', round: 1 }));
        await vi.advanceTimersByTimeAsync(400);
        expect(onTimeoutClaim).toHaveBeenLastCalledWith(expect.objectContaining({ toolCallId: 'removed', round: 3 }));
        desk.clearAll('CLOSED');
    });
});

describe('retiring interrupted confirmation contexts', () => {
    it('rejects queued answers, stops open timers, and reopens fresh rounds only after a host query', async () => {
        vi.useFakeTimers();
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { items: [confirmation('p1'), confirmation('p2'), confirmation('p3')] },
        })), request => new Promise(resolve => setTimeout(() => resolve(rpcError(-32602, 'bad request')(request)), 50)),
        json(task('t', 'TASK_STATE_INPUT_REQUIRED', { interrupt: { items: [confirmation('p2'), confirmation('p3')] } })),
        json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server, { confirmation: { timeoutMs: 1000 } });
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        const events: ClientEvent[] = [];
        call.events(collect(events));
        await call.result;
        const answer = (id: string, round = 1) => agent.respondToConfirmation({ invocationRef: call.invocationRef,
            confirmationRef: id, round, action: 'allow' });
        const first = answer('p1');
        const queued = answer('p2');
        const firstFailure = expect(first).rejects.toMatchObject({ code: 'PROTOCOL_ERROR' });
        const queuedFailure = expect(queued).rejects.toMatchObject({ code: 'PROTOCOL_ERROR' });
        await vi.advanceTimersByTimeAsync(50);
        await Promise.all([firstFailure, queuedFailure]);
        expect(call.snapshot()).toMatchObject({ observation: 'INTERRUPTED' });
        expect(call.snapshot().pending).toBeUndefined();
        await expect(answer('p3')).rejects.toMatchObject({ code: 'PROTOCOL_ERROR' });
        await vi.advanceTimersByTimeAsync(1000);
        expect(events.filter(event => event.type === 'confirmation.timeout')).toHaveLength(0);
        expect(events.filter(event => event.type === 'confirmation.resolved'
            && event.reason === 'OBSERVATION_ENDED')).toHaveLength(3);
        expect(server.requests).toHaveLength(2);
        const current = await agent.getInvocation(call.invocationRef);
        expect(current.pending).toMatchObject({ kind: 'confirmation', items: [{ round: 2 }, { round: 2 }] });
        expect(server.requests).toHaveLength(3); // No stale answer was drained by the query.
        await expect(answer('p2')).rejects.toMatchObject({ code: 'STALE_CONFIRMATION_ROUND' });
        expect(await answer('p2', 2)).toEqual({ outcome: 'ACCEPTED' });
        await expect(call.completion()).rejects.toMatchObject({ code: 'PROTOCOL_ERROR' });
        agent.close();
    });
});
