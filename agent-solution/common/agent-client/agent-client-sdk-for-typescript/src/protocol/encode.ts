/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ConfirmAction, InvocationMode } from '../api/types.js';
import type { JsonObject } from '../platform/values.js';

/** 上报给服务端的工具声明（同 Java ToolWireSpec）。 */
export interface ToolWireSpec {
    name: string;
    description: string;
    inputSchema: Readonly<Record<string, unknown>>;
}

/** 一次 JSON-RPC 调用的方法与参数；envelope 由 Transport 包装。 */
export interface RpcCall {
    method: 'SendMessage' | 'SendStreamingMessage' | 'GetTask' | 'SubscribeToTask';
    params: JsonObject;
}

/** 创建请求参数。 */
export interface CreateSpec {
    mode: InvocationMode;
    messageId: string;
    conversationId: string;
    input: string;
    agentId?: string;
    clientTools: readonly ToolWireSpec[];
    attributes?: Readonly<Record<string, string>>;
}

/** 续接请求参数。 */
export interface ResumeSpec {
    mode: InvocationMode;
    messageId: string;
    conversationId: string;
    taskId: string;
    parts: JsonObject[];
}

function methodOf(mode: InvocationMode): RpcCall['method'] {
    return 'STREAMING' === mode ? 'SendStreamingMessage' : 'SendMessage';
}

function withConfiguration(mode: InvocationMode, params: JsonObject): void {
    if ('STREAMING' !== mode) {
        params.configuration = { returnImmediately: 'ASYNC' === mode };
    }
}

/**
 * 创建请求（同 Java A2aJsonCodec.buildCreate）。
 *
 * @param spec 创建参数
 * @returns JSON-RPC 调用
 */
export function buildCreate(spec: CreateSpec): RpcCall {
    const params: JsonObject = {};
    withConfiguration(spec.mode, params);
    params.message = {
        role: 'ROLE_USER',
        messageId: spec.messageId,
        contextId: spec.conversationId,
        parts: [{ text: spec.input }],
    };
    const metadata: JsonObject = {};
    if (undefined !== spec.agentId && '' !== spec.agentId.trim()) {
        metadata.agentId = spec.agentId;
    }
    if (undefined !== spec.attributes && 0 < Object.keys(spec.attributes).length) {
        metadata.attributes = { ...spec.attributes };
    }
    if (0 < spec.clientTools.length) {
        metadata.clientTools = spec.clientTools.map((tool) => ({
            name: tool.name,
            description: tool.description,
            inputSchema: tool.inputSchema,
        }));
    }
    params.metadata = metadata;
    return { method: methodOf(spec.mode), params };
}

/**
 * 续接请求（同 Java A2aJsonCodec.buildResume）；不带 clientTools 与 attributes。
 *
 * @param spec 续接参数
 * @returns JSON-RPC 调用
 */
export function buildResume(spec: ResumeSpec): RpcCall {
    const params: JsonObject = {};
    withConfiguration(spec.mode, params);
    params.message = {
        role: 'ROLE_USER',
        messageId: spec.messageId,
        taskId: spec.taskId,
        contextId: spec.conversationId,
        parts: spec.parts,
    };
    params.metadata = {};
    return { method: methodOf(spec.mode), params };
}

/**
 * GetTask 请求。
 *
 * @param taskId Task 标识
 * @returns JSON-RPC 调用
 */
export function buildGet(taskId: string): RpcCall {
    return { method: 'GetTask', params: { id: taskId } };
}

/**
 * SubscribeToTask 请求。
 *
 * @param taskId Task 标识
 * @returns JSON-RPC 调用
 */
export function buildSubscribe(taskId: string): RpcCall {
    return { method: 'SubscribeToTask', params: { id: taskId } };
}

/**
 * 定向 TextPart：每个待办一个分片，metadata.toolCallId 定向。
 *
 * @param items 待办标识与文本
 * @returns 分片列表
 */
export function targetedParts(items: readonly { toolCallId: string; text: string }[]): JsonObject[] {
    return items.map((item) => ({ text: item.text, metadata: { toolCallId: item.toolCallId } }));
}

/**
 * 护栏确认回答分片：占位 TextPart + guardrail_confirm DataPart。
 *
 * @param action 动作
 * @param toolCallId 工具调用标识
 * @param feedback 反馈，可选
 * @returns 分片列表
 */
export function confirmationParts(action: ConfirmAction, toolCallId: string, feedback?: string): JsonObject[] {
    const confirm: JsonObject = { action, tool_call_id: toolCallId };
    if (undefined !== feedback) {
        confirm.feedback = feedback;
    }
    return [{ text: action }, { data: { guardrail_confirm: confirm } }];
}
