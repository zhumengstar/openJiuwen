/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/** 工具结果回填内容。 */
export interface ToolOutcome {
    toolCallId: string;
    status: 'ok' | 'error' | 'rejected' | 'timeout';
    result?: unknown;
    resultRef?: string;
    errorCode?: string;
    message?: string;
}

/**
 * 渲染观察文本（同 Java ObservationTextRenderer）：紧凑 JSON，键顺序
 * toolCallId, status, result | resultRef | errorCode, message。
 *
 * @param outcome 工具结果
 * @returns 观察文本
 */
export function renderObservation(outcome: ToolOutcome): string {
    const out: Record<string, unknown> = { toolCallId: outcome.toolCallId, status: outcome.status };
    if ('ok' === outcome.status) {
        if (undefined !== outcome.result) {
            out.result = outcome.result;
        }
        if (undefined !== outcome.resultRef) {
            out.resultRef = outcome.resultRef;
        }
    } else {
        if (undefined !== outcome.errorCode) {
            out.errorCode = outcome.errorCode;
        }
        if (undefined !== outcome.message) {
            out.message = outcome.message;
        }
    }
    try {
        return JSON.stringify(out);
    } catch {
        return JSON.stringify({
            toolCallId: outcome.toolCallId,
            status: 'error',
            errorCode: 'tool_execution_error',
            message: 'result not serializable',
        });
    }
}
