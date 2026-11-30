/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it } from 'vitest';
import { classifyPending } from '../src/core/round.js';
import { parseFrame } from '../src/protocol/frames.js';
import { parseInterrupts } from '../src/protocol/interrupt.js';
import { mapAgentState, mapLooseState, mapState } from '../src/protocol/states.js';

describe('state mapping', () => {
    it.each([
        ['TASK_STATE_COMPLETED', 'COMPLETED', 'COMPLETED', 'COMPLETED'],
        ['task_state_completed', 'UNKNOWN', 'COMPLETED', 'UNKNOWN'],
        [' Working ', 'UNKNOWN', 'WORKING', 'WORKING'],
        ['input_required', 'UNKNOWN', 'INPUT_REQUIRED', 'INPUT_REQUIRED'],
        ['input-required', 'INPUT_REQUIRED', 'INPUT_REQUIRED', 'INPUT_REQUIRED'],
        ['TASK_STATE_CANCELLED', 'CANCELED', 'CANCELED', 'CANCELED'],
        ['paused', 'UNKNOWN', 'UNKNOWN', 'UNKNOWN'],
    ])('preserves strict, display and tree compatibility for %s', (wire, strict, loose, tree) => {
        expect(mapState(wire)?.state).toBe(strict);
        expect(mapLooseState(wire).state).toBe(loose);
        expect(mapAgentState(wire)).toBe(tree);
    });

    it('maps proto and legacy forms and keeps unknown raw values', () => {
        expect(mapState('TASK_STATE_INPUT_REQUIRED')?.state).toBe('INPUT_REQUIRED');
        expect(mapState('input-required')?.state).toBe('INPUT_REQUIRED');
        expect(mapState('TASK_STATE_CANCELLED')?.state).toBe('CANCELED');
        expect(mapState('paused')).toEqual({ state: 'UNKNOWN', raw: 'paused' });
        expect(mapLooseState('input_required').state).toBe('INPUT_REQUIRED');
    });
});

describe('interrupt parsing', () => {
    it('reads items, payload.value and defaults missing kind to client_tool', () => {
        const status = { state: 'TASK_STATE_INPUT_REQUIRED', message: { metadata: { _interrupt: { items: [
            { toolCallId: 'c1', toolName: 'a', arguments: { x: 1 } },
            { payload: { value: { kind: 'user_input', toolCallId: 'u1', message: 'why?' } } },
            { kind: 42, toolCallId: 'z' },
        ] } } } };
        const interrupts = parseInterrupts({}, status);
        expect(interrupts.map((i) => i.kind)).toEqual(['client_tool', 'user_input', 'unsupported']);
        expect(interrupts[0]?.arguments).toEqual({ x: 1 });
        expect(interrupts[1]?.prompt).toBe('why?');
    });

    it('classifies mixed client_tool and user_input as MIXED', () => {
        const frame = parseFrame({ statusUpdate: { taskId: 't', status: { state: 'TASK_STATE_INPUT_REQUIRED',
            message: { metadata: { _interrupt: { items: [{ kind: 'client_tool', toolCallId: 'c1', toolName: 'a' },
                { kind: 'user_input', toolCallId: 'u1' }] } } } } } });
        expect(frame && classifyPending(frame, () => undefined).kind).toBe('mixed');
    });

    it('degrades a client_tool without target to user input with a diagnostic', () => {
        const frame = parseFrame({ statusUpdate: { taskId: 't', status: { state: 'TASK_STATE_INPUT_REQUIRED',
            message: { parts: [{ text: 'please answer' }], metadata: { _interrupt: { kind: 'client_tool' } } } } } });
        const codes: string[] = [];
        const pending = frame && classifyPending(frame, (d) => codes.push(d.code));
        expect(pending).toEqual({ kind: 'user_input', items: [{ prompt: 'please answer' }] });
        expect(codes).toContain('INPUT_RESUME_TARGET_MISSING');
    });

    it('parses confirmations with unknown risk', () => {
        const interrupts = parseInterrupts({}, { message: { metadata: { _interrupt: { kind: 'tool_permission_ask',
            toolCallId: 'g', toolName: 'shell', context: { guardrail_ask: { command_summary: 'ls',
                matched_rules: [], file_guard_hits: [], decision: 'ask', risk_hint: 'Severe',
                actions: ['allow', 'reject', 'later'] } } } } } });
        const confirmation = interrupts[0]?.confirmation;
        expect(confirmation?.risk).toBe('UNKNOWN');
        expect(confirmation?.rawRisk).toBe('Severe');
        expect(confirmation?.allowedActions).toEqual(['allow', 'reject']);
        expect(interrupts[0]?.diagnostics.map((d) => d.code)).toEqual(['UNKNOWN_ACTION', 'UNKNOWN_RISK']);
    });
});

describe('frames', () => {
    it('parses wrapped task, direct task, status update and legacy artifact update', () => {
        expect(parseFrame({ task: { id: 't', status: { state: 'TASK_STATE_WORKING' } } })).toMatchObject(
            { kind: 'task', taskId: 't', state: 'WORKING' });
        expect(parseFrame({ id: 't', status: { state: 'completed' } })).toMatchObject({ kind: 'task',
            state: 'COMPLETED' });
        expect(parseFrame({ kind: 'artifact-update', taskId: 't', artifact: { artifactId: 'a',
            parts: [{ text: 'x' }] } })).toMatchObject({ kind: 'artifact', taskId: 't',
            artifact: { artifactId: 'a', parts: [{ kind: 'text', text: 'x' }] } });
        expect(parseFrame({ message: { messageId: 'm', parts: [{ text: 'hi' }] } })).toMatchObject(
            { kind: 'message', text: 'hi' });
    });
});
