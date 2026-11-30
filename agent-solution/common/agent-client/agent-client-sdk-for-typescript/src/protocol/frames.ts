/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { TaskState } from '../api/types.js';
import {
    assignDefined, estimateBytes, isObject, nonBlank, path, scalarText, str, utf8Bytes, type JsonObject,
} from '../platform/values.js';
import { parseInterrupts, type Interrupt } from './interrupt.js';
import { mapState } from './states.js';

/** 产物分片。 */
export type ProtocolPart =
    | { kind: 'text'; text: string }
    | { kind: 'data'; data: unknown };

/** 合法的 agentEvent（同 Java AgentEvent.valid）。 */
export interface AgentEvent {
    type: 'delegation' | 'output' | 'status';
    source: { agentId: string; taskId: string };
    target?: { agentId: string; taskId: string };
    state?: string;
}

/** 归一化产物。 */
export interface ProtocolArtifact {
    artifactId: string;
    parts: ProtocolPart[];
    append: boolean;
    lastChunk: boolean;
    agentEvent?: AgentEvent;
    agentEventDeclared: boolean;
    controllerOutput: boolean;
}

/** 中立帧（同 Java A2aJsonCodec.Frame）。 */
export interface Frame {
    kind: 'task' | 'status' | 'artifact' | 'message';
    taskId?: string;
    state?: TaskState;
    rawState?: string;
    text?: string;
    interrupts: Interrupt[];
    errorCode?: string;
    artifact?: ProtocolArtifact;
    taskArtifacts: ProtocolArtifact[];
}

/**
 * 解析 JSON-RPC result 为中立帧（同 Java parseFrame）。
 *
 * @param result result 节点
 * @returns 帧；result 为空时返回 undefined
 */
export function parseFrame(result: unknown): Frame | undefined {
    if (!isObject(result)) {
        return undefined;
    }
    if ('artifactUpdate' in result || 'artifact-update' === str(result, 'kind')) {
        return parseArtifactUpdate(result);
    }
    if (isMessageResult(result)) {
        return parseMessage(result);
    }
    return parseStatusResult(result);
}

function isMessageResult(result: JsonObject): boolean {
    if (isObject(result.message) && !('status' in result) && !('task' in result) && !('statusUpdate' in result)) {
        return true;
    }
    return 'message' === str(result, 'kind') || (typeof result.messageId === 'string' && Array.isArray(result.parts)
        && !('status' in result));
}

function parseMessage(result: JsonObject): Frame {
    const message = isObject(result.message) ? result.message : result;
    const frame: Frame = { kind: 'message', interrupts: [], taskArtifacts: [] };
    assignDefined(frame, 'taskId', nonBlank(message, 'taskId'));
    assignDefined(frame, 'text', collectPartsText(path(message, 'parts')));
    return frame;
}

function parseArtifactUpdate(result: JsonObject): Frame {
    const wrapped = 'artifactUpdate' in result;
    const update = wrapped ? result.artifactUpdate : result;
    const artifactNode = path(update, 'artifact');
    const artifact = parseArtifact(artifactNode, true === path(update, 'append'), true === path(update, 'lastChunk'));
    const frame: Frame = { kind: 'artifact', interrupts: [], artifact, taskArtifacts: [] };
    assignDefined(frame, 'taskId', wrapped ? nonBlank(update, 'taskId')
        : nonBlank(result, 'id') ?? nonBlank(result, 'taskId'));
    return frame;
}

function parseStatusResult(result: JsonObject): Frame {
    const statusUpdate = isObject(result.statusUpdate) ? result.statusUpdate : undefined;
    const wrappedTask = isObject(result.task) ? result.task : undefined;
    const directTask = undefined === statusUpdate && undefined === wrappedTask
        && undefined !== nonBlank(result, 'id') && isObject(result.status) ? result : undefined;
    const taskNode = wrappedTask ?? directTask;
    let status: unknown;
    let taskId: string | undefined;
    if (undefined !== statusUpdate) {
        status = statusUpdate.status;
        taskId = nonBlank(statusUpdate, 'taskId');
    } else if (undefined !== taskNode) {
        status = taskNode.status;
        taskId = nonBlank(taskNode, 'id');
    } else {
        status = result.status;
        taskId = nonBlank(result, 'id') ?? nonBlank(result, 'taskId');
    }
    const frame: Frame = {
        kind: undefined !== taskNode ? 'task' : 'status',
        interrupts: parseInterrupts(taskNode ?? statusUpdate ?? result, status),
        taskArtifacts: undefined !== taskNode ? parseTaskArtifacts(taskNode) : [],
    };
    applyState(frame, scalarText(path(status, 'state')));
    assignDefined(frame, 'taskId', taskId);
    assignDefined(frame, 'text', collectPartsText(path(status, 'message', 'parts')));
    assignDefined(frame, 'errorCode', str(result, 'metadata', 'errorCode') ?? str(taskNode, 'metadata', 'errorCode'));
    return frame;
}

function applyState(frame: Frame, wire: string | undefined): void {
    const mapped = mapState(wire);
    if (undefined === mapped) {
        return;
    }
    frame.state = mapped.state;
    assignDefined(frame, 'rawState', mapped.raw);
}

function parseTaskArtifacts(task: JsonObject): ProtocolArtifact[] {
    const artifacts = task.artifacts;
    if (!Array.isArray(artifacts)) {
        return [];
    }
    return artifacts.map((artifact) => parseArtifact(artifact, false, true));
}

/**
 * 解析产物（同 Java parseArtifact）。
 *
 * @param node 产物节点
 * @param append 是否追加
 * @param lastChunk 是否最后一块
 * @returns 归一化产物
 */
export function parseArtifact(node: unknown, append: boolean, lastChunk: boolean): ProtocolArtifact {
    const parts: ProtocolPart[] = [];
    let controllerOutput = false;
    const partNodes = path(node, 'parts');
    if (Array.isArray(partNodes)) {
        for (const part of partNodes) {
            if (isObject(part) && 'text' in part) {
                parts.push({ kind: 'text', text: scalarText(part.text) ?? '' });
            } else if (isObject(part) && 'data' in part) {
                parts.push({ kind: 'data', data: part.data });
                controllerOutput = controllerOutput || 'controller_output' === str(part.data, 'type');
            } else {
                continue;
            }
        }
    }
    const agentEventNode = path(node, 'metadata', 'agentEvent');
    const artifact: ProtocolArtifact = {
        artifactId: nonBlank(node, 'artifactId') ?? `anonymous-${hashOf(JSON.stringify(node ?? null))}`,
        parts,
        append,
        lastChunk,
        agentEventDeclared: undefined !== agentEventNode && null !== agentEventNode,
        controllerOutput,
    };
    const event = parseAgentEvent(agentEventNode);
    if (undefined !== event) {
        artifact.agentEvent = event;
    }
    return artifact;
}

function parseAgentEvent(node: unknown): AgentEvent | undefined {
    if (!isObject(node)) {
        return undefined;
    }
    const type = str(node, 'type');
    const source = validRef(node.source);
    const target = validRef(node.target);
    const state = nonBlank(node, 'state');
    if ('delegation' === type && undefined !== source && undefined !== target) {
        return { type, source, target };
    } else if ('output' === type && undefined !== source) {
        return { type, source };
    } else if ('status' === type && undefined !== source && undefined !== state) {
        return { type, source, state };
    } else {
        return undefined;
    }
}

function validRef(node: unknown): { agentId: string; taskId: string } | undefined {
    const agentId = nonBlank(node, 'agentId');
    const taskId = nonBlank(node, 'taskId');
    return undefined !== agentId && undefined !== taskId ? { agentId, taskId } : undefined;
}

/**
 * 拼接分片文本：TextPart 的 text 与 DataPart 的 data.content（同 Java collectPartsText）。
 *
 * @param parts 分片数组节点
 * @returns 文本；没有文本时返回 undefined
 */
export function collectPartsText(parts: unknown): string | undefined {
    if (!Array.isArray(parts)) {
        return undefined;
    }
    let text = '';
    for (const part of parts) {
        if (isObject(part) && 'text' in part) {
            text += scalarText(part.text) ?? '';
        } else if (isObject(part) && 'data' in part) {
            text += scalarText(path(part.data, 'content')) ?? '';
        } else {
            continue;
        }
    }
    return '' === text ? undefined : text;
}

/**
 * 物化根 Agent 业务产物的文本（同 Java RootOutputReducer.appendText）。
 *
 * @param parts 分片
 * @returns 文本
 */
export function partsText(parts: readonly ProtocolPart[]): string {
    let text = '';
    for (const part of parts) {
        if ('text' === part.kind) {
            text += part.text;
        } else if (isObject(part.data) && undefined !== part.data.content && null !== part.data.content) {
            text += typeof part.data.content === 'string' ? part.data.content : JSON.stringify(part.data.content);
        } else {
            continue;
        }
    }
    return text;
}

function hashOf(text: string): string {
    let hash = 0;
    for (let i = 0; i < text.length; i++) {
        hash = (Math.imul(31, hash) + text.charCodeAt(i)) | 0;
    }
    return (hash >>> 0).toString(16);
}

/** 按统一口径计算协议分片的输出字节数。 */
export function protocolBytes(parts: readonly ProtocolPart[]): number {
    let bytes = 0;
    for (const part of parts) {
        bytes += 'text' === part.kind ? utf8Bytes(part.text) : estimateBytes(part.data);
    }
    return bytes;
}
