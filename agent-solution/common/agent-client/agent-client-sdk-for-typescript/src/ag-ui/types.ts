/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ContinueInputRequest, InvocationCall, InvocationRequest } from '../api/types.js';

/** 本包使用的 AG-UI 1.0 事件子集；运行时不依赖 @ag-ui/core。 */
export type AgUiEvent = {
    timestamp?: number;
    metadata?: Readonly<Record<string, unknown>>;
} & (
    | { type: 'RUN_STARTED'; threadId: string; runId: string; protocolVersion: '1.0' }
    | { type: 'RUN_FINISHED'; threadId: string; runId: string; outcome?: { type: 'cancelled' }
        | { type: 'interrupt'; interrupts: { id: string; reason: string; message?: string }[] } }
    | { type: 'RUN_ERROR'; message: string; code?: string }
    | ({ subagentRunId?: string } & (
        | { type: 'TOOL_CALL_END'; toolCallId: string }
        | { type: 'TEXT_MESSAGE_START'; messageId: string; role: 'assistant'; name?: string }
        | { type: 'CUSTOM'; name: string; value: unknown }
        | { type: 'REASONING_MESSAGE_START'; messageId: string; role: 'reasoning' }
        | { type: 'TOOL_CALL_RESULT'; messageId: string; toolCallId: string; content: string; role: 'tool' }
        | { type: 'TEXT_MESSAGE_CONTENT' | 'REASONING_MESSAGE_CONTENT'; messageId: string; delta: string }
        | { type: 'TOOL_CALL_START'; toolCallId: string; toolCallName: string }
        | { type: 'TOOL_CALL_ARGS'; toolCallId: string; delta: string }
        | { type: 'TEXT_MESSAGE_END' | 'REASONING_MESSAGE_END'; messageId: string }



    ))
);

/** 同步、有序消费事件；异步宿主须自行管理排队与异常。 */
export type AgUiListener = (event: AgUiEvent) => void;

export interface AgUiAdapterOptions {
    /** 累计事件 JSON 字节预算，默认 16 MiB；工具增量基线匹配时只计新增内容及元数据。超限只结束展示。 */
    maxProjectionBytes?: number;
    /** 单次展示调用消息、工具与去重标记合计上限，默认 4096。 */
    maxEntities?: number;
    /** 展示回调异常不影响调用；可用此回调记录异常。 */
    onListenerError?: (error: unknown) => void;
}

export type AgUiInvocationRequest = Omit<InvocationRequest, 'mode'> & { mode?: 'STREAMING' };

/** 展示适配：输入/确认仍通过原 client/call；不接受 RunAgentInput，不接管工具执行。 */
export interface AgUiAdapter {
    invoke(request: AgUiInvocationRequest, listener: AgUiListener): InvocationCall;
    /** 仅续接通过本适配器启动的最近一次调用。 */
    continueInput(request: ContinueInputRequest, listener: AgUiListener): InvocationCall;
}
