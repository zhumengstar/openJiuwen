/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { InvocationMode, InvocationSnapshot, ProducerKey } from '../api/types.js';
import type { EventBody } from '../events/dispatcher.js';
import { assignDefined, frozenCopy, isObject, utf8Bytes } from '../platform/values.js';
import { protocolBytes, type ProtocolArtifact, type ProtocolPart } from '../protocol/frames.js';
import { mapLooseState } from '../protocol/states.js';
import { CallTreeReducer } from './call-tree-reducer.js';
import { RootOutputReducer } from './root-output-reducer.js';
import { ToolOutputReducer } from './tool-output-reducer.js';

/** 当前调用的输出接收端；预算与归集共享，历史调用的完整性和状态文本各自保留。 */
export interface OutputContext {
    taskId?: string;
    lastStatusText?: string;
    outputCompleteness: InvocationSnapshot['outputCompleteness'];
    emit(body: EventBody): void;
    diagnostic(code: string, message: string): void;
}

/** 同一 Task 的输出归集与预算；不拥有网络、调度、工具准入或计时器。 */
export class OutputAccumulator {
    readonly callTree?: CallTreeReducer;
    readonly rootOutput = new RootOutputReducer();
    private readonly toolOutput = new ToolOutputReducer();
    private readonly budget = { bytes: 0, statusBytes: 0, limited: false, lastStatusText: undefined as string | undefined };

    constructor(mode: InvocationMode, private readonly maxBytes: number, now: () => number,
        onListenerError: (error: unknown) => void) {
        if ('STREAMING' === mode) {
            this.callTree = new CallTreeReducer(now, onListenerError);
        }
    }

    /** Message 与状态文本使用相同预算，但只有 Message 发出 output 事件。 */
    applyMessage(inv: OutputContext, text: string | undefined): void {
        if (undefined !== text && this.retainStatusText(inv, text)) {
            this.emitOutput(inv, rootProducer(inv), undefined, { kind: 'text', text }, false, true);
        }
    }

    retainStatusText(inv: OutputContext, text: string): boolean {
        if (this.budget.limited) {
            return false;
        }
        // 重复的 GetTask 快照不能把同一段已保留文本再次计入预算。
        if (text !== this.budget.lastStatusText) {
            const bytes = utf8Bytes(text);
            if (!this.reserveOutput(inv, bytes)) {
                return false;
            }
            this.budget.statusBytes += bytes;
            this.budget.lastStatusText = text;
        }
        inv.lastStatusText = text;
        return true;
    }

    applyArtifact(inv: OutputContext, artifact: ProtocolArtifact): void {
        const event = artifact.agentEvent;
        if ('delegation' === event?.type || (artifact.agentEventDeclared && undefined === event)) {
            this.callTree?.accept(artifact);
            if ('delegation' === event?.type && undefined !== event.target) {
                const intent = artifact.parts.find(part => part.kind === 'text');
                inv.emit({ type: 'agent.delegation', source: event.source, target: event.target,
                    ...(intent?.kind === 'text' ? { intent: intent.text } : {}) });
            }
            return;
        }
        if ('status' === event?.type) {
            this.callTree?.accept(artifact);
            inv.emit({ type: 'status', taskState: mapLooseState(event.state ?? '').state, producer: event.source });
            return;
        }
        if (!this.reserveOutput(inv, protocolBytes(artifact.parts))) {
            return;
        }
        this.callTree?.accept(artifact);
        this.rootOutput.accept(artifact);
        const producer = event?.source ?? rootProducer(inv);
        const last = artifact.parts.length - 1;
        artifact.parts.forEach((part, index) => {
            this.emitOutput(inv, producer, artifact.artifactId, part, artifact.append || 0 < index,
                artifact.lastChunk && index === last);
        });
    }

    private emitOutput(inv: OutputContext, producer: ProducerKey | undefined, artifactId: string | undefined,
        part: ProtocolPart, append: boolean, lastChunk: boolean): void {
        if ('data' === part.kind) {
            const tool = this.toolOutput.accept(producer, part.data);
            if (tool.handled) {
                if (undefined !== tool.view) {
                    inv.emit({ type: 'tool.output', view: tool.view, change: tool.change });
                }
                return;
            }
        }
        const body: Extract<EventBody, { type: 'output' }> = { type: 'output', append,
            lastChunk };
        assignDefined(body, 'producer', producer);
        assignDefined(body, 'artifactId', artifactId);
        if ('text' === part.kind) {
            body.text = part.text;
        } else {
            body.data = frozenCopy(part.data);
            const index = isObject(part.data) ? part.data.index : undefined;
            assignDefined(body, 'index', typeof index === 'number' ? index : undefined);
        }
        inv.emit(body);
    }

    applyTaskSnapshot(inv: OutputContext, artifacts: readonly ProtocolArtifact[]): void {
        const budget = this.budget;
        if (budget.limited) {
            return;
        }
        let bytes = 0;
        for (const artifact of artifacts) {
            bytes += protocolBytes(artifact.parts);
        }
        if (budget.statusBytes + bytes > this.maxBytes) {
            this.limitOutput(inv);
            return;
        }
        budget.bytes = Math.max(budget.bytes, budget.statusBytes + bytes);
        this.rootOutput.replaceWithTaskSnapshot(artifacts);
        inv.emit({ type: 'output.snapshot', text: this.rootOutput.currentText() });
        for (const artifact of artifacts) {
            this.callTree?.accept(artifact);
        }
    }

    private reserveOutput(inv: OutputContext, bytes: number): boolean {
        const budget = this.budget;
        if (budget.limited) {
            return false;
        }
        if (budget.bytes + bytes > this.maxBytes) {
            this.limitOutput(inv);
            return false;
        }
        budget.bytes += bytes;
        return true;
    }

    private limitOutput(inv: OutputContext): void {
        const limit = this.maxBytes;
        this.budget.limited = true;
        inv.outputCompleteness = 'PARTIAL';
        inv.diagnostic('RESOURCE_LIMIT', `output exceeded ${limit} bytes; further output is no longer accumulated`);
    }

}

function rootProducer(inv: OutputContext): ProducerKey | undefined {
    return undefined === inv.taskId ? undefined : { taskId: inv.taskId };
}
