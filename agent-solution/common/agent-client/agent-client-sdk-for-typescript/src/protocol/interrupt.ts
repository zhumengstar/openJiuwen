/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import type { ConfirmAction, ConfirmationView } from '../api/types.js';
import { assignDefined, isObject, path, scalarText, type JsonObject } from '../platform/values.js';

/** 中断种类（同 Java A2aJsonCodec.Kind）。 */
export type InterruptKind = 'client_tool' | 'user_input' | 'tool_permission_ask' | 'unsupported';

/** 解析诊断。 */
export interface Diagnostic {
    code: string;
    message: string;
    detail?: unknown;
}

/** 确认载荷解析结果（不含本地轮次信息）。 */
export type ParsedConfirmation = Omit<ConfirmationView, 'round' | 'openedAt' | 'deadline'>;

/** 一条中断。 */
export interface Interrupt {
    kind: InterruptKind;
    rawKind: string;
    toolCallId?: string;
    toolName?: string;
    arguments: JsonObject;
    prompt?: string;
    deadlineMs?: number;
    context?: JsonObject;
    confirmation?: ParsedConfirmation;
    diagnostics: Diagnostic[];
}

const RISKS: Readonly<Record<string, ConfirmationView['risk']>> = {
    low: 'LOW',
    medium: 'MEDIUM',
    high: 'HIGH',
    critical: 'CRITICAL',
};

/**
 * 从状态节点读取 _interrupt 并解析为中断列表（同 Java parseInterrupts）。
 *
 * @param result 响应 result 节点（或 Task 节点）
 * @param status 状态节点
 * @returns 中断列表；没有中断时为空
 */
export function parseInterrupts(result: unknown, status: unknown): Interrupt[] {
    let node = path(status, 'message', 'metadata', '_interrupt');
    if (undefined === node || null === node) {
        node = path(status, 'metadata', '_interrupt');
    }
    if (undefined === node || null === node) {
        node = path(result, 'metadata', '_interrupt');
    }
    if (undefined === node || null === node) {
        return [];
    }
    const items = path(node, 'items');
    if (!Array.isArray(items) || 0 === items.length) {
        return [parseInterrupt(node)];
    }
    return items.filter(isObject).map((item) => parseInterrupt(item));
}

function kindOf(kindNode: unknown): { kind: InterruptKind; raw: string } {
    const raw = undefined === kindNode || null === kindNode ? 'client_tool' : scalarText(kindNode) ?? '';
    if ('client_tool' === raw || 'user_input' === raw || 'tool_permission_ask' === raw) {
        return { kind: raw, raw };
    }
    return { kind: 'unsupported', raw };
}

function parseInterrupt(node: unknown): Interrupt {
    const value = path(node, 'payload', 'value');
    const source = isObject(node) && ('toolCallId' in node || !isObject(value)) ? node : value;
    const context = path(source, 'context');
    const kindNode = isObject(context) && '_interrupt_kind' in context ? context._interrupt_kind : path(source, 'kind');
    const { kind, raw } = kindOf(kindNode);
    const argsNode = isObject(context) && 'arguments' in context ? context.arguments : path(source, 'arguments');
    const deadline = path(source, 'deadlineMs');
    const interrupt: Interrupt = {
        kind,
        rawKind: raw,
        arguments: isObject(argsNode) ? { ...argsNode } : {},
        diagnostics: [],
    };
    assignDefined(interrupt, 'toolCallId', nullableText(path(source, 'toolCallId')));
    assignDefined(interrupt, 'toolName', nullableText(path(source, 'toolName')));
    assignDefined(interrupt, 'prompt', nullableText(path(source, 'message')) ?? nullableText(path(source, 'prompt')));
    assignDefined(interrupt, 'deadlineMs', typeof deadline === 'number' && Number.isFinite(deadline)
        ? deadline : undefined);
    assignDefined(interrupt, 'context', isObject(context) ? context : undefined);
    if ('tool_permission_ask' === kind && hasTarget(interrupt)) {
        const parsed = parseConfirmation(interrupt.toolCallId as string, interrupt.toolName as string,
            path(context, 'guardrail_ask'), interrupt.diagnostics);
        assignDefined(interrupt, 'confirmation', parsed);
    } else if ('unsupported' === kind) {
        interrupt.diagnostics.push({
            code: 'INTERRUPT_KIND_UNSUPPORTED',
            message: `unsupported interrupt kind: ${raw}`,
        });
    } else {
        return interrupt;
    }
    return interrupt;
}

function nullableText(value: unknown): string | undefined {
    if (undefined === value || null === value) {
        return undefined;
    }
    return scalarText(value) ?? '';
}

/**
 * 是否带齐续接目标（toolCallId 与 toolName 均非空）。
 *
 * @param interrupt 中断
 * @returns 带齐返回 true
 */
export function hasTarget(interrupt: Interrupt): boolean {
    return undefined !== interrupt.toolCallId && '' !== interrupt.toolCallId.trim()
        && undefined !== interrupt.toolName && '' !== interrupt.toolName.trim();
}

function parseConfirmation(toolCallId: string, toolName: string, ask: unknown,
    diagnostics: Diagnostic[]): ParsedConfirmation | undefined {
    const missing = missingFields(ask);
    if (0 < missing.length) {
        diagnostics.push(invalid(toolCallId, `missing or mistyped fields [${missing.join(', ')}]`));
        return undefined;
    }
    const fields = ask as JsonObject;
    const rules = fields.matched_rules as unknown[];
    const hits = fields.file_guard_hits as unknown[];
    if (!rules.every(isObject) || !hits.every(isObject)) {
        diagnostics.push(invalid(toolCallId, 'matched_rules or file_guard_hits item is not an object'));
        return undefined;
    }
    const actions = parseActions(toolCallId, fields.actions as unknown[], diagnostics);
    if (0 === actions.length) {
        diagnostics.push(invalid(toolCallId, 'actions has no recognised action'));
        return undefined;
    }
    const rawRisk = fields.risk_hint as string;
    const risk = RISKS[rawRisk.toLowerCase()] ?? 'UNKNOWN';
    if ('UNKNOWN' === risk) {
        diagnostics.push({ code: 'UNKNOWN_RISK',
            message: `unknown risk_hint '${rawRisk}' for toolCallId ${toolCallId}` });
    }
    const view: ParsedConfirmation = {
        confirmationRef: toolCallId,
        toolCallId,
        toolName,
        commandSummary: fields.command_summary as string,
        matchedRules: rules.map((rule) => optionalTexts({ id: text(rule, 'id') }, rule, ['source', 'raw'])),
        fileGuardHits: hits.map((hit) => optionalTexts({ path: text(hit, 'path') }, hit, ['match', 'raw'])),
        decision: fields.decision as string,
        risk,
        allowedActions: actions,
    };
    if ('UNKNOWN' === risk) {
        view.rawRisk = rawRisk;
    }
    return view;
}

function missingFields(ask: unknown): string[] {
    if (!isObject(ask)) {
        return ['guardrail_ask'];
    }
    const missing: string[] = [];
    const checks: [string, (v: unknown) => boolean][] = [
        ['command_summary', (v) => typeof v === 'string'],
        ['matched_rules', Array.isArray],
        ['file_guard_hits', Array.isArray],
        ['decision', (v) => typeof v === 'string'],
        ['risk_hint', (v) => typeof v === 'string'],
        ['actions', Array.isArray],
    ];
    for (const [field, check] of checks) {
        if (!check(ask[field])) {
            missing.push(field);
        }
    }
    return missing;
}

function parseActions(toolCallId: string, wire: unknown[], diagnostics: Diagnostic[]): ConfirmAction[] {
    const actions: ConfirmAction[] = [];
    for (const item of wire) {
        const value = scalarText(item) ?? '';
        if ('allow' === value || 'reject' === value || 'cancel' === value) {
            if (!actions.includes(value)) {
                actions.push(value);
            }
        } else {
            diagnostics.push({
                code: 'UNKNOWN_ACTION',
                message: `ignored unknown confirmation action '${value}' for toolCallId ${toolCallId}`,
            });
        }
    }
    return actions;
}

function text(node: unknown, field: string): string {
    return scalarText(path(node, field)) ?? '';
}

function optionalTexts<T extends object>(base: T, node: unknown, fields: string[]): T {
    const out: Record<string, string> = { ...(base as Record<string, string>) };
    for (const field of fields) {
        const value = scalarText(path(node, field));
        if (undefined !== value) {
            out[field] = value;
        }
    }
    return out as T;
}

function invalid(toolCallId: string, reason: string): Diagnostic {
    return { code: 'INVALID_CONFIRMATION', message: `invalid guardrail_ask for toolCallId ${toolCallId}: ${reason}` };
}
