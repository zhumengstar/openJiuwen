/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ProducerKey, ToolOutputChange, ToolOutputView } from '../api/types.js';
import { assignDefined, frozenCopy, isObject, scalarText, str, type JsonObject } from '../platform/values.js';

type Phase = 'START' | 'ARGS' | 'END' | 'OUTPUT' | 'RESULT';

interface Recognized {
    source: ToolOutputView['source'];
    phase: Phase;
    toolCallId: string;
    toolName?: string;
    argsText?: string;
    output?: unknown;
    result?: unknown;
    error?: string;
}

/** 处理结果：handled=false 表示不是工具事件，应作为普通输出投递。 */
export interface ToolOutputResult {
    handled: boolean;
    view?: ToolOutputView;
    change?: ToolOutputChange;
}

const OPENAI_PHASES: Readonly<Record<string, Phase>> = {
    TOOL_CALL_START: 'START',
    TOOL_CALL_ARGS: 'ARGS',
    TOOL_CALL_END: 'END',
    TOOL_CALL_RESULT: 'RESULT',
};

const SCHEMA_PHASES: Readonly<Record<string, Phase>> = {
    tool_call: 'START',
    tool_call_args: 'ARGS',
    tool_call_end: 'END',
    tool_output: 'OUTPUT',
    tool_call_output: 'OUTPUT',
    tool_result: 'RESULT',
    tool_call_result: 'RESULT',
};

const MAX_COMPLETED_MARKERS = 4096;

function producerString(producer: ProducerKey | undefined): string {
    return `${producer?.agentId ?? ''}\u0000${producer?.taskId ?? ''}`;
}

function textOf(value: unknown): string | undefined {
    if (undefined === value || null === value) {
        return undefined;
    }
    return scalarText(value) ?? JSON.stringify(value);
}

function errorOf(node: JsonObject): string | undefined {
    const error = node.error;
    if (typeof error === 'string') {
        return error;
    } else if (isObject(error)) {
        return scalarText(error.message) ?? JSON.stringify(error);
    } else if (true === node.isError || true === node.is_error) {
        return textOf(node.content ?? node.result) ?? 'tool failed';
    } else {
        return undefined;
    }
}

function callIdOf(node: JsonObject): string | undefined {
    return scalarText(node.toolCallId) ?? scalarText(node.tool_call_id);
}

function nameOf(node: JsonObject): string | undefined {
    return scalarText(node.toolCallName) ?? scalarText(node.toolName) ?? scalarText(node.tool_name)
        ?? scalarText(node.name);
}

function recognizeOpenAi(data: JsonObject): Recognized | undefined {
    const marker = str(data, 'type') ?? str(data, 'event');
    const phase = undefined === marker ? undefined : OPENAI_PHASES[marker.toUpperCase()];
    const toolCallId = callIdOf(data);
    if (undefined === phase || undefined === toolCallId) {
        return undefined;
    }
    return describe('OPENAI_TOOL_CALL', phase, toolCallId, data);
}

function recognizeSchema(data: JsonObject): Recognized | undefined {
    const marker = str(data, 'type');
    const phase = undefined === marker ? undefined : SCHEMA_PHASES[marker.toLowerCase()];
    const payload = isObject(data.payload) ? data.payload : undefined;
    const toolCallId = undefined === payload ? undefined : callIdOf(payload) ?? scalarText(payload.id);
    if (undefined === phase || undefined === payload || undefined === toolCallId) {
        return undefined;
    }
    return describe('A2A_OUTPUT_SCHEMA', phase, toolCallId, payload);
}

function describe(source: Recognized['source'], phase: Phase, toolCallId: string, node: JsonObject): Recognized {
    const out: Recognized = { source, phase, toolCallId };
    assignDefined(out, 'toolName', nameOf(node));
    assignDefined(out, 'argsText', textOf(node.delta ?? node.args ?? node.arguments));
    if ('OUTPUT' === phase) {
        out.output = node.delta ?? node.content ?? node.output ?? node.result;
    }
    if ('RESULT' === phase) {
        out.result = node.content ?? node.result ?? node.output;
        assignDefined(out, 'error', errorOf(node));
    }
    return out;
}

/**
 * 远端工具输出展示归集：按 (生产者, toolCallId) 归集，与本地工具执行完全分离。
 */
export class ToolOutputReducer {
    private readonly active = new Map<string, Map<string, ToolOutputView>>();
    private readonly completed = new Set<string>();

    /**
     * 处理一个 DataPart。
     *
     * @param producer 实际生产者
     * @param data DataPart 内容
     * @returns 处理结果
     */
    accept(producer: ProducerKey | undefined, data: unknown): ToolOutputResult {
        if (!isObject(data)) {
            return { handled: false };
        }
        const recognized = recognizeOpenAi(data) ?? recognizeSchema(data);
        if (undefined === recognized) {
            return { handled: false };
        }
        const marker = `${producerString(producer)}\u0000${recognized.toolCallId}`;
        if (this.completed.has(marker)) {
            return { handled: true };
        }
        const current = this.viewFor(producer, recognized);
        const argumentsOffset = current.argumentsText.length;
        const outputsOffset = current.outputs.length;
        apply(current, recognized);
        // 嵌套值只在接收时复制/冻结；每帧只发布新的顶层快照。
        // 不凭外部 Object.isFrozen 判断可信性：浅冻结输入仍可能含可变子对象。
        const view = Object.freeze({ ...current });
        if ('RESULT' === recognized.phase) {
            this.active.get(producerString(producer))?.delete(recognized.toolCallId);
            this.rememberCompleted(marker);
        }
        const change = Object.freeze({ argumentsOffset, argumentsDelta: current.argumentsText.slice(argumentsOffset),
            outputsOffset, outputs: Object.freeze(current.outputs.slice(outputsOffset)) });
        return { handled: true, view, change };
    }

    private viewFor(producer: ProducerKey | undefined, recognized: Recognized): ToolOutputView {
        const key = producerString(producer);
        let byCall = this.active.get(key);
        if (undefined === byCall) {
            byCall = new Map();
            this.active.set(key, byCall);
        }
        let view = byCall.get(recognized.toolCallId);
        if (undefined === view) {
            view = {
                toolCallId: recognized.toolCallId,
                argumentsText: '',
                phase: 'STARTED',
                outputs: Object.freeze([]),
                source: recognized.source,
            };
            if (undefined !== producer) {
                view.producer = frozenCopy({ ...producer });
            }
            byCall.set(recognized.toolCallId, view);
        }
        return view;
    }

    private rememberCompleted(marker: string): void {
        this.completed.add(marker);
        if (this.completed.size > MAX_COMPLETED_MARKERS) {
            const oldest = this.completed.values().next().value as string;
            this.completed.delete(oldest);
        }
    }
}

function apply(view: ToolOutputView, recognized: Recognized): void {
    if (undefined !== recognized.toolName && undefined === view.toolName) {
        view.toolName = recognized.toolName;
    }
    if ('START' === recognized.phase || 'ARGS' === recognized.phase) {
        view.argumentsText += recognized.argsText ?? '';
        view.phase = 'START' === recognized.phase && '' === view.argumentsText ? 'STARTED' : 'ARGUMENTS';
    } else if ('END' === recognized.phase) {
        view.phase = 'ENDED';
        parseArguments(view);
    } else if ('OUTPUT' === recognized.phase) {
        view.outputs = Object.freeze([...view.outputs, frozenCopy(recognized.output)]);
    } else {
        parseArguments(view);
        view.phase = undefined === recognized.error ? 'COMPLETED' : 'FAILED';
        if (undefined !== recognized.result) {
            view.result = frozenCopy(recognized.result);
        }
        if (undefined !== recognized.error) {
            view.error = recognized.error;
        }
    }
}

function parseArguments(view: ToolOutputView): void {
    if ('' === view.argumentsText || undefined !== view.arguments) {
        return;
    }
    try {
        view.arguments = frozenCopy(JSON.parse(view.argumentsText));
    } catch {
        return;
    }
}
