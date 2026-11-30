/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { TaskState, UserInputView } from '../api/types.js';
import type { Frame } from '../protocol/frames.js';
import { hasTarget, type Diagnostic, type Interrupt, type ParsedConfirmation } from '../protocol/interrupt.js';
import type { ToolRequest } from '../tools/tool-runner.js';

/** 一轮响应归一化后的待办。 */
export type RoundPending =
    | { kind: 'client_tool'; items: ToolRequest[] }
    | { kind: 'user_input'; items: UserInputView[] }
    | { kind: 'confirmation'; items: ParsedConfirmation[] }
    | { kind: 'mixed' }
    | { kind: 'invalid_confirmation' };

/** 一次网络交换内的帧收集器。 */
export class RoundCollector {
    /** 已应用的业务帧数（与本调用 Task 相符）。 */
    businessFrames = 0;
    /** 最后一个根状态。 */
    lastState?: TaskState;
    /** 最后一个 INPUT_REQUIRED 根状态帧。 */
    pendingFrame?: Frame;
    /** 最后一个 Task 快照帧。 */
    lastTaskFrame?: Frame;
    /** INPUT_REQUIRED 帧数。 */
    pendingFrames = 0;

    /**
     * 记录一个已应用的帧。
     *
     * @param frame 帧
     */
    observe(frame: Frame): void {
        this.businessFrames++;
        if ('task' === frame.kind) {
            this.lastTaskFrame = frame;
        }
        if (undefined === frame.state) {
            return;
        }
        this.lastState = frame.state;
        if ('INPUT_REQUIRED' === frame.state) {
            this.pendingFrame = frame;
            this.pendingFrames++;
        }
    }

    /**
     * 本轮是否以 INPUT_REQUIRED 结束。
     *
     * @returns 是返回 true
     */
    endsWithPending(): boolean {
        return 'INPUT_REQUIRED' === this.lastState && undefined !== this.pendingFrame;
    }
}

function toolRequest(interrupt: Interrupt): ToolRequest {
    const request: ToolRequest = {
        toolCallId: interrupt.toolCallId as string,
        toolName: interrupt.toolName as string,
        arguments: interrupt.arguments,
    };
    if (undefined !== interrupt.deadlineMs) {
        request.deadlineMs = interrupt.deadlineMs;
    }
    return request;
}

function userInput(interrupt: Interrupt | undefined, fallbackPrompt: string | undefined): UserInputView {
    const view: UserInputView = {};
    const id = interrupt?.toolCallId;
    if (undefined !== id && '' !== id.trim()) {
        view.pendingId = id;
    }
    const prompt = interrupt?.prompt ?? fallbackPrompt;
    if (undefined !== prompt) {
        view.prompt = prompt;
    }
    if (undefined !== interrupt?.context) {
        view.context = interrupt.context;
    }
    return view;
}

function classifyConfirmations(interrupts: readonly Interrupt[], diag: (d: Diagnostic) => void): RoundPending {
    const items: ParsedConfirmation[] = [];
    for (const interrupt of interrupts) {
        if ('tool_permission_ask' !== interrupt.kind) {
            diag({ code: 'INTERRUPT_IGNORED',
                message: `ignored ${interrupt.rawKind} interrupt mixed with confirmations`,
                detail: { toolCallId: interrupt.toolCallId } });
        } else if (!hasTarget(interrupt)) {
            diag({ code: 'INPUT_RESUME_TARGET_MISSING', message: 'tool_permission_ask without toolCallId/toolName' });
        } else if (undefined !== interrupt.confirmation) {
            items.push(interrupt.confirmation);
        } else {
            continue;
        }
    }
    return 0 === items.length ? { kind: 'invalid_confirmation' } : { kind: 'confirmation', items };
}

/**
 * 按 L2 §3.4 归类一轮待办。
 *
 * @param frame INPUT_REQUIRED 状态帧
 * @param diag 诊断回调
 * @returns 归类结果
 */
export function classifyPending(frame: Frame, diag: (d: Diagnostic) => void): RoundPending {
    const interrupts = frame.interrupts;
    for (const interrupt of interrupts) {
        interrupt.diagnostics.forEach(diag);
    }
    if (0 === interrupts.length) {
        return { kind: 'user_input', items: [userInput(undefined, frame.text)] };
    }
    if (interrupts.some((interrupt) => 'tool_permission_ask' === interrupt.kind)) {
        return classifyConfirmations(interrupts, diag);
    }
    const tools: ToolRequest[] = [];
    const inputs: UserInputView[] = [];
    for (const interrupt of interrupts) {
        if ('client_tool' === interrupt.kind && hasTarget(interrupt)) {
            tools.push(toolRequest(interrupt));
        } else {
            if ('client_tool' === interrupt.kind) {
                diag({ code: 'INPUT_RESUME_TARGET_MISSING',
                    message: 'client_tool interrupt without toolCallId/toolName; degraded to user input' });
            }
            inputs.push(userInput(interrupt, frame.text));
        }
    }
    if (0 < tools.length && 0 < inputs.length) {
        return { kind: 'mixed' };
    }
    return 0 < tools.length ? { kind: 'client_tool', items: tools } : { kind: 'user_input', items: inputs };
}

/**
 * 待办中的目标标识集合（用于提交后核对）。
 *
 * @param pending 归类结果
 * @returns 标识集合
 */
export function pendingIds(pending: RoundPending): Set<string> {
    const ids = new Set<string>();
    if ('client_tool' === pending.kind || 'confirmation' === pending.kind) {
        pending.items.forEach((item) => ids.add(item.toolCallId));
    } else if ('user_input' === pending.kind) {
        pending.items.forEach((item) => ids.add(item.pendingId ?? ''));
    } else {
        return ids;
    }
    return ids;
}
