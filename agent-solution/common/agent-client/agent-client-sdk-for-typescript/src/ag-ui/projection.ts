/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ClientEvent, InvocationCall, InvocationSnapshot, ProducerKey, ToolOutputChange, ToolOutputView } from '../api/types.js';
import { frozenCopy, isObject, thrownMessage, utf8Bytes } from '../platform/values.js';
import type { AgUiAdapterOptions, AgUiEvent, AgUiListener } from './types.js';

interface Message {
    id: string;
    owner?: string;
    reasoning: boolean;
    text: string;
    open: boolean;
}

interface Tool {
    id: string;
    owner?: string;
    name?: string;
    args: string;
    started: boolean;
    ended: boolean;
    result: boolean;
    outputCount: number;
}

type Output = Extract<ClientEvent, { type: 'output' }>;
type Settings = Required<Pick<AgUiAdapterOptions, 'maxProjectionBytes' | 'maxEntities'>> & AgUiAdapterOptions;

/** 单 invocation 的展示状态机；不请求网络，不执行工具，不更改 SDK 调用状态。 */
export class AgUiProjection {
    private ended = false;
    private bytes = 0;
    private sequence = 0;
    private entities = 0;
    private readonly messages = new Map<string, Message>();
    private readonly current = new Map<string, Message>();
    private readonly artifacts = new Map<string, Message>();
    private readonly tools = new Map<string, Tool>();
    private readonly delegations = new Set<string>();
    private readonly seen = new Map<string, string>();
    private readonly identities = new Set<string>();
    private rootTextObserved = false;
    private partial = false;

    constructor(private readonly call: InvocationCall, private readonly listener: AgUiListener,
        private readonly settings: Settings) {
    }

    start(): void {
        this.emit({ type: 'RUN_STARTED', threadId: this.call.conversationId, runId: this.call.invocationRef,
            protocolVersion: '1.0' });
    }

    isFinished(): boolean {
        return this.ended;
    }

    accept(event: ClientEvent): void {
        if (this.ended) {
            return;
        }
        try {
            // 连续工具快照只计本次追加；缺少增量或基线不匹配时按完整快照对账计费。
            const change = event.type === 'tool.output' ? this.incrementalChange(event) : undefined;
            const payload = event.type === 'tool.output' && change !== undefined
                ? { ...event, change: undefined, view: { ...event.view, arguments: undefined,
                    argumentsText: change.argumentsDelta, outputs: change.outputs } } : event;
            this.bytes += utf8Bytes(JSON.stringify(payload));
            if (this.bytes > this.settings.maxProjectionBytes) {
                this.fail({ code: 'RESOURCE_LIMIT', message: 'AG-UI projection byte budget exceeded' });
                return;
            }
            this.dispatch(event, change);
        } catch (error) {
            this.fail(error);
        }
    }

    private dispatch(event: ClientEvent, change?: ToolOutputChange): void {
        switch (event.type) {
            case 'output': this.output(event); break;
            case 'tool.output': this.toolOutput(event.view, change); break;
            case 'tool.request': {
                const tool = this.tool(undefined, event.request.toolCallId, event.request.toolName);
                this.arguments(tool, jsonText(event.request.arguments));
                this.endTool(tool);
                break;
            }
            case 'tool.result': {
                const tool = this.tool(undefined, event.toolCallId);
                this.toolResult(tool, event.content);
                break;
            }
            case 'tool.execution': this.custom('tool.execution', event.record); break;
            case 'agent.delegation': {
                const key = JSON.stringify([event.source, event.target]);
                if (this.delegations.has(key)) { break; }
                this.allocate();
                this.delegations.add(key);
                this.custom('agent.delegation', { source: event.source, target: event.target,
                    subagentRunId: this.owner(event.target), parentSubagentRunId: this.owner(event.source),
                    intent: event.intent });
                break;
            }
            case 'status': this.custom('agent.status', { state: event.taskState, message: event.message,
                producer: event.producer }, this.owner(event.producer)); break;
            case 'output.snapshot': this.outputSnapshot(event.text); break;
            case 'input.required': this.custom('input.required', { items: event.items }); break;
            case 'confirmation.required': this.custom('confirmation.required', event.confirmation); break;
            case 'confirmation.resolved': this.custom('confirmation.resolved', event); break;
            case 'confirmation.timeout': this.custom('confirmation.timeout', event); break;
            case 'observation':
                if (['ENDED', 'INTERRUPTED', 'CLOSED'].includes(event.observation)) {
                    this.fail(event.error ?? { code: event.observation, message: 'SDK observation ended' });
                } else {
                    if (event.observation === 'RECOVERING') { this.markPartial('RECOVERY'); }
                    this.custom('observation', { observation: event.observation });
                }
                break;
            case 'diagnostic':
                if (event.code === 'RESOURCE_LIMIT') { this.markPartial(event.code); }
                this.custom('diagnostic', { code: event.code, message: event.message, detail: event.detail });
                break;
            case 'terminal': this.finish(event.snapshot); break;
            case 'snapshot':
                if (event.snapshot.outputCompleteness === 'PARTIAL') { this.markPartial('SDK_PARTIAL'); }
                break;
            case 'accepted': this.custom('accepted', { taskId: event.taskId }); break;
        }
    }

    private ownerId(producer?: ProducerKey): string | undefined {
        if (undefined === producer?.taskId || producer.taskId === this.call.snapshot().taskId) {
            return undefined;
        }
        return `agent:${encodeURIComponent(JSON.stringify([producer.agentId ?? '', producer.taskId]))}`;
    }

    private owner(producer?: ProducerKey): string | undefined {
        const id = this.ownerId(producer);
        if (id === undefined) { return undefined; }
        if (!this.identities.has(id)) {
            this.allocate();
            this.identities.add(id);
            this.custom('agent.identity', { subagentRunId: id, agentId: producer?.agentId, taskId: producer?.taskId }, id);
        }
        return id;
    }

    private output(event: Output): void {
        const owner = this.owner(event.producer);
        const key = JSON.stringify([owner, event.artifactId]);
        // 只对带标识的显式替换分片做重放去重。
        // 相同的追加片段是合法的（"ha" + "ha"），不能按文本相等删掉。
        if (!event.append && event.artifactId !== undefined) {
            const marker = JSON.stringify([key, event.index, event.text, event.data]);
            if (this.seen.get(key) === marker) { return; }
            if (!this.seen.has(key)) { this.allocate(); }
            this.seen.set(key, marker);
        } else if (event.append && this.seen.has(key)) {
            // 追加会改变产物，之后再出现相同替换才是一次真正的重置。
            this.seen.set(key, '');
        }
        if (event.text !== undefined) {
            this.plainText(event, owner, key);
            return;
        }
        const data = event.data;
        const payload = isObject(data) && isObject(data.payload) ? data.payload : undefined;
        if (isObject(data) && payload !== undefined) {
            if (data.type === 'llm_reasoning' && typeof payload.content === 'string') {
                this.modelText(owner, true, payload.content);
                return;
            }
            if (data.type === 'llm_output') {
                if (typeof payload.content === 'string') { this.modelText(owner, false, payload.content); }
                if (Array.isArray(payload.tool_calls)) {
                    this.closeCurrent(owner);
                    for (const value of payload.tool_calls) { this.modelTool(owner, value); }
                }
                if (typeof payload.content === 'string' || Array.isArray(payload.tool_calls)) { return; }
            }
            if ((data.type === 'answer' || data.type === 'workflow_final') && payload.output !== undefined) {
                if (typeof payload.output === 'string') {
                    this.plainText({ ...event, text: payload.output, append: false, lastChunk: true }, owner, key);
                } else {
                    this.custom('answer', { value: payload.output }, owner);
                }
                return;
            }
        }
        this.custom('data', { producer: event.producer, artifactId: event.artifactId, data }, owner);
    }

    private modelText(owner: string | undefined, reasoning: boolean, delta: string): void {
        if (delta === '') { return; }
        let message = this.current.get(owner ?? '');
        if (message === undefined || !message.open || message.reasoning !== reasoning) {
            this.closeCurrent(owner);
            message = this.newMessage(owner, reasoning);
            this.current.set(owner ?? '', message);
        }
        this.append(message, delta);
    }

    private plainText(event: Output, owner: string | undefined, key: string): void {
        const text = event.text as string;
        let message = this.artifacts.get(key);
        if (message === undefined) {
            const model = this.current.get(owner ?? '');
            // 核心经常在 llm_output 增量之后再给出完整的最终回答。
            if (!event.append && model !== undefined && !model.reasoning) {
                message = model;
                this.current.delete(owner ?? '');
            } else {
                this.closeCurrent(owner);
                message = this.newMessage(owner, false);
            }
            this.allocate();
            this.artifacts.set(key, message);
        }
        if (event.append) {
            this.replace(message, message.text + text);
        } else {
            this.replace(message, text);
        }
        if (event.lastChunk) { this.closeMessage(message); }
    }

    private newMessage(owner: string | undefined, reasoning: boolean): Message {
        this.allocate();
        const message: Message = { id: this.id('message'), owner, reasoning, text: '', open: true };
        this.messages.set(message.id, message);
        if (reasoning) {
            this.emit({ type: 'REASONING_MESSAGE_START', messageId: message.id, role: 'reasoning', ...tag(owner) });
        } else {
            this.emit({ type: 'TEXT_MESSAGE_START', messageId: message.id, role: 'assistant', ...tag(owner) });
        }
        return message;
    }

    private append(message: Message, delta: string): void {
        if (delta === '') { return; }
        message.text += delta;
        if (message.owner === undefined && !message.reasoning) { this.rootTextObserved = true; }
        this.emit({ type: message.reasoning ? 'REASONING_MESSAGE_CONTENT' : 'TEXT_MESSAGE_CONTENT',
            messageId: message.id, delta, ...tag(message.owner) });
    }

    private replace(message: Message, text: string): void {
        if (message.text === text) { return; }
        if (message.open && text.startsWith(message.text)) {
            this.append(message, text.slice(message.text.length));
        } else {
            // AG-UI 流式内容只追加。用限定范围的扩展，避免替换宿主的整段历史。
            message.text = text;
            if (message.owner === undefined && !message.reasoning) { this.rootTextObserved = true; }
            this.custom('message.snapshot', { messageId: message.id, content: text,
                role: message.reasoning ? 'reasoning' : 'assistant' }, message.owner);
        }
    }

    private closeMessage(message: Message): void {
        if (!message.open) { return; }
        message.open = false;
        this.emit({ type: message.reasoning ? 'REASONING_MESSAGE_END' : 'TEXT_MESSAGE_END',
            messageId: message.id, ...tag(message.owner) });
    }

    private closeCurrent(owner: string | undefined): void {
        const current = this.current.get(owner ?? '');
        if (current !== undefined) { this.closeMessage(current); }
        this.current.delete(owner ?? '');
    }

    private modelTool(owner: string | undefined, value: unknown): void {
        if (!isObject(value) || typeof value.id !== 'string') {
            this.custom('tool.unmapped', value, owner);
            return;
        }
        const fn = isObject(value.function) ? value.function : value;
        const tool = this.tool(owner, value.id, typeof fn.name === 'string' ? fn.name : undefined);
        this.arguments(tool, typeof fn.arguments === 'string' ? fn.arguments : jsonText(fn.arguments ?? {}));
        this.endTool(tool);
    }

    private tool(owner: string | undefined, wireId: string, name?: string): Tool {
        const key = JSON.stringify([owner ?? '', wireId]);
        let tool = this.tools.get(key);
        if (tool === undefined) {
            this.allocate();
            tool = { id: `${this.call.invocationRef}:tool:${encodeURIComponent(key)}`, owner, name,
                args: '', started: false, ended: false, result: false, outputCount: 0 };
            this.tools.set(key, tool);
        }
        if (tool.name === undefined) { tool.name = name; }
        if (!tool.started && tool.name !== undefined) {
            this.closeCurrent(owner);
            tool.started = true;
            this.emit({ type: 'TOOL_CALL_START', toolCallId: tool.id, toolCallName: tool.name, ...tag(owner),
                metadata: { wireToolCallId: wireId } });
            if (tool.args !== '') {
                this.emit({ type: 'TOOL_CALL_ARGS', toolCallId: tool.id, delta: tool.args, ...tag(owner) });
            }
        }
        return tool;
    }

    private arguments(tool: Tool, value: string): void {
        if (value === tool.args) { return; }
        if (tool.started) {
            if (!tool.ended && value.startsWith(tool.args)) {
                this.emit({ type: 'TOOL_CALL_ARGS', toolCallId: tool.id, delta: value.slice(tool.args.length),
                    ...tag(tool.owner) });
            } else {
                this.custom('tool.arguments.snapshot', { toolCallId: tool.id, argumentsText: value }, tool.owner);
            }
        }
        tool.args = value;
    }

    private endTool(tool: Tool): void {
        if (!tool.started || tool.ended) { return; }
        tool.ended = true;
        this.emit({ type: 'TOOL_CALL_END', toolCallId: tool.id, ...tag(tool.owner) });
    }

    private toolResult(tool: Tool, content: string): void {
        if (tool.result) { return; }
        tool.result = true;
        if (!tool.started) {
            this.custom('tool.unmapped', { toolCallId: tool.id, content, reason: 'missing tool name/start' }, tool.owner);
            return;
        }
        this.endTool(tool);
        this.emit({ type: 'TOOL_CALL_RESULT', messageId: this.id('tool-result'), toolCallId: tool.id,
            content, role: 'tool', ...tag(tool.owner) });
    }

    private incrementalChange(event: Extract<ClientEvent, { type: 'tool.output' }>): ToolOutputChange | undefined {
        const tool = this.tools.get(JSON.stringify([this.ownerId(event.view.producer) ?? '', event.view.toolCallId]));
        const change = event.change;
        return change !== undefined && (tool?.args.length ?? 0) === change.argumentsOffset
            && (tool?.outputCount ?? 0) === change.outputsOffset ? change : undefined;
    }

    private toolOutput(view: ToolOutputView, change?: ToolOutputChange): void {
        const tool = this.tool(this.owner(view.producer), view.toolCallId, view.toolName);
        if (change !== undefined && !tool.ended) {
            tool.args += change.argumentsDelta;
            if (tool.started && change.argumentsDelta !== '') {
                this.emit({ type: 'TOOL_CALL_ARGS', toolCallId: tool.id, delta: change.argumentsDelta, ...tag(tool.owner) });
            }
        } else {
            this.arguments(tool, view.argumentsText);
        }
        for (const output of change?.outputs ?? view.outputs.slice(tool.outputCount)) {
            this.custom('tool.output', { toolCallId: tool.id, output }, tool.owner);
        }
        tool.outputCount = view.outputs.length;
        if (['ENDED', 'COMPLETED', 'FAILED'].includes(view.phase)) { this.endTool(tool); }
        if (view.phase === 'COMPLETED' || view.phase === 'FAILED') {
            this.toolResult(tool, jsonText(view.error !== undefined ? { error: view.error, result: view.result }
                : view.result ?? null));
        }
    }

    private outputSnapshot(text?: string): void {
        this.custom('output.snapshot', { text, scope: 'root-task', append: false });
        // 续接共享 Task 输出，不能把历史文本再播成一段新回答。
        if (text !== undefined && !this.rootTextObserved && !this.call.snapshot().relatedInvocationRef) {
            const message = this.newMessage(undefined, false);
            this.append(message, text);
            this.closeMessage(message);
        }
    }

    finish(snapshot: InvocationSnapshot): void {
        if (this.ended) { return; }
        if (['CLOSED', 'INTERRUPTED', 'ENDED'].includes(snapshot.observation)) {
            this.fail(snapshot.error ?? { code: snapshot.observation, message: 'SDK observation ended' });
            return;
        }
        try {
            if (snapshot.outputCompleteness === 'PARTIAL') { this.markPartial('SDK_PARTIAL'); }
            if (snapshot.taskState === 'FAILED' || snapshot.taskState === 'REJECTED') {
                this.fail(snapshot.error ?? { code: snapshot.taskState, message: `Task ${snapshot.taskState}` });
                return;
            }
            if (snapshot.finalText !== undefined) {
                this.outputSnapshot(snapshot.finalText);
                this.custom('answer', { text: snapshot.finalText, taskState: snapshot.taskState,
                    outputCompleteness: snapshot.outputCompleteness, scope: 'root-task', append: false });
            }
            for (const message of this.messages.values()) { this.closeMessage(message); }
            for (const tool of this.tools.values()) { this.endTool(tool); }
            const outcome = snapshot.pending?.kind === 'user_input'
                ? { type: 'interrupt' as const, interrupts: snapshot.pending.items.map((item, index) => ({
                    id: item.pendingId ?? `${snapshot.invocationRef}:input:${index}`,
                    reason: 'user_input', ...(item.prompt === undefined ? {} : { message: item.prompt }),
                })) }
                : snapshot.taskState === 'CANCELED' ? { type: 'cancelled' as const } : undefined;
            this.emit({ type: 'RUN_FINISHED', threadId: this.call.conversationId, runId: this.call.invocationRef,
                ...(outcome === undefined ? {} : { outcome }) });
            this.ended = true;
            this.clear();
        } catch (error) {
            this.fail(error);
        }
    }

    fail(error: unknown): void {
        if (this.ended) { return; }
        // 先标记结束再通知宿主，宿主可能同步关闭或重入 SDK。
        this.ended = true;
        const message = isObject(error) && typeof error.message === 'string' ? error.message : thrownMessage(error);
        const code = isObject(error) && typeof error.code === 'string' ? error.code : 'AG_UI_PROJECTION_ERROR';
        this.deliver({ type: 'RUN_ERROR', message, code });
        this.clear();
    }

    private markPartial(reason: string): void {
        if (this.partial) { return; }
        this.partial = true;
        this.custom('output.partial', { reason, outputCompleteness: 'PARTIAL' });
    }

    private custom(name: string, value: unknown, owner?: string): void {
        this.emit({ type: 'CUSTOM', name: `openjiuwen.${name}`, value, ...tag(owner) });
    }

    private emit(event: AgUiEvent): void {
        if (!this.ended) { this.deliver(event); }
    }

    private deliver(event: AgUiEvent): void {
        try {
            this.listener(frozenCopy({ ...event, timestamp: Date.now(), metadata: {
                ...event.metadata, invocationRef: this.call.invocationRef,
            } }));
        } catch (error) {
            try { this.settings.onListenerError?.(error); } catch { /* Host diagnostics are isolated too. */ }
        }
    }

    private allocate(): void {
        if (++this.entities > this.settings.maxEntities) {
            throw { code: 'RESOURCE_LIMIT', message: 'AG-UI projection entity budget exceeded' };
        }
    }

    private id(kind: string): string {
        return `${this.call.invocationRef}:${kind}:${++this.sequence}`;
    }

    private clear(): void {
        this.messages.clear();
        this.current.clear();
        this.artifacts.clear();
        this.tools.clear();
        this.delegations.clear();
        this.seen.clear();
        this.identities.clear();
    }
}

function tag(owner: string | undefined): { subagentRunId?: string } {
    return owner === undefined ? {} : { subagentRunId: owner };
}

function jsonText(value: unknown): string {
    return typeof value === 'string' ? value : JSON.stringify(value) ?? 'null';
}
