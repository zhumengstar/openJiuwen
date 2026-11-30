/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { GetTaskRequest, SendMessageRequest, StreamResponse, SubscribeToTaskRequest } from '@a2a-js/sdk';
import { describe, expect, it } from 'vitest';
import {
    buildCreate, buildGet, buildResume, buildSubscribe, confirmationParts, targetedParts,
} from '../src/protocol/encode.js';
import { parseFrame } from '../src/protocol/frames.js';
import { classifyPending } from '../src/core/round.js';

/** proto3 JSON 会省略默认值 false；比较前去掉。 */
function withoutDefaults(params: Record<string, unknown>): Record<string, unknown> {
    const copy = JSON.parse(JSON.stringify(params)) as Record<string, any>;
    if (false === copy.configuration?.returnImmediately) {
        copy.configuration = {};
    }
    return copy;
}

function canonicalRequest(params: Record<string, unknown>): unknown {
    return SendMessageRequest.toJSON(SendMessageRequest.fromJSON(params));
}

function canonicalStream(result: unknown): unknown {
    return StreamResponse.toJSON(StreamResponse.fromJSON(result));
}

describe('requests survive the official A2A 1.0 codec', () => {
    const tools = [{ name: 'lookup', description: 'find', inputSchema: { type: 'object' } }];

    it.each(['BLOCKING', 'ASYNC', 'STREAMING'] as const)('create %s', (mode) => {
        const call = buildCreate({ mode, messageId: 'inv-1', conversationId: 'conv-1', input: 'hi', agentId: 'a',
            clientTools: tools, attributes: { traceId: 't' } });
        expect(canonicalRequest(call.params)).toEqual(withoutDefaults(call.params));
    });

    it('tool results, user input and confirmations', () => {
        const partsList = [
            targetedParts([{ toolCallId: 'c1', text: '{"toolCallId":"c1","status":"ok","result":1}' }]),
            [{ text: 'free text' }],
            confirmationParts('reject', 'g1', 'no'),
        ];
        for (const parts of partsList) {
            const call = buildResume({ mode: 'BLOCKING', messageId: 'm', conversationId: 'conv-1', taskId: 't-1',
                parts });
            expect(canonicalRequest(call.params)).toEqual(withoutDefaults(call.params));
        }
    });

    it('GetTask and SubscribeToTask', () => {
        expect(GetTaskRequest.toJSON(GetTaskRequest.fromJSON(buildGet('t-1').params))).toEqual({ id: 't-1' });
        expect(SubscribeToTaskRequest.toJSON(SubscribeToTaskRequest.fromJSON(buildSubscribe('t-1').params)))
            .toEqual({ id: 't-1' });
    });
});

describe('canonical official responses parse into the expected frames', () => {
    it('statusUpdate with a client_tool interrupt', () => {
        const wire = canonicalStream({ statusUpdate: { taskId: 't-1', contextId: 'conv-1', status: {
            state: 'TASK_STATE_INPUT_REQUIRED', message: { role: 'ROLE_AGENT', messageId: 's', parts: [{ text: 'run' }],
                metadata: { _interrupt: { kind: 'client_tool', toolCallId: 'c1', toolName: 'lookup',
                    arguments: { q: 'x' } } } } } } });
        const frame = parseFrame(wire);
        expect(frame).toMatchObject({ kind: 'status', taskId: 't-1', state: 'INPUT_REQUIRED', text: 'run' });
        expect(frame && classifyPending(frame, () => undefined)).toEqual({ kind: 'client_tool', items: [
            { toolCallId: 'c1', toolName: 'lookup', arguments: { q: 'x' } }] });
    });

    it('artifactUpdate with an agentEvent (lastChunk default omitted)', () => {
        const wire = canonicalStream({ artifactUpdate: { taskId: 't-1', append: true, lastChunk: false, artifact: {
            artifactId: 'a1', parts: [{ text: 'he' }, { data: { content: 'llo' } }], metadata: { agentEvent: {
                type: 'output', source: { agentId: 'c', taskId: 'ct' } } } } } });
        const frame = parseFrame(wire);
        expect(frame?.artifact).toMatchObject({ artifactId: 'a1', append: true, lastChunk: false,
            agentEvent: { type: 'output', source: { agentId: 'c', taskId: 'ct' } } });
    });

    it('task snapshot with artifacts', () => {
        const wire = canonicalStream({ task: { id: 't-1', contextId: 'conv-1', status: {
            state: 'TASK_STATE_COMPLETED' }, artifacts: [{ artifactId: 'r', parts: [{ text: 'done' }] }] } });
        const frame = parseFrame(wire);
        expect(frame).toMatchObject({ kind: 'task', state: 'COMPLETED' });
        expect(frame?.taskArtifacts[0]?.parts).toEqual([{ kind: 'text', text: 'done' }]);
    });
});
