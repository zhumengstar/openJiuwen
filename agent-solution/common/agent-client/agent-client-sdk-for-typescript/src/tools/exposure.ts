/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError } from '../api/errors.js';
import type { ToolExposurePolicy } from '../api/types.js';
import { isObject } from '../platform/values.js';
import type { ToolWireSpec } from '../protocol/encode.js';
import type { RegisteredTool } from './registry.js';

/** 组合后的有效策略。 */
export interface EffectivePolicy {
    isExposed(toolId: string): boolean;
    expiresAt?: number;
}

/** 本次调用上报的工具视图。 */
export interface ToolView {
    tools: readonly ToolWireSpec[];
    names: ReadonlySet<string>;
    expiresAt?: number;
}

/**
 * 校验策略形态。
 *
 * @param policy 策略
 * @param label 参数名
 */
export function validatePolicy(policy: ToolExposurePolicy | undefined, label: string): void {
    if (undefined === policy) {
        return;
    }
    if (!isObject(policy)) {
        throw agentError('INVALID_ARGUMENT', `${label} must be an object`);
    }
    const type = (policy as { type?: unknown }).type;
    if ('none' !== type && 'all' !== type && 'allow' !== type && 'allExcept' !== type) {
        throw agentError('INVALID_ARGUMENT', `${label}.type must be none, all, allow or allExcept`);
    }
    const toolIds = (policy as { toolIds?: unknown }).toolIds;
    if (('allow' === type || 'allExcept' === type)
        && !(Array.isArray(toolIds) && toolIds.every((id: unknown) => typeof id === 'string'))) {
        throw agentError('INVALID_ARGUMENT', `${label}.toolIds must be an array of strings`);
    }
    const expiresAt = (policy as { expiresAt?: unknown }).expiresAt;
    if (undefined !== expiresAt && (typeof expiresAt !== 'number' || !Number.isFinite(expiresAt))) {
        throw agentError('INVALID_ARGUMENT', `${label}.expiresAt must be a finite epoch millisecond value`);
    }
}

function predicateOf(policy: ToolExposurePolicy): (toolId: string) => boolean {
    if ('none' === policy.type) {
        return () => false;
    } else if ('all' === policy.type) {
        return () => true;
    } else if ('allow' === policy.type) {
        const allowed = new Set(policy.toolIds);
        return (toolId) => allowed.has(toolId);
    } else {
        const denied = new Set(policy.toolIds);
        return (toolId) => !denied.has(toolId);
    }
}

function expiryOf(policy: ToolExposurePolicy): number | undefined {
    return 'none' === policy.type ? undefined : policy.expiresAt;
}

/**
 * 两级策略组合（同 Java DefaultAgentClient.effectivePolicy 与 ToolExposurePolicy.and）。
 *
 * @param conversation 会话级策略
 * @param invocation 调用级策略
 * @returns 有效策略
 */
export function effectivePolicy(conversation: ToolExposurePolicy | undefined,
    invocation: ToolExposurePolicy | undefined): EffectivePolicy {
    if (undefined === conversation && undefined === invocation) {
        return { isExposed: () => false };
    }
    const levels = [conversation, invocation].filter((p): p is ToolExposurePolicy => undefined !== p);
    const predicates = levels.map(predicateOf);
    const expiries = levels.map(expiryOf).filter((v): v is number => undefined !== v);
    const result: EffectivePolicy = { isExposed: (toolId) => predicates.every((p) => p(toolId)) };
    if (0 < expiries.length) {
        result.expiresAt = Math.min(...expiries);
    }
    return result;
}

/**
 * 按有效策略从注册表计算本次调用的工具视图。
 *
 * @param policy 有效策略
 * @param tools 已注册工具
 * @returns 工具视图
 */
export function computeToolView(policy: EffectivePolicy, tools: readonly RegisteredTool[]): ToolView {
    const exposed = tools.filter((tool) => policy.isExposed(tool.descriptor.toolId));
    const view: ToolView = {
        tools: exposed.map((tool) => ({
            name: tool.descriptor.toolId,
            description: tool.descriptor.description ?? tool.descriptor.displayName ?? '',
            inputSchema: tool.descriptor.inputSchema,
        })),
        names: new Set(exposed.map((tool) => tool.descriptor.toolId)),
    };
    if (undefined !== policy.expiresAt) {
        view.expiresAt = policy.expiresAt;
    }
    return view;
}
