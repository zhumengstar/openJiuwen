/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError } from '../api/errors.js';
import type { LocalToolDescriptor, LocalToolHandler } from '../api/types.js';
import { MAX_TIMER_MS } from '../platform/clock.js';
import { frozenCopy, isObject } from '../platform/values.js';

/** 默认工具超时。 */
export const DEFAULT_TOOL_TIMEOUT_MS = 30_000;

/** 补齐默认值后的工具描述。 */
export interface NormalizedDescriptor extends LocalToolDescriptor {
    inputSchema: Readonly<Record<string, unknown>>;
    required: readonly string[];
    timeoutMs: number;
    requiresApproval: boolean;
}

/** 已注册工具。 */
export interface RegisteredTool {
    readonly descriptor: NormalizedDescriptor;
    readonly handler: LocalToolHandler;
}

/**
 * 校验并补齐工具描述。
 *
 * @param descriptor 宿主描述
 * @returns 冻结的规范化描述
 */
export function normalizeDescriptor(descriptor: LocalToolDescriptor): NormalizedDescriptor {
    if (!isObject(descriptor) || typeof descriptor.toolId !== 'string' || '' === descriptor.toolId.trim()) {
        throw agentError('INVALID_ARGUMENT', 'descriptor.toolId must be a non-empty string');
    }
    if ('OBSERVATION' !== descriptor.kind && 'ACTION' !== descriptor.kind) {
        throw agentError('INVALID_ARGUMENT', 'descriptor.kind must be OBSERVATION or ACTION');
    }
    const timeoutMs = descriptor.timeoutMs ?? DEFAULT_TOOL_TIMEOUT_MS;
    if (typeof timeoutMs !== 'number' || !Number.isFinite(timeoutMs) || timeoutMs < 0 || timeoutMs > MAX_TIMER_MS) {
        throw agentError('INVALID_ARGUMENT', `descriptor.timeoutMs must be within [0, ${MAX_TIMER_MS}]`);
    }
    const required = descriptor.required ?? [];
    if (!Array.isArray(required) || !required.every((key) => typeof key === 'string')) {
        throw agentError('INVALID_ARGUMENT', 'descriptor.required must be an array of strings');
    }
    if (undefined !== descriptor.inputSchema && !isObject(descriptor.inputSchema)) {
        throw agentError('INVALID_ARGUMENT', 'descriptor.inputSchema must be an object');
    }
    return frozenCopy({
        ...descriptor,
        inputSchema: descriptor.inputSchema ?? { type: 'object' },
        required: [...required],
        timeoutMs,
        requiresApproval: descriptor.requiresApproval ?? 'ACTION' === descriptor.kind,
    });
}

/** 本地工具注册表；同名注册覆盖旧注册。 */
export class ToolRegistry {
    private readonly tools = new Map<string, RegisteredTool>();

    /**
     * 注册或覆盖工具。
     *
     * @param descriptor 工具描述
     * @param handler 工具实现
     */
    register(descriptor: LocalToolDescriptor, handler: LocalToolHandler): void {
        if (typeof handler !== 'function') {
            throw agentError('INVALID_ARGUMENT', 'handler must be a function');
        }
        const normalized = normalizeDescriptor(descriptor);
        this.tools.set(normalized.toolId, Object.freeze({ descriptor: normalized, handler }));
    }

    /**
     * 撤销工具。
     *
     * @param toolId 工具标识
     * @returns 存在并撤销返回 true
     */
    unregister(toolId: string): boolean {
        return this.tools.delete(toolId);
    }

    /**
     * 查找工具。
     *
     * @param toolId 工具标识
     * @returns 注册项
     */
    get(toolId: string): RegisteredTool | undefined {
        return this.tools.get(toolId);
    }

    /**
     * 当前全部注册项（按注册顺序）。
     *
     * @returns 注册项列表
     */
    list(): RegisteredTool[] {
        return [...this.tools.values()];
    }

    /** 清空。 */
    clear(): void {
        this.tools.clear();
    }
}
