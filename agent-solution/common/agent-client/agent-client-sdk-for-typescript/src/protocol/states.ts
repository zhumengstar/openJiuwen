/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { TaskState } from '../api/types.js';

const STATE_BY_WIRE: Readonly<Record<string, TaskState>> = {
    TASK_STATE_SUBMITTED: 'SUBMITTED',
    submitted: 'SUBMITTED',
    TASK_STATE_WORKING: 'WORKING',
    working: 'WORKING',
    TASK_STATE_INPUT_REQUIRED: 'INPUT_REQUIRED',
    'input-required': 'INPUT_REQUIRED',
    TASK_STATE_AUTH_REQUIRED: 'AUTH_REQUIRED',
    'auth-required': 'AUTH_REQUIRED',
    TASK_STATE_COMPLETED: 'COMPLETED',
    completed: 'COMPLETED',
    TASK_STATE_FAILED: 'FAILED',
    failed: 'FAILED',
    TASK_STATE_CANCELED: 'CANCELED',
    TASK_STATE_CANCELLED: 'CANCELED',
    canceled: 'CANCELED',
    cancelled: 'CANCELED',
    TASK_STATE_REJECTED: 'REJECTED',
    rejected: 'REJECTED',
};

/** wire 状态映射结果。 */
export interface MappedState {
    state: TaskState;
    /** 未识别时保留原值。 */
    raw?: string;
}

/**
 * wire 状态值映射为 TaskState（同 Java A2aJsonCodec.mapState）。
 *
 * @param wire wire 状态值
 * @returns 映射结果；wire 缺失时返回 undefined
 */
export function mapState(wire: string | undefined): MappedState | undefined {
    if (undefined === wire) {
        return undefined;
    }
    const state = Object.prototype.hasOwnProperty.call(STATE_BY_WIRE, wire) ? STATE_BY_WIRE[wire] : undefined;
    return undefined === state ? { state: 'UNKNOWN', raw: wire } : { state };
}

/**
 * 宽松映射子 Agent 状态（如 input_required、Working）；只用于事件展示。
 *
 * @param wire 状态原值
 * @returns 映射结果
 */
export function mapLooseState(wire: string): MappedState {
    const state = mapAgentState(wire.trim().toUpperCase().replace(/-/g, '_'));
    return 'UNKNOWN' === state ? { state, raw: wire } : { state };
}

/** 调用树沿用 Java 的大小写规则：先去掉精确的 TASK_STATE_ 前缀，再归一化状态值。 */
export function mapAgentState(wire: string | undefined): TaskState {
    const value = (wire ?? '').trim().replace(/^TASK_STATE_/, '').toLowerCase().replace(/_/g, '-');
    return mapState(value)?.state ?? 'UNKNOWN';
}

/**
 * 是否为终态。
 *
 * @param state 状态
 * @returns 终态返回 true
 */
export function isTerminal(state: TaskState | undefined): boolean {
    return 'COMPLETED' === state || 'FAILED' === state || 'CANCELED' === state || 'REJECTED' === state;
}
