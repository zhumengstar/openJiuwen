/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it, vi } from 'vitest';
import type { ClientEvent } from '../src/index.js';
import { RootOutputReducer } from '../src/output/root-output-reducer.js';
import { ToolOutputReducer } from '../src/output/tool-output-reducer.js';
import { parseArtifact } from '../src/protocol/frames.js';
import { collect, gatewayClient, userInput as input, runtimeClient } from './helpers/client-fixtures.js';
import {
    artifactUpdate, confirmation, FakeServer, json, rpcError, sse, statusUpdate, task,
} from './helpers/fake-server.js';

describe('output limit', () => {
    it('stops accumulating streamed output once the per-invocation limit is reached', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('t-1', 'TASK_STATE_WORKING'),
            artifactUpdate('t-1', { artifactId: 'r', parts: [{ text: 'Hel' }] }),
            artifactUpdate('t-1', { artifactId: 'r', parts: [{ text: 'lo wo' }] }, true),
            artifactUpdate('t-1', { artifactId: 'r', parts: [{ text: 'rld' }] }, true, true),
            statusUpdate('t-1', 'TASK_STATE_COMPLETED'),
        ]));
        const events: ClientEvent[] = [];
        const call = gatewayClient(server, { limits: { maxOutputBytesPerInvocation: 5 } })
            .invoke({ mode: 'STREAMING', input: 'hi', agentId: 'a' });
        call.events(collect(events));
        const result = await call.result;
        await Promise.resolve();
        expect(result.finalText).toBe('Hel');
        expect(result.outputCompleteness).toBe('PARTIAL');
        expect(events.filter((e) => 'output' === e.type).map((e) => ('output' === e.type ? e.text : '')))
            .toEqual(['Hel']);
        expect(events.filter((e) => 'diagnostic' === e.type && 'RESOURCE_LIMIT' === e.code)).toHaveLength(1);
    });

    it('does not keep a task snapshot larger than the limit', async () => {
        const server = new FakeServer().reply(json(task('t-1', 'TASK_STATE_COMPLETED', {
            artifacts: [{ artifactId: 'a', parts: [{ text: 'hello world' }] }] })));
        const result = await gatewayClient(server, { limits: { maxOutputBytesPerInvocation: 5 } })
            .invoke({ mode: 'BLOCKING', input: 'hi', agentId: 'a' }).result;
        expect(result.taskState).toBe('COMPLETED');
        expect(result.finalText).toBeUndefined();
        expect(result.outputCompleteness).toBe('PARTIAL');
    });
});

describe('retained output limits', () => {
    it('shares one budget across repeated continuations without changing historical snapshots or a new Task',
        async () => {
            const server = new FakeServer().reply(
                sse([statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', 'ab', input)]),
                sse([statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', 'cd', input)]),
                sse([artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'ef' }] }),
                    statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', undefined, input)]),
                sse([artifactUpdate('t', { artifactId: 'b', parts: [{ text: 'z' }] }),
                    statusUpdate('t', 'TASK_STATE_COMPLETED')]),
                sse([statusUpdate('fresh', 'TASK_STATE_COMPLETED', '12345')]));
            const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 5 } });
            const first = agent.invoke({ mode: 'STREAMING', input: 'hi' });
            const initial = await first.result;
            const second = agent.continueInput({ relatedInvocationRef: first.invocationRef, input: 'yes' });
            await second.result;
            const third = agent.continueInput({ relatedInvocationRef: second.invocationRef, input: 'yes' });
            expect(await third.result).toMatchObject({ outputCompleteness: 'PARTIAL' });
            const fourth = agent.continueInput({ relatedInvocationRef: third.invocationRef, input: 'yes' });
            const outputs: ClientEvent[] = [];
            fourth.events(collect(outputs));
            expect(await fourth.result).toMatchObject({ outputCompleteness: 'PARTIAL' });
            expect(outputs.filter(event => event.type === 'output')).toHaveLength(0);
            expect(first.snapshot()).toEqual(initial);
            expect(await first.completion()).toEqual(initial);
            expect(second.snapshot().outputCompleteness).toBe('FULL_OBSERVED');
            expect(third.snapshot().outputCompleteness).toBe('PARTIAL');
            fourth.close();
            const fresh = agent.invoke({ mode: 'STREAMING', input: 'new Task' });
            expect(await fresh.result).toMatchObject({ finalText: '12345', outputCompleteness: 'FULL_OBSERVED' });
            expect(server.requests).toHaveLength(5);
            agent.close();
        });

    it('shares the budget between Task status text and snapshot artifacts', async () => {
        const call = runtimeClient(new FakeServer().reply(json(task('t', 'TASK_STATE_COMPLETED', {
            text: 'abc', artifacts: [{ artifactId: 'a', parts: [{ text: 'def' }] }],
        }))), { limits: { maxOutputBytesPerInvocation: 5 } }).invoke({ mode: 'BLOCKING', input: 'hi' });
        expect(await call.result).toMatchObject({ finalText: 'abc', outputCompleteness: 'PARTIAL' });
    });

    it.each([
        ['Message', { messageId: 'm', role: 'ROLE_AGENT', parts: [{ text: '你好' }] }],
        ['Task status', task('t', 'TASK_STATE_COMPLETED', { text: '你好' })],
        ['stream status', statusUpdate('t', 'TASK_STATE_COMPLETED', '你好')],
    ])('bounds UTF-8 text from %s', async (_name, response) => {
        const events: ClientEvent[] = [];
        const call = runtimeClient(new FakeServer().reply(json(response)), { limits: { maxOutputBytesPerInvocation: 5 } })
            .invoke({ mode: 'BLOCKING', input: 'hi' });
        call.events(collect(events));
        const result = await call.result;
        expect(result).toMatchObject({ taskState: 'COMPLETED', outputCompleteness: 'PARTIAL' });
        expect(result.finalText).toBeUndefined();
        expect(events.filter(e => e.type === 'output')).toHaveLength(0);
        expect(events.filter(e => e.type === 'status').every(e => e.message === undefined)).toBe(true);
    });

    it('does not repeatedly charge identical status text returned by GetTask', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_WORKING', { text: 'ok' })),
            json(task('t', 'TASK_STATE_WORKING', { text: 'ok' })),
            json(task('t', 'TASK_STATE_COMPLETED', { text: 'ok' })));
        const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 2 } });
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        await call.result;
        await agent.getInvocation(call.invocationRef);
        expect(await agent.getInvocation(call.invocationRef)).toMatchObject({
            outputCompleteness: 'FULL_OBSERVED', finalText: 'ok' });
    });

    it('inherits the exhausted budget and missing-output flag across user input', async () => {
        const server = new FakeServer().reply(sse([
            artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'abc' }] }),
            artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'def' }] }, true),
            statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', undefined, input),
        ]), sse([artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'XY' }] }, true),
            statusUpdate('t', 'TASK_STATE_COMPLETED')]));
        const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 5 } });
        const first = await agent.invoke({ mode: 'STREAMING', input: 'hi' }).result;
        expect(first.outputCompleteness).toBe('PARTIAL');
        const next = agent.continueInput({ relatedInvocationRef: first.invocationRef, input: 'yes' });
        expect(await next.result).toMatchObject({ finalText: 'abc', outputCompleteness: 'PARTIAL' });
    });

    it('charges previous retained output when a continuation first reaches the limit', async () => {
        const server = new FakeServer().reply(sse([
            artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'abc' }] }),
            statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', undefined, input),
        ]), sse([artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'def' }] }, true),
            statusUpdate('t', 'TASK_STATE_COMPLETED')]));
        const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 5 } });
        const first = await agent.invoke({ mode: 'STREAMING', input: 'hi' }).result;
        expect(first.outputCompleteness).toBe('FULL_OBSERVED');
        const next = agent.continueInput({ relatedInvocationRef: first.invocationRef, answers: 'yes' });
        expect(await next.result).toMatchObject({ finalText: 'abc', outputCompleteness: 'PARTIAL' });
    });
});

describe('listener lifetime and ordering', () => {
    it.each(['close', 'prune'] as const)('%s detaches only the historical call tree listeners', async action => {
        const server = new FakeServer().reply(sse([
            artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'abc' }] }),
            statusUpdate('t', 'TASK_STATE_INPUT_REQUIRED', undefined, input),
        ]), sse([artifactUpdate('t', { artifactId: 'a', parts: [{ text: 'def' }] }, true),
            statusUpdate('t', 'TASK_STATE_COMPLETED')]));
        const agent = runtimeClient(server, { limits: { maxHistoryInvocations: action === 'prune' ? 1 : 64 } });
        const first = agent.invoke({ mode: 'STREAMING', input: 'hi' });
        const oldListener = vi.fn();
        first.callTree(oldListener);
        await first.result;
        const next = agent.continueInput({ relatedInvocationRef: first.invocationRef, answers: 'yes' });
        if (action === 'close') {
            first.close();
        }
        const count = oldListener.mock.calls.length;
        const newListener = vi.fn();
        next.callTree(newListener);
        await next.result;
        expect(oldListener).toHaveBeenCalledTimes(count);
        expect(newListener.mock.calls.length).toBeGreaterThan(1);
        expect(next.snapshot().finalText).toBe('abcdef');
    });

    it('does not replay queued confirmations to a subscriber installed during dispatch', async () => {
        const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', {
            interrupt: { items: [confirmation('p1'), confirmation('p2')] },
        })), json(task('t', 'TASK_STATE_COMPLETED')));
        const agent = runtimeClient(server);
        const call = agent.invoke({ mode: 'ASYNC', input: 'hi' });
        const late: ClientEvent[] = [];
        let subscribed = false;
        call.events(event => {
            if (!subscribed && event.type === 'confirmation.required') {
                subscribed = true;
                call.events(collect(late));
            }
        });
        await call.result;
        expect(late.filter(e => e.type === 'confirmation.required').map(e => e.confirmation.confirmationRef))
            .toEqual(['p1', 'p2']);
        await agent.getInvocation(call.invocationRef);
        await Promise.resolve();
        expect(late.map(e => e.seq)).toEqual(late.map(e => e.seq).sort((a, b) => a - b));
        expect(late.some(e => e.type === 'terminal')).toBe(true);
    });
});

describe('authoritative empty Task snapshots', () => {
    it.each(['ASYNC', 'STREAMING'] as const)('clears old output through %s query/recovery', async mode => {
        const draft = { artifactId: 'a', parts: [{ text: 'obsolete draft' }] };
        const final = task('t', 'TASK_STATE_COMPLETED', { artifacts: [], text: 'authoritative final answer' });
        const server = new FakeServer().reply(...(mode === 'ASYNC'
            ? [json(task('t', 'TASK_STATE_WORKING', { artifacts: [draft] })), json(final)]
            : [sse([statusUpdate('t', 'TASK_STATE_WORKING'), artifactUpdate('t', draft)], { failAfter: true }),
                rpcError(-32052, 'stream not available', { code: 'STREAM_NOT_AVAILABLE', retryable: true }), json(final)]));
        const agent = runtimeClient(server);
        try {
            const call = agent.invoke({ mode, input: 'hi' });
            const events: ClientEvent[] = [];
            call.events(collect(events));
            await call.result;
            const result = mode === 'ASYNC' ? await agent.getInvocation(call.invocationRef) : call.snapshot();
            expect(result).toMatchObject({ taskState: 'COMPLETED', finalText: 'authoritative final answer' });
            expect(events.filter(event => event.type === 'output.snapshot').at(-1))
                .toMatchObject({ type: 'output.snapshot', text: undefined });
            expect(server.requests.map(request => request.method)).toEqual(mode === 'ASYNC'
                ? ['SendMessage', 'GetTask'] : ['SendStreamingMessage', 'SubscribeToTask', 'GetTask']);
        } finally { agent.close(); }
    });
});

it('does not charge the same status text twice across continuation handles', async () => {
    const server = new FakeServer().reply(json(task('t', 'TASK_STATE_INPUT_REQUIRED', { text: 'abc',
        interrupt: { kind: 'user_input', toolCallId: 'p', message: 'continue?' } })),
    json(task('t', 'TASK_STATE_COMPLETED', { text: 'abc' })));
    const agent = runtimeClient(server, { limits: { maxOutputBytesPerInvocation: 3 } });
    const first = agent.invoke({ mode: 'BLOCKING', input: 'hi' });
    await first.completion();
    expect(await agent.continueInput({ relatedInvocationRef: first.invocationRef, input: 'yes' }).completion())
        .toMatchObject({ finalText: 'abc', outputCompleteness: 'FULL_OBSERVED' });
});

describe('output reducers', () => {
    it('keeps emitted tool views deeply frozen and isolated from later output', () => {
        const reducer = new ToolOutputReducer();
        const producer = { agentId: 'a', taskId: 't' };
        const content = { nested: { text: 'first' } };
        const first = reducer.accept(producer, { type: 'tool_output', payload: { id: 'c', content } }).view;
        content.nested.text = 'changed';
        const next = reducer.accept(producer, { type: 'tool_output', payload: { id: 'c', content: 'second' } }).view;
        expect(first?.outputs).toEqual([{ nested: { text: 'first' } }]);
        expect(next?.outputs).toHaveLength(2);
        expect(Object.isFrozen(first)).toBe(true);
        expect(Object.isFrozen(first?.outputs)).toBe(true);
        expect(Object.isFrozen((first?.outputs[0] as typeof content).nested)).toBe(true);
    });

    it('aggregates OpenAI-style tool call streams per producer', () => {
        const reducer = new ToolOutputReducer();
        const producer = { agentId: 'a', taskId: 't' };
        reducer.accept(producer, { type: 'TOOL_CALL_START', toolCallId: 'c', toolCallName: 'search' });
        reducer.accept(producer, { type: 'TOOL_CALL_ARGS', toolCallId: 'c', delta: '{"q":' });
        reducer.accept(producer, { type: 'TOOL_CALL_ARGS', toolCallId: 'c', delta: '"x"}' });
        const ended = reducer.accept(producer, { type: 'TOOL_CALL_END', toolCallId: 'c' });
        expect(ended.view).toMatchObject({ phase: 'ENDED', argumentsText: '{"q":"x"}', arguments: { q: 'x' },
            toolName: 'search' });
        const done = reducer.accept(producer, { type: 'TOOL_CALL_RESULT', toolCallId: 'c', content: 'ok' });
        expect(done.view).toMatchObject({ phase: 'COMPLETED', result: 'ok' });
        expect(reducer.accept(producer, { type: 'TOOL_CALL_RESULT', toolCallId: 'c' })).toEqual({ handled: true });
        expect(reducer.accept(producer, { content: 'plain' }).handled).toBe(false);
    });

    it('materializes root business output and ignores agent events', () => {
        const reducer = new RootOutputReducer();
        reducer.accept(parseArtifact({ artifactId: 'a', parts: [{ text: 'x' }] }, false, false));
        reducer.accept(parseArtifact({ artifactId: 'a', parts: [{ data: { content: 'y' } }] }, true, true));
        reducer.accept(parseArtifact({ artifactId: 'c', parts: [{ text: 'child' }],
            metadata: { agentEvent: { type: 'output', source: { agentId: 'c', taskId: 'ct' } } } }, false, true));
        expect(reducer.currentText()).toBe('xy');
    });
});
