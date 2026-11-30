/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type {
    ArtifactSnapshot, CallTreeDiagnostic, CallTreeNode, CallTreeSnapshot, NodeKey, PartSnapshot,
} from '../api/types.js';
import { estimateBytes, frozenCopy, truncateUtf8, utf8Bytes } from '../platform/values.js';
import { protocolBytes, type AgentEvent, type ProtocolArtifact, type ProtocolPart } from '../protocol/frames.js';
import { isTerminal, mapAgentState } from '../protocol/states.js';

const MAX_NODES = 256;
const MAX_ORPHAN_EDGES = 512;
const MAX_ORPHAN_SIGNALS = 512;
const MAX_TREE_BYTES = 8 * 1024 * 1024;
const MAX_ARTIFACT_BYTES = 2 * 1024 * 1024;
const MAX_DIAGNOSTICS = 64;

type Completeness = CallTreeSnapshot['completeness'];
type SpeakingPhase = CallTreeSnapshot['speakingPhase'];

interface MutableArtifact {
    id: string;
    order: number;
    parts: PartSnapshot[];
    complete: boolean;
    bytes: number;
    snapshot?: ArtifactSnapshot;
}

interface MutableNode {
    key: NodeKey;
    delegationIntent?: string;
    state?: string;
    parent?: MutableNode;
    children: MutableNode[];
    artifacts: Map<string, MutableArtifact>;
    appliedArtifacts: Set<string>;
    snapshot?: CallTreeNode;
}

interface Pending {
    event: AgentEvent;
    artifact?: ProtocolArtifact;
    bytes: number;
}

function keyString(key: NodeKey): string {
    return `${key.agentId ?? ''}\u0000${key.taskId}`;
}

function refKey(ref: { agentId?: string; taskId: string }): NodeKey {
    return undefined === ref.agentId ? { taskId: ref.taskId } : { agentId: ref.agentId, taskId: ref.taskId };
}

function newNode(key: NodeKey): MutableNode {
    return { key, children: [], artifacts: new Map(), appliedArtifacts: new Set() };
}

/**
 * 单 invocation 的调用树归并器（移植 Java CallTreeReducer）。
 */
export class CallTreeReducer {
    private readonly nodes = new Map<string, MutableNode>();
    private readonly orphanEdges = new Map<string, Pending[]>();
    private readonly orphanSignals = new Map<string, Pending[]>();
    private readonly artifactOwnerTaskIds = new Map<string, string>();
    private readonly diagnostics: CallTreeDiagnostic[] = [];
    private readonly activeSpeakers = new Map<string, NodeKey>();
    private readonly listeners = new Set<(tree: CallTreeSnapshot) => void>();
    private root: MutableNode | undefined;
    private rootTaskId: string | undefined;
    private revision = 0;
    private completeness: Completeness = 'LIVE';
    private speakingPhase: SpeakingPhase = 'UNKNOWN';
    private currentSpeaker: NodeKey | undefined;
    private lastSignature: string | undefined;
    private latest: CallTreeSnapshot | undefined;
    private orphanEdgeCount = 0;
    private orphanSignalCount = 0;
    private treeBytes = 0;
    private orphanBytes = 0;
    private closed = false;

    /**
     * 构造归并器。
     *
     * @param now 时间源
     * @param onListenerError listener 抛错回调
     */
    constructor(private readonly now: () => number, private readonly onListenerError: (e: unknown) => void) {
    }

    /**
     * 绑定根 Task。
     *
     * @param taskId 根 Task 标识
     */
    bindRoot(taskId: string): void {
        if ('' === taskId.trim() || undefined !== this.root) {
            return;
        }
        this.rootTaskId = taskId;
        this.root = newNode({ taskId });
        this.nodes.set(keyString(this.root.key), this.root);
        this.publish();
    }

    /**
     * 接收一个产物。
     *
     * @param artifact 产物
     */
    accept(artifact: ProtocolArtifact): void {
        const root = this.root;
        if (undefined === root) {
            return;
        }
        if (artifact.controllerOutput) {
            if (this.claim(root.key.taskId, artifact.artifactId)) {
                this.speakingPhase = 'ROOT_SPEAKING';
                this.currentSpeaker = root.key;
                this.activeSpeakers.clear();
                this.activeSpeakers.set(keyString(root.key), root.key);
            }
            this.publish();
            return;
        }
        const event = artifact.agentEvent;
        if (undefined === event) {
            this.acceptPlain(root, artifact);
            return;
        }
        if ('delegation' === event.type) {
            this.acceptDelegation(event, artifact);
        } else if ('output' === event.type) {
            this.acceptOutput(event, artifact);
        } else {
            this.acceptStatus(event, artifact);
        }
        this.publish();
    }

    private acceptPlain(root: MutableNode, artifact: ProtocolArtifact): void {
        if (artifact.agentEventDeclared) {
            this.completeness = 'DEGRADED';
            this.diagnose('AGENT_EVENT_INVALID', 'agentEvent is missing required fields or uses an unsupported type',
                artifact.artifactId);
            this.publish();
            return;
        }
        if (this.mergeArtifact(root, artifact)) {
            this.markOutputSpeaker(root);
        }
        this.speakingPhase = 'ROOT_SPEAKING';
        this.publish();
    }

    private acceptDelegation(event: AgentEvent, artifact: ProtocolArtifact): void {
        const source = this.existingNode(event.source);
        if (undefined === source) {
            this.bufferEdge(event, artifact);
            return;
        }
        if (!this.claim(source.key.taskId, artifact.artifactId) || undefined === event.target) {
            return;
        }
        const target = this.createNode(event.target);
        if (undefined === target) {
            return;
        }
        if (source === target || isAncestor(target, source)) {
            this.completeness = 'DEGRADED';
            this.diagnose('CYCLE_DETECTED', 'delegation would create a cycle', artifact.artifactId);
            return;
        }
        if (undefined !== target.parent && target.parent !== source) {
            this.completeness = 'DEGRADED';
            this.diagnose('MULTIPLE_PARENTS', 'target already belongs to another parent', artifact.artifactId);
            return;
        }
        target.parent = source;
        if (!source.children.includes(target)) {
            source.children.push(target);
            invalidate(source);
        }
        if (undefined === target.delegationIntent) {
            const intent = artifact.parts.find((p): p is { kind: 'text'; text: string } => 'text' === p.kind);
            if (undefined !== intent) {
                target.delegationIntent = intent.text;
                invalidate(target);
            }
        }
        this.speakingPhase = 'WAITING_DESCENDANTS';
        this.activeSpeakers.delete(keyString(source.key));
        this.drainOrphans(target);
    }

    private acceptOutput(event: AgentEvent, artifact: ProtocolArtifact): void {
        const source = this.existingNode(event.source);
        if (undefined === source) {
            this.bufferSignal(event, artifact);
            return;
        }
        if (this.mergeArtifact(source, artifact)) {
            this.markOutputSpeaker(source);
        }
    }

    private mergeArtifact(source: MutableNode, artifact: ProtocolArtifact): boolean {
        if (!this.claim(source.key.taskId, artifact.artifactId)) {
            return false;
        }
        const identity = artifactIdentity(artifact);
        if (source.appliedArtifacts.has(identity)) {
            return false;
        }
        let current = source.artifacts.get(artifact.artifactId);
        if (undefined === current) {
            current = { id: artifact.artifactId, order: source.artifacts.size, parts: [], complete: false, bytes: 0 };
            source.artifacts.set(artifact.artifactId, current);
            invalidate(source);
        }
        const replacedBytes = artifact.append ? 0 : current.bytes;
        const artifactBudget = MAX_ARTIFACT_BYTES - (artifact.append ? current.bytes : 0);
        const treeBudget = MAX_TREE_BYTES - (this.treeBytes - replacedBytes);
        const bounded = boundedParts(artifact.parts, Math.max(0, Math.min(artifactBudget, treeBudget)));
        const partsChanged = artifact.append ? 0 < bounded.parts.length : !sameParts(current.parts, bounded.parts);
        if (partsChanged || (artifact.lastChunk && !current.complete)) {
            current.snapshot = undefined;
            invalidate(source);
        }
        if (!artifact.append) {
            current.parts = [];
            this.treeBytes -= current.bytes;
            current.bytes = 0;
        }
        // 只冻结新到的分片；已发出的快照可以安全共享这些值。
        current.parts.push(...frozenCopy(bounded.parts));
        current.bytes += bounded.bytes;
        this.treeBytes += bounded.bytes;
        current.complete = current.complete || artifact.lastChunk;
        if (bounded.truncated) {
            this.completeness = 'DEGRADED';
            this.diagnose(artifactBudget <= treeBudget ? 'ARTIFACT_LIMIT_EXCEEDED' : 'TREE_LIMIT_EXCEEDED',
                'artifact or tree byte limit exceeded', artifact.artifactId);
        }
        source.appliedArtifacts.add(identity);
        return true;
    }

    private acceptStatus(event: AgentEvent, artifact: ProtocolArtifact | undefined): void {
        const source = this.existingNode(event.source);
        if (undefined === source) {
            this.bufferSignal(event, artifact);
            return;
        }
        if (undefined !== artifact && !this.claim(source.key.taskId, artifact.artifactId)) {
            return;
        }
        const state = mapAgentState(event.state);
        if (source.state !== event.state && (!isTerminal(mapAgentState(source.state)) || isTerminal(state))) {
            source.state = event.state;
            invalidate(source);
        }
        if (isTerminal(state) || 'INPUT_REQUIRED' === state) {
            this.activeSpeakers.delete(keyString(source.key));
        }
    }

    private claim(taskId: string, artifactId: string): boolean {
        const owner = this.artifactOwnerTaskIds.get(artifactId);
        if (undefined === owner) {
            this.artifactOwnerTaskIds.set(artifactId, taskId);
            return true;
        }
        if (owner !== taskId) {
            this.completeness = 'DEGRADED';
            this.diagnose('ARTIFACT_OWNER_CONFLICT', `artifactId is already owned by task ${owner}`, artifactId);
            return false;
        }
        return true;
    }

    private existingNode(ref: { agentId: string; taskId: string }): MutableNode | undefined {
        const key = refKey(ref);
        const found = this.nodes.get(keyString(key));
        if (undefined !== found) {
            return found;
        }
        const root = this.root;
        if (undefined !== root && ref.taskId === this.rootTaskId) {
            const previous = keyString(root.key);
            this.nodes.delete(previous);
            root.key = key;
            invalidate(root);
            this.nodes.set(keyString(key), root);
            if (undefined !== this.currentSpeaker && this.currentSpeaker.taskId === this.rootTaskId) {
                this.currentSpeaker = key;
            }
            if (this.activeSpeakers.delete(previous)) {
                this.activeSpeakers.set(keyString(key), key);
            }
            return root;
        }
        return undefined;
    }

    private createNode(ref: { agentId: string; taskId: string }): MutableNode | undefined {
        const found = this.existingNode(ref);
        if (undefined !== found) {
            return found;
        }
        if (this.nodes.size >= MAX_NODES) {
            this.completeness = 'DEGRADED';
            this.diagnose('TREE_LIMIT_EXCEEDED', 'call tree node limit exceeded');
            return undefined;
        }
        const created = newNode(refKey(ref));
        this.nodes.set(keyString(created.key), created);
        return created;
    }

    private bufferEdge(event: AgentEvent, artifact: ProtocolArtifact): void {
        if (this.orphanEdgeCount >= MAX_ORPHAN_EDGES) {
            this.completeness = 'DEGRADED';
            this.diagnose('ORPHAN_LIMIT_EXCEEDED', 'orphan edge limit exceeded', artifact.artifactId);
            return;
        }
        this.diagnose('PARENT_NOT_FOUND', 'delegation source not observed yet', artifact.artifactId);
        if (!this.claim(event.source.taskId, artifact.artifactId)) {
            return;
        }
        const buffered = this.bufferArtifact(artifact);
        pushTo(this.orphanEdges, keyString(refKey(event.source)), { event, artifact: buffered.artifact,
            bytes: buffered.bytes });
        this.orphanEdgeCount++;
        this.orphanBytes += buffered.bytes;
    }

    private bufferSignal(event: AgentEvent, artifact: ProtocolArtifact | undefined): void {
        if (this.orphanSignalCount >= MAX_ORPHAN_SIGNALS) {
            this.completeness = 'DEGRADED';
            this.diagnose('ORPHAN_LIMIT_EXCEEDED', 'orphan signal limit exceeded', artifact?.artifactId);
            return;
        }
        this.diagnose('PARENT_NOT_FOUND', 'signal source not observed yet', artifact?.artifactId);
        if (undefined !== artifact && !this.claim(event.source.taskId, artifact.artifactId)) {
            return;
        }
        const buffered = undefined === artifact ? { artifact: undefined, bytes: 0 } : this.bufferArtifact(artifact);
        pushTo(this.orphanSignals, keyString(refKey(event.source)), { event, artifact: buffered.artifact,
            bytes: buffered.bytes });
        this.orphanSignalCount++;
        this.orphanBytes += buffered.bytes;
    }

    private bufferArtifact(artifact: ProtocolArtifact): { artifact: ProtocolArtifact; bytes: number } {
        const available = Math.max(0, Math.min(MAX_ARTIFACT_BYTES, MAX_TREE_BYTES - this.treeBytes - this.orphanBytes));
        let bytes = protocolBytes(artifact.parts);
        let parts = artifact.parts;
        if (bytes > available) {
            this.completeness = 'DEGRADED';
            this.diagnose('TREE_LIMIT_EXCEEDED', 'orphan/tree byte limit exceeded', artifact.artifactId);
            parts = [];
            bytes = 0;
        }
        return { artifact: { ...artifact, parts }, bytes };
    }

    private drainOrphans(node: MutableNode): void {
        const key = keyString(node.key);
        const signals = this.orphanSignals.get(key);
        if (undefined !== signals) {
            this.orphanSignals.delete(key);
            this.orphanSignalCount -= signals.length;
            for (const signal of signals) {
                this.orphanBytes -= signal.bytes;
                if ('output' === signal.event.type && undefined !== signal.artifact) {
                    this.acceptOutput(signal.event, signal.artifact);
                } else {
                    this.acceptStatus(signal.event, signal.artifact);
                }
            }
        }
        const edges = this.orphanEdges.get(key);
        if (undefined !== edges) {
            this.orphanEdges.delete(key);
            this.orphanEdgeCount -= edges.length;
            for (const edge of edges) {
                this.orphanBytes -= edge.bytes;
                if (undefined !== edge.artifact) {
                    this.acceptDelegation(edge.event, edge.artifact);
                }
            }
        }
    }

    /** 断线恢复后标记可能缺失增量。 */
    markPartialRecovery(): void {
        if ('DEGRADED' !== this.completeness) {
            this.completeness = 'PARTIAL';
            this.diagnose('RECOVERY_GAP_POSSIBLE', 'streaming recovery may have missed in-flight events');
            this.publish();
        }
    }

    /**
     * 根节点状态更新。
     *
     * @param state SDK 状态名
     */
    updateRootState(state: string): void {
        const root = this.root;
        if (undefined === root) {
            return;
        }
        const value = state.toLowerCase();
        const mapped = mapAgentState(value);
        if (!isTerminal(mapAgentState(root.state)) || isTerminal(mapped)) {
            if (root.state !== value) {
                root.state = value;
                invalidate(root);
            }
            if (isTerminal(mapped) || 'INPUT_REQUIRED' === mapped) {
                this.activeSpeakers.delete(keyString(root.key));
            }
            this.publish();
        }
    }

    /**
     * 当前快照。
     *
     * @returns 最新快照
     */
    current(): CallTreeSnapshot | undefined {
        return this.latest;
    }

    /**
     * 订阅快照；已有快照时立即补发最新值。
     *
     * @param listener 回调
     * @returns 退订函数
     */
    subscribe(listener: (tree: CallTreeSnapshot) => void): () => void {
        this.listeners.add(listener);
        if (undefined !== this.latest) {
            this.deliver(listener, this.latest);
        }
        return () => {
            this.listeners.delete(listener);
        };
    }

    /** 关闭；有未补挂的孤儿时降级并诊断。 */
    close(): void {
        if (this.closed) {
            return;
        }
        if (0 < this.orphanEdgeCount || 0 < this.orphanSignalCount) {
            this.completeness = 'DEGRADED';
            this.diagnose('UNRESOLVED_ORPHAN', 'call tree closed with unresolved orphan edges or signals');
            this.publish();
        }
        this.closed = true;
        this.listeners.clear();
    }

    private markOutputSpeaker(source: MutableNode): void {
        for (const speaker of this.activeSpeakers.values()) {
            const active = this.nodes.get(keyString(speaker));
            if (undefined !== active && active !== source
                && (isAncestor(source, active) || isAncestor(active, source))) {
                this.diagnose('SPEAKING_HIERARCHY_VIOLATION',
                    'ancestor and descendant produced output without a control boundary');
                break;
            }
        }
        this.activeSpeakers.set(keyString(source.key), source.key);
        this.currentSpeaker = source.key;
        this.speakingPhase = source === this.root ? 'ROOT_SPEAKING' : 'DESCENDANT_SPEAKING';
    }

    private publish(): void {
        if (undefined === this.root || this.closed) {
            return;
        }
        const rootSnapshot = snapshotOf(this.root);
        const active = frozenCopy([...this.activeSpeakers.values()]);
        // 只比较有界的元数据，不为了发快照去序列化历史输出。
        const signature = JSON.stringify([this.completeness, this.speakingPhase, active,
            this.currentSpeaker, this.diagnostics]);
        if (rootSnapshot === this.latest?.root && signature === this.lastSignature) {
            return;
        }
        this.lastSignature = signature;
        this.revision++;
        const snapshot: CallTreeSnapshot = {
            root: rootSnapshot,
            revision: this.revision,
            completeness: this.completeness,
            speakingPhase: this.speakingPhase,
            activeSpeakers: active,
            observedAt: this.now(),
            diagnostics: frozenCopy(this.diagnostics),
        };
        if (undefined !== this.currentSpeaker) {
            snapshot.currentSpeaker = frozenCopy(this.currentSpeaker);
            snapshot.lastObservedSpeaker = snapshot.currentSpeaker;
        }
        this.latest = Object.freeze(snapshot);
        for (const listener of [...this.listeners]) {
            this.deliver(listener, this.latest);
        }
    }

    private deliver(listener: (tree: CallTreeSnapshot) => void, tree: CallTreeSnapshot): void {
        try {
            listener(tree);
        } catch (thrown) {
            this.onListenerError(thrown);
        }
    }

    private diagnose(code: string, message: string, artifactId?: string): void {
        if (this.diagnostics.length >= MAX_DIAGNOSTICS) {
            return;
        }
        const exists = this.diagnostics.some((d) => d.code === code && d.message === message
            && d.artifactId === artifactId);
        if (!exists) {
            const diagnostic: CallTreeDiagnostic = { code, message };
            if (undefined !== artifactId) {
                diagnostic.artifactId = artifactId;
            }
            this.diagnostics.push(diagnostic);
        }
    }
}

function pushTo(map: Map<string, Pending[]>, key: string, pending: Pending): void {
    const list = map.get(key);
    if (undefined === list) {
        map.set(key, [pending]);
    } else {
        list.push(pending);
    }
}

function isAncestor(maybeAncestor: MutableNode, node: MutableNode): boolean {
    for (let current = node.parent; undefined !== current; current = current.parent) {
        if (current === maybeAncestor) {
            return true;
        }
    }
    return false;
}

function snapshotOf(node: MutableNode): CallTreeNode {
    if (undefined !== node.snapshot) {
        return node.snapshot;
    }
    const artifacts = Object.freeze([...node.artifacts.values()].map((a) => {
        a.snapshot ??= Object.freeze({ artifactId: a.id, parts: Object.freeze([...a.parts]),
            complete: a.complete, firstSeenOrder: a.order });
        return a.snapshot;
    }));
    const out: CallTreeNode = { key: frozenCopy(node.key), artifacts,
        children: Object.freeze(node.children.map(snapshotOf)) };
    if (undefined !== node.delegationIntent) {
        out.delegationIntent = node.delegationIntent;
    }
    if (undefined !== node.state) {
        out.state = node.state;
    }
    node.snapshot = Object.freeze(out);
    return node.snapshot;
}

/** Invalidate only the changed node and its ancestors; siblings keep their immutable snapshots. */
function invalidate(node: MutableNode): void {
    for (let current: MutableNode | undefined = node; undefined !== current; current = current.parent) {
        current.snapshot = undefined;
    }
}

/** Replacement equality is local to the incoming artifact, never the accumulated tree. */
function sameParts(left: readonly PartSnapshot[], right: readonly PartSnapshot[]): boolean {
    return left.length === right.length && left.every((part, index) => JSON.stringify(part) === JSON.stringify(right[index]));
}

function boundedParts(parts: readonly ProtocolPart[], available: number):
    { parts: PartSnapshot[]; bytes: number; truncated: boolean } {
    const result: PartSnapshot[] = [];
    let used = 0;
    let truncated = false;
    for (const part of parts) {
        if ('text' === part.kind) {
            const value = truncateUtf8(part.text, available - used);
            if ('' !== value || '' === part.text) {
                result.push({ kind: 'text', text: value });
            }
            const bytes = utf8Bytes(value);
            used += bytes;
            truncated = truncated || bytes < utf8Bytes(part.text);
        } else {
            const bytes = estimateBytes(part.data);
            if (bytes <= available - used) {
                result.push({ kind: 'data', data: part.data });
                used += bytes;
            } else {
                truncated = true;
            }
        }
    }
    return { parts: result, bytes: used, truncated };
}

function artifactIdentity(artifact: ProtocolArtifact): string {
    const text = JSON.stringify([artifact.artifactId, artifact.parts, artifact.append, artifact.lastChunk,
        artifact.agentEvent ?? null, artifact.agentEventDeclared, artifact.controllerOutput]);
    let h1 = 0x811c9dc5;
    let h2 = 0x01000193;
    for (let i = 0; i < text.length; i++) {
        const c = text.charCodeAt(i);
        h1 = Math.imul(h1 ^ c, 0x01000193);
        h2 = Math.imul(h2 ^ c, 0x5bd1e995);
    }
    return `${text.length}:${(h1 >>> 0).toString(16)}:${(h2 >>> 0).toString(16)}`;
}
