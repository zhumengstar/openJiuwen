/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { describe, expect, it } from 'vitest';
import type { CallTreeSnapshot } from '../src/index.js';
import { CallTreeReducer } from '../src/output/call-tree-reducer.js';
import type { AgentEvent, ProtocolArtifact } from '../src/protocol/frames.js';
import { utf8Bytes } from '../src/platform/values.js';

function reducer(): CallTreeReducer {
    const instance = new CallTreeReducer(() => 1, () => undefined);
    instance.bindRoot('root');
    return instance;
}

function current(instance: CallTreeReducer): CallTreeSnapshot {
    const tree = instance.current();
    if (undefined === tree) {
        throw new Error('no tree');
    }
    return tree;
}

function artifact(artifactId: string, text: string, event?: AgentEvent): ProtocolArtifact {
    const value: ProtocolArtifact = { artifactId, parts: [{ kind: 'text', text }], append: false, lastChunk: true,
        agentEventDeclared: true, controllerOutput: false };
    if (undefined !== event) {
        value.agentEvent = event;
    }
    return value;
}

function delegation(id: string, sourceAgent: string, sourceTask: string, targetAgent: string,
    targetTask: string): ProtocolArtifact {
    return artifact(id, 'delegate', { type: 'delegation', source: { agentId: sourceAgent, taskId: sourceTask },
        target: { agentId: targetAgent, taskId: targetTask } });
}

function output(id: string, agentId: string, taskId: string, text: string): ProtocolArtifact {
    return artifact(id, text, { type: 'output', source: { agentId, taskId } });
}

function status(id: string, agentId: string, taskId: string, state: string): ProtocolArtifact {
    return artifact(id, '', { type: 'status', source: { agentId, taskId }, state });
}

function rootOutput(id: string, text: string): ProtocolArtifact {
    return { artifactId: id, parts: [{ kind: 'text', text }], append: false, lastChunk: true,
        agentEventDeclared: false, controllerOutput: false };
}

function twoChildren(): CallTreeReducer {
    const instance = reducer();
    instance.accept(delegation('d1', 'agent-a', 'root', 'agent-b1', 'task-b1'));
    instance.accept(delegation('d2', 'agent-a', 'root', 'agent-b2', 'task-b2'));
    return instance;
}

function firstText(parts: readonly { kind: string }[]): string | undefined {
    const part = parts[0] as { kind: string; text?: string } | undefined;
    return part?.text;
}

describe('CallTreeReducer (ported from Java CallTreeReducerTest)', () => {
    it('replays output and child edge when parents arrive later', () => {
        const instance = reducer();
        instance.accept(output('c-output', 'agent-c', 'task-c', 'C first'));
        instance.accept(delegation('b-to-c', 'agent-b', 'task-b', 'agent-c', 'task-c'));
        instance.accept(delegation('root-to-b', 'agent-a', 'root', 'agent-b', 'task-b'));
        const tree = current(instance);
        const child = tree.root.children[0]?.children[0];
        expect(child?.key.taskId).toBe('task-c');
        expect(firstText(child?.artifacts[0]?.parts ?? [])).toBe('C first');
        expect(tree.completeness).toBe('LIVE');
    });

    it('keeps first artifact owner and degrades on cross-node conflict', () => {
        const instance = twoChildren();
        instance.accept(output('shared', 'agent-b1', 'task-b1', 'owner'));
        instance.accept(output('shared', 'agent-b2', 'task-b2', 'conflict'));
        const tree = current(instance);
        expect(tree.completeness).toBe('DEGRADED');
        expect(tree.diagnostics[0]?.code).toBe('ARTIFACT_OWNER_CONFLICT');
        expect(tree.root.children[0]?.artifacts).toHaveLength(1);
        expect(tree.root.children[1]?.artifacts).toHaveLength(0);
    });

    it('orphan frame keeps first artifact ownership', () => {
        const instance = twoChildren();
        instance.accept(output('shared', 'agent-c', 'task-c', 'orphan owner'));
        instance.accept(output('shared', 'agent-b1', 'task-b1', 'later conflict'));
        instance.accept(delegation('b2-to-c', 'agent-b2', 'task-b2', 'agent-c', 'task-c'));
        const tree = current(instance);
        expect(tree.completeness).toBe('DEGRADED');
        expect(tree.root.children[0]?.artifacts).toHaveLength(0);
        expect(firstText(tree.root.children[1]?.children[0]?.artifacts[0]?.parts ?? [])).toBe('orphan owner');
    });

    it('truncates an oversized artifact on a UTF-8 boundary and degrades only the tree', () => {
        const instance = reducer();
        const oversized = '中'.repeat(800_000);
        instance.accept(rootOutput('large', oversized));
        const tree = current(instance);
        const retained = firstText(tree.root.artifacts[0]?.parts ?? []) ?? '';
        expect(tree.completeness).toBe('DEGRADED');
        expect(utf8Bytes(retained)).toBeLessThanOrEqual(2 * 1024 * 1024);
        expect(oversized.startsWith(retained)).toBe(true);
    });

    it('unresolved orphan degrades the final snapshot', () => {
        const instance = reducer();
        instance.accept(output('orphan', 'agent-missing', 'task-missing', 'unassigned'));
        instance.close();
        expect(current(instance).completeness).toBe('DEGRADED');
    });

    it('status without state produces an agentEvent diagnostic', () => {
        const instance = reducer();
        instance.accept(artifact('bad-status', ''));
        const tree = current(instance);
        expect(tree.completeness).toBe('DEGRADED');
        expect(tree.diagnostics[0]?.code).toBe('AGENT_EVENT_INVALID');
    });

    it('tracks active sibling speakers and last observed alias', () => {
        const instance = twoChildren();
        instance.accept(output('b1-out', 'agent-b1', 'task-b1', 'b1'));
        instance.accept(output('b2-out', 'agent-b2', 'task-b2', 'b2'));
        const tree = current(instance);
        expect(tree.activeSpeakers.map((key) => key.taskId).sort()).toEqual(['task-b1', 'task-b2']);
        expect(tree.lastObservedSpeaker?.taskId).toBe('task-b2');
        expect(tree.currentSpeaker).toEqual(tree.lastObservedSpeaker);
        instance.accept(status('b1-input', 'agent-b1', 'task-b1', 'input_required'));
        expect(current(instance).activeSpeakers.map((key) => key.taskId)).toEqual(['task-b2']);
    });

    it('records speaking hierarchy violation without dropping output', () => {
        const instance = reducer();
        instance.accept(delegation('root-to-b', 'agent-a', 'root', 'agent-b', 'task-b'));
        instance.accept(output('b-out', 'agent-b', 'task-b', 'child'));
        instance.accept(rootOutput('root-out', 'root'));
        const tree = current(instance);
        expect(tree.diagnostics.some((d) => 'SPEAKING_HIERARCHY_VIOLATION' === d.code)).toBe(true);
        expect(tree.root.artifacts.length).toBeGreaterThan(0);
        expect(tree.root.children[0]?.artifacts.length).toBeGreaterThan(0);
    });

    it('repeated input does not increase revision', () => {
        const instance = twoChildren();
        const revision = current(instance).revision;
        instance.accept(delegation('d2', 'agent-a', 'root', 'agent-b2', 'task-b2'));
        expect(current(instance).revision).toBe(revision);
    });

    it('recovery always publishes partial and is idempotent', () => {
        const instance = reducer();
        instance.markPartialRecovery();
        const recovered = current(instance);
        expect(recovered.completeness).toBe('PARTIAL');
        expect(recovered.diagnostics.some((d) => 'RECOVERY_GAP_POSSIBLE' === d.code)).toBe(true);
        instance.markPartialRecovery();
        expect(current(instance).revision).toBe(recovered.revision);
    });

    it('replays the latest snapshot to new subscribers and returns frozen data', () => {
        const instance = twoChildren();
        const seen: CallTreeSnapshot[] = [];
        const unsubscribe = instance.subscribe((tree) => seen.push(tree));
        expect(seen).toHaveLength(1);
        expect(Object.isFrozen(seen[0])).toBe(true);
        unsubscribe();
        instance.accept(output('b1-out', 'agent-b1', 'task-b1', 'b1'));
        expect(seen).toHaveLength(1);
    });

    it('shares unchanged branches and artifacts while keeping older snapshots immutable', () => {
        const instance = twoChildren();
        instance.accept(output('b1-old', 'agent-b1', 'task-b1', 'retained'));
        const before = current(instance);
        instance.accept(output('b1-new', 'agent-b1', 'task-b1', 'new'));
        const after = current(instance);
        expect(after.root).not.toBe(before.root);
        expect(after.root.children[0]).not.toBe(before.root.children[0]);
        expect(after.root.children[1]).toBe(before.root.children[1]);
        expect(after.root.children[0]?.artifacts[0]).toBe(before.root.children[0]?.artifacts[0]);
        expect(before.root.children[0]?.artifacts).toHaveLength(1);
        expect(after.root.children[0]?.artifacts).toHaveLength(2);
        expect(Object.isFrozen(after.root.children)).toBe(true);
        expect(Object.isFrozen(after.root.children[0]?.artifacts)).toBe(true);
    });

    it('detaches incoming data and reuses frozen earlier parts when appending', () => {
        const instance = reducer();
        const data = { nested: { value: 'original' } };
        const first = { ...rootOutput('r', ''), parts: [{ kind: 'data' as const, data }], lastChunk: false };
        instance.accept(first);
        const before = current(instance);
        data.nested.value = 'mutated';
        instance.accept({ ...rootOutput('r', 'tail'), append: true });
        const after = current(instance);
        const oldArtifact = before.root.artifacts[0]!;
        const newArtifact = after.root.artifacts[0]!;
        expect(oldArtifact.parts).toHaveLength(1);
        expect(oldArtifact.complete).toBe(false);
        expect(newArtifact.parts).toHaveLength(2);
        expect(newArtifact.complete).toBe(true);
        expect(newArtifact.parts[0]).toBe(oldArtifact.parts[0]);
        expect(newArtifact.parts[0]).toEqual({ kind: 'data', data: { nested: { value: 'original' } } });
        expect(Object.isFrozen((newArtifact.parts[0] as { data: typeof data }).data.nested)).toBe(true);
    });

    it('reuses the tree for metadata changes and publishes status changes only once', () => {
        const instance = twoChildren();
        const before = current(instance);
        instance.markPartialRecovery();
        const partial = current(instance);
        expect(partial.root).toBe(before.root);
        expect(partial.revision).toBe(before.revision + 1);
        instance.accept(status('s1', 'agent-b1', 'task-b1', 'completed'));
        const completed = current(instance);
        expect(completed.root.children[0]?.state).toBe('completed');
        expect(completed.root.children[1]).toBe(partial.root.children[1]);
        expect(partial.root.children[0]?.state).toBeUndefined();
        instance.accept(status('s2', 'agent-b1', 'task-b1', 'completed'));
        instance.accept(status('s3', 'agent-b1', 'task-b1', 'working'));
        expect(current(instance)).toBe(completed);
    });

    it('does not publish a new revision for an equivalent replacement after an append', () => {
        const instance = reducer();
        instance.accept({ ...rootOutput('r', 'same'), append: true });
        const before = current(instance);
        instance.accept(rootOutput('r', 'same'));
        expect(current(instance)).toBe(before);
    });
});
