/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { collect, runtimeClient } from './helpers/client-fixtures.js';
import { EventSchema } from '@ag-ui/core/schemas';
import { describe, expect, it, vi } from 'vitest';
import { createAgUiAdapter, type AgUiEvent, type InvocationCall, type ToolOutputView } from '../src/index.js';
import { AgUiProjection } from '../src/ag-ui/projection.js';
import {
    artifactUpdate, clientTool, confirmation, FakeServer, json, sse, statusUpdate, task,
} from './helpers/fake-server.js';

function setup(server: FakeServer, options: Parameters<typeof createAgUiAdapter>[1] = {}) {
    const client = runtimeClient(server, { retry: { initialDelayMs: 1 } });
    const events: AgUiEvent[] = [];
    return { client, adapter: createAgUiAdapter(client, options), events, listener: collect(events) };
}

function output(id: string, data: unknown, agentId?: string, taskId?: string) {
    return artifactUpdate('root', { artifactId: id, parts: [{ data }],
        ...(agentId === undefined ? {} : { metadata: { agentEvent: { type: 'output',
            source: { agentId, taskId } } } }) });
}

function core(id: string, type: string, content: string, agentId?: string, taskId?: string) {
    return output(id, { type, index: 0, payload: { content } }, agentId, taskId);
}

function text(events: AgUiEvent[], type: 'TEXT_MESSAGE_CONTENT' | 'REASONING_MESSAGE_CONTENT') {
    return events.map(event => event.type === type && 'delta' in event ? event.delta : '').join('');
}

/** Check the official schema plus lifecycle/identity discipline, independently of the converter. */
function verify(events: AgUiEvent[]) {
    expect(events[0]?.type).toBe('RUN_STARTED');
    const messages = new Map<string, string | undefined>();
    const tools = new Map<string, string | undefined>();
    let terminal = false;
    for (const event of events) {
        expect(EventSchema.safeParse(event), JSON.stringify(event)).toMatchObject({ success: true });
        expect(terminal, `event after terminal: ${event.type}`).toBe(false);
        if (event.type === 'TEXT_MESSAGE_START' || event.type === 'REASONING_MESSAGE_START') {
            expect(messages.has(event.messageId)).toBe(false);
            messages.set(event.messageId, event.subagentRunId);
        } else if (event.type === 'TEXT_MESSAGE_CONTENT' || event.type === 'REASONING_MESSAGE_CONTENT'
            || event.type === 'TEXT_MESSAGE_END' || event.type === 'REASONING_MESSAGE_END') {
            expect(messages.has(event.messageId), event.messageId).toBe(true);
            expect(messages.get(event.messageId)).toBe(event.subagentRunId);
            if (event.type.endsWith('_END')) { messages.delete(event.messageId); }
        } else if (event.type === 'TOOL_CALL_START') {
            expect(tools.has(event.toolCallId)).toBe(false);
            tools.set(event.toolCallId, event.subagentRunId);
        } else if (event.type === 'TOOL_CALL_ARGS' || event.type === 'TOOL_CALL_END') {
            expect(tools.has(event.toolCallId)).toBe(true);
            expect(tools.get(event.toolCallId)).toBe(event.subagentRunId);
            if (event.type === 'TOOL_CALL_END') { tools.delete(event.toolCallId); }
        } else if (event.type === 'RUN_FINISHED') {
            expect(messages.size).toBe(0);
            expect(tools.size).toBe(0);
            terminal = true;
        } else if (event.type === 'RUN_ERROR') {
            terminal = true;
        }
    }
    expect(terminal).toBe(true);
}

describe('AG-UI streaming presentation', () => {
    it('counts and projects remote tool deltas without repeatedly processing their accumulated history', async () => {
        const args = JSON.stringify({ text: 'x'.repeat(100_000) });
        const chunks = args.match(/.{1,100}/g) as string[];
        const server = new FakeServer().reply(sse([
            output('start', { type: 'TOOL_CALL_START', toolCallId: 'lookup', toolName: 'lookup' }),
            ...chunks.map((delta, index) => output(`args-${index}`, {
                type: 'TOOL_CALL_ARGS', toolCallId: 'lookup', delta,
            })),
            output('end', { type: 'TOOL_CALL_END', toolCallId: 'lookup' }),
            output('result', { type: 'TOOL_CALL_RESULT', toolCallId: 'lookup', result: 'done' }),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ]));
        const { adapter, events, listener } = setup(server);
        const call = adapter.invoke({ input: 'hi' }, listener);
        const snapshots: ToolOutputView[] = [];
        call.events(event => { if (event.type === 'tool.output') { snapshots.push(event.view); } });
        await call.completion();
        expect(events.filter(event => event.type === 'TOOL_CALL_ARGS').map(event => event.delta).join('')).toBe(args);
        expect(snapshots.at(-1)?.argumentsText).toBe(args);
        expect(snapshots.at(-1)?.arguments).toEqual({ text: 'x'.repeat(100_000) });
        expect(snapshots[1]?.argumentsText).toBe(chunks[0]);
        expect(events.at(-1)?.type).toBe('RUN_FINISHED');
        verify(events);
    });

    it('reconciles legacy tool snapshots and a missing delta baseline', () => {
        const events: AgUiEvent[] = [];
        const call = { conversationId: 'conv', invocationRef: 'inv', snapshot: () => ({ taskId: 'root' }) } as InvocationCall;
        const projection = new AgUiProjection(call, collect(events), { maxProjectionBytes: 1024 * 1024, maxEntities: 100 });
        projection.start();
        const view: ToolOutputView = { toolCallId: 't', toolName: 'lookup', argumentsText: 'abc',
            phase: 'ARGUMENTS', outputs: ['first'], source: 'OPENAI_TOOL_CALL' };
        projection.accept({ type: 'tool.output', seq: 1, at: 0, invocationRef: 'inv', view });
        projection.accept({ type: 'tool.output', seq: 2, at: 0, invocationRef: 'inv',
            view: { ...view, argumentsText: 'abcdefghi', outputs: ['first', 'second', 'third'] },
            change: { argumentsOffset: 6, argumentsDelta: 'ghi', outputsOffset: 2, outputs: ['third'] } });
        expect(events.filter(event => event.type === 'TOOL_CALL_ARGS').map(event => event.delta).join('')).toBe('abcdefghi');
        expect(events.flatMap(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.tool.output'
            ? [(event.value as { output: string }).output] : [])).toEqual(['first', 'second', 'third']);
    });

    it('replaces a revised final answer in the same message rather than creating another answer', async () => {
        const { adapter, events, listener } = setup(new FakeServer().reply(sse([
            core('draft', 'llm_output', '预计 10 元'),
            artifactUpdate('root', { artifactId: 'answer', parts: [{ text: '实际 12 元' }] }, false, true),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ])));
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(events.filter(event => event.type === 'TEXT_MESSAGE_START')).toHaveLength(1);
        expect(events).toContainEqual(expect.objectContaining({ type: 'CUSTOM', name: 'openjiuwen.message.snapshot',
            value: expect.objectContaining({ content: '实际 12 元' }) }));
        verify(events);
    });

    it('does not mistake a legitimate replacement back to earlier content for a replay', async () => {
        const { adapter, events, listener } = setup(new FakeServer().reply(sse([
            ...['a', 'b', 'a'].map(value => artifactUpdate('root', { artifactId: 'same', parts: [{ text: value }] })),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ])));
        await adapter.invoke({ input: 'hi' }, listener).completion();
        const replacements = events.filter(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.message.snapshot');
        expect(replacements).toHaveLength(2);
        expect(replacements.at(-1)).toMatchObject({ value: { content: 'a' } });
        verify(events);
    });

    it('keeps raw data and incomplete remote tools explicit instead of inventing results', async () => {
        const { adapter, events, listener } = setup(new FakeServer().reply(sse([
            output('custom', { type: 'controller_output', payload: { progress: 'planning' } }),
            output('orphan', { type: 'TOOL_CALL_RESULT', toolCallId: 'missing', content: 'value' }),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ])));
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(events.filter(event => event.type === 'TOOL_CALL_RESULT')).toHaveLength(0);
        expect(events.some(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.tool.unmapped')).toBe(true);
        expect(events.some(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.data')).toBe(true);
        verify(events);
    });

    it('separates reasoning, streams body and avoids repeating the final Core answer', async () => {
        const server = new FakeServer().reply(sse([
            core('r1', 'llm_reasoning', '分析'), core('r2', 'llm_reasoning', '条件'),
            core('a1', 'llm_output', '你好'), core('a2', 'llm_output', '世界'),
            artifactUpdate('root', { artifactId: 'final', parts: [{ text: '你好世界' }] }, false, true),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(text(events, 'REASONING_MESSAGE_CONTENT')).toBe('分析条件');
        expect(text(events, 'TEXT_MESSAGE_CONTENT')).toBe('你好世界');
        expect(events.filter(event => event.type === 'TEXT_MESSAGE_START')).toHaveLength(1);
        expect(server.requests).toHaveLength(1);
        verify(events);
    });

    it('keeps sibling and nested Agent content and equal tool IDs separate', async () => {
        const delegation = (id: string, source: string, sourceTask: string, target: string, targetTask: string) =>
            artifactUpdate('root', { artifactId: id, parts: [{ text: '查询' }], metadata: { agentEvent: {
                type: 'delegation', source: { agentId: source, taskId: sourceTask },
                target: { agentId: target, taskId: targetTask },
            } } });
        const server = new FakeServer().reply(sse([
            delegation('d1', 'A', 'root', 'B', 'b1'), delegation('d2', 'A', 'root', 'B', 'b2'),
            delegation('d3', 'B', 'b2', 'C', 'c'),
            core('b11', 'llm_reasoning', 'one', 'B', 'b1'), core('b21', 'llm_reasoning', 'two', 'B', 'b2'),
            core('b12', 'llm_output', 'B1', 'B', 'b1'), core('c1', 'llm_output', 'C', 'C', 'c'),
            core('b22', 'llm_reasoning', 'more', 'B', 'b2'),
            output('t1', { type: 'TOOL_CALL_START', toolCallId: 'same', toolCallName: 'search' }, 'B', 'b1'),
            output('t2', { type: 'TOOL_CALL_START', toolCallId: 'same', toolCallName: 'search' }, 'B', 'b2'),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        const starts = events.filter(event => event.type === 'REASONING_MESSAGE_START');
        expect(starts).toHaveLength(2);
        expect(starts[0]?.subagentRunId).not.toBe(starts[1]?.subagentRunId);
        const toolStarts = events.filter(event => event.type === 'TOOL_CALL_START');
        expect(new Set(toolStarts.map(event => event.toolCallId)).size).toBe(2);
        expect(events.filter(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.agent.delegation'))
            .toHaveLength(3);
        verify(events);
    });

    it('converts accumulated tool parameters into deltas and emits the actual remote result', async () => {
        const server = new FakeServer().reply(sse([
            output('t1', { type: 'TOOL_CALL_START', toolCallId: 'c', toolCallName: 'search' }),
            output('t2', { type: 'TOOL_CALL_ARGS', toolCallId: 'c', delta: '{"q":' }),
            output('t3', { type: 'TOOL_CALL_ARGS', toolCallId: 'c', delta: '"x"}' }),
            output('t4', { type: 'TOOL_CALL_END', toolCallId: 'c' }),
            output('t5', { type: 'TOOL_CALL_RESULT', toolCallId: 'c', content: 'found' }),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(events.filter(event => event.type === 'TOOL_CALL_ARGS').map(event => event.delta).join(''))
            .toBe('{"q":"x"}');
        expect(events.filter(event => event.type === 'TOOL_CALL_RESULT')).toMatchObject([{ content: 'found' }]);
        verify(events);
    });

    it('joins Core tool calls to SDK execution without executing twice or using truncated summaries', async () => {
        const server = new FakeServer().reply(sse([
            output('model-tool', { type: 'llm_output', payload: { tool_calls: [
                { id: 'c', function: { name: 'local', arguments: '{"city":"北京"}' } },
            ] } }),
            statusUpdate('root', 'TASK_STATE_INPUT_REQUIRED', undefined, clientTool('c', 'local', { city: '北京' })),
        ]), sse([statusUpdate('root', 'TASK_STATE_COMPLETED')]));
        const { client, adapter, events, listener } = setup(server);
        const handler = vi.fn(() => ({ result: 'long'.repeat(200) }));
        client.tools().register({ toolId: 'local', kind: 'OBSERVATION' }, handler);
        client.setToolExposure({ type: 'all' });
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(handler).toHaveBeenCalledTimes(1);
        expect(events.filter(event => event.type === 'TOOL_CALL_START')).toHaveLength(1);
        expect(events.filter(event => event.type === 'TOOL_CALL_RESULT')).toHaveLength(1);
        const result = events.find(event => event.type === 'TOOL_CALL_RESULT');
        expect(JSON.parse(result!.content).result).toBe('long'.repeat(200));
        expect(server.requests).toHaveLength(2);
        verify(events);
    });

    it('keeps the run open during confirmation and uses the existing answer API', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('root', 'TASK_STATE_INPUT_REQUIRED', undefined, confirmation('p')),
        ]), sse([statusUpdate('root', 'TASK_STATE_COMPLETED')]));
        const { client, adapter, events, listener } = setup(server);
        const call = adapter.invoke({ input: 'hi' }, listener);
        await vi.waitFor(() => expect(call.snapshot().pending?.kind).toBe('confirmation'));
        expect(events.some(event => event.type === 'RUN_FINISHED')).toBe(false);
        expect(events.some(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.confirmation.required')).toBe(true);
        await client.respondToConfirmation({ invocationRef: call.invocationRef, confirmationRef: 'p', round: 1, action: 'allow' });
        await call.completion();
        expect(events.filter(event => event.type === 'RUN_STARTED')).toHaveLength(1);
        verify(events);
    });

    it('ends user-input observation honestly and starts a new run for the continuation', async () => {
        const server = new FakeServer().reply(sse([
            statusUpdate('root', 'TASK_STATE_INPUT_REQUIRED', undefined,
                { kind: 'user_input', toolCallId: 'ask', message: '城市?' }),
        ]), sse([artifactUpdate('root', { artifactId: 'final', parts: [{ text: '北京天气' }] }),
            statusUpdate('root', 'TASK_STATE_COMPLETED')]));
        const { adapter, events, listener } = setup(server);
        const first = adapter.invoke({ input: 'hi' }, listener);
        await first.completion();
        expect(events.at(-1)).toMatchObject({ type: 'RUN_FINISHED', outcome: { type: 'interrupt',
            interrupts: [{ id: 'ask', reason: 'user_input' }] } });
        verify(events);
        const nextEvents: AgUiEvent[] = [];
        const next = adapter.continueInput({ relatedInvocationRef: first.invocationRef, input: '北京' },
            event => nextEvents.push(event));
        await next.completion();
        expect(next.invocationRef).not.toBe(first.invocationRef);
        expect(text(nextEvents, 'TEXT_MESSAGE_CONTENT')).toBe('北京天气');
        verify(nextEvents);
    });

    it('uses replacement notifications for non-append updates, not duplicate text', async () => {
        const server = new FakeServer().reply(sse([
            artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'old' }] }, false, true),
            artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'new' }] }, false, true),
            statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(text(events, 'TEXT_MESSAGE_CONTENT')).toBe('old');
        expect(events).toContainEqual(expect.objectContaining({ type: 'CUSTOM', name: 'openjiuwen.message.snapshot',
            value: expect.objectContaining({ content: 'new' }) }));
        verify(events);
    });

    it('preserves identical append deltas and deduplicates exact replacement replay', async () => {
        const first = artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'ha' }] });
        const server = new FakeServer().reply(sse([first, first,
            artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'ha' }] }, true),
            statusUpdate('root', 'TASK_STATE_COMPLETED')]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(text(events, 'TEXT_MESSAGE_CONTENT')).toBe('haha');
        verify(events);
    });

    it('applies an identical replacement again after intervening append deltas', async () => {
        const first = artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'a' }] });
        const server = new FakeServer().reply(sse([first,
            artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'b' }] }, true), first,
            statusUpdate('root', 'TASK_STATE_COMPLETED')]));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(text(events, 'TEXT_MESSAGE_CONTENT')).toBe('ab');
        expect(events).toContainEqual(expect.objectContaining({ type: 'CUSTOM', name: 'openjiuwen.message.snapshot',
            value: expect.objectContaining({ content: 'a' }) }));
        verify(events);
    });

    it('marks recovery gaps and reconciles Task snapshots without appending the full answer again', async () => {
        const server = new FakeServer().reply(sse([
            artifactUpdate('root', { artifactId: 'a', parts: [{ text: 'hello' }] }),
        ], { failAfter: true }), json(task('root', 'TASK_STATE_COMPLETED', {
            artifacts: [{ artifactId: 'a', parts: [{ text: 'hello world' }] }],
        })));
        const { adapter, events, listener } = setup(server);
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(text(events, 'TEXT_MESSAGE_CONTENT')).toBe('hello');
        expect(events.some(event => event.type === 'CUSTOM' && event.name === 'openjiuwen.output.partial')).toBe(true);
        expect(events).toContainEqual(expect.objectContaining({ type: 'CUSTOM', name: 'openjiuwen.output.snapshot',
            value: expect.objectContaining({ text: 'hello world', append: false }) }));
        verify(events);
    });

    it.each(['call', 'client'] as const)('reports %s close as observation failure, not remote Task cancellation', async target => {
        const server = new FakeServer().reply(sse([statusUpdate('root', 'TASK_STATE_WORKING')], { openEnded: true }));
        const { client, adapter, events, listener } = setup(server);
        const call = adapter.invoke({ input: 'hi' }, listener);
        await call.accepted();
        if (target === 'call') { call.close(); } else { client.close(); }
        await expect(call.completion()).rejects.toMatchObject({ code: 'CLOSED' });
        expect(events.at(-1)).toMatchObject({ type: 'RUN_ERROR', code: 'CLOSED' });
        expect(server.requests).toHaveLength(1);
        verify(events);
    });

    it.each(['FAILED', 'REJECTED', 'CANCELED'])('maps server %s without presenting success', async state => {
        const { adapter, events, listener } = setup(new FakeServer().reply(sse([statusUpdate('root', `TASK_STATE_${state}`)])));
        await adapter.invoke({ input: 'hi' }, listener).completion();
        expect(events.at(-1)).toMatchObject(state === 'CANCELED'
            ? { type: 'RUN_FINISHED', outcome: { type: 'cancelled' } } : { type: 'RUN_ERROR' });
        verify(events);
    });

    it('rejects non-streaming before sending a request', () => {
        const server = new FakeServer();
        const { adapter, listener } = setup(server);
        // @ts-expect-error Non-streaming modes are intentionally excluded from this API.
        expect(() => adapter.invoke({ input: 'hi', mode: 'BLOCKING' }, listener))
            .toThrow(expect.objectContaining({ code: 'INVALID_ARGUMENT' }));
        expect(server.requests).toHaveLength(0);
    });

    it.each([{ maxProjectionBytes: 32 }, { maxEntities: 1 }])('bounds projection state independently of the SDK: %j', async options => {
        const { adapter, events, listener } = setup(new FakeServer().reply(sse([
            core('a', 'llm_output', 'hello'), statusUpdate('root', 'TASK_STATE_COMPLETED'),
        ])), options);
        expect(await adapter.invoke({ input: 'hi' }, listener).completion()).toMatchObject({ taskState: 'COMPLETED' });
        expect(events.at(-1)).toMatchObject({ type: 'RUN_ERROR', code: 'RESOURCE_LIMIT' });
        verify(events);
    });

    it('isolates throwing renderers from tool execution and call settlement', async () => {
        const onListenerError = vi.fn();
        const { adapter } = setup(new FakeServer().reply(sse([statusUpdate('root', 'TASK_STATE_COMPLETED')])), { onListenerError });
        expect(await adapter.invoke({ input: 'hi' }, () => { throw new Error('UI failed'); }).completion())
            .toMatchObject({ taskState: 'COMPLETED' });
        expect(onListenerError).toHaveBeenCalled();
    });
});
