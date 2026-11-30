/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

/**
 * Python {@code _build_flow_api_error}.
 *
 * @since 2026-08-26
 */
public final class FlowApiErrors {
    private FlowApiErrors() {}

    /**
     * Build a FlowApi node failure (no cause chain).
     *
     * @param nodeId nodeId
     * @param status status
     * @param msg msg
     * @return result
     * @since 0.1.0
     */
    public static NodeExecutionException of(String nodeId, FlowApiStatusCode status, String msg) {
        return of(nodeId, status, msg, null);
    }

    /**
     * Build a FlowApi node failure, chaining {@code cause} like Python {@code raise ... from e}.
     *
     * <p>ISSUE-L1#19: when the status template has no {@code {msg}} placeholder, a non-blank
     * {@code msg} (typically {@link #formatCause(Throwable)}) is appended for observability.
     *
     * @param nodeId nodeId
     * @param status status
     * @param msg msg
     * @param cause original failure, may be null
     * @return result
     * @since 0.1.2
     */
    public static NodeExecutionException of(
            String nodeId, FlowApiStatusCode status, String msg, Throwable cause) {
        String safeMsg = msg == null ? "" : msg;
        String template = status.template();
        String filled;
        if (template.contains("{msg}")) {
            filled = template.replace("{msg}", safeMsg);
        } else if (!safeMsg.isEmpty()) {
            filled = template + " " + safeMsg;
        } else {
            filled = template;
        }
        NodeCauseCode causeCode =
                status == FlowApiStatusCode.WORKFLOW_API_INIT_ERROR
                        ? NodeCauseCode.NODE_CONFIG_INVALID
                        : NodeCauseCode.NODE_INVOKE_FAILED;
        // 6-arg constructor: keep both the Python error code field (M5 — recovery reads
        // errorCode()) and the chained cause (L1#19 — Python raise ... from e).
        return new NodeExecutionException(
                nodeId,
                "jiuwen.plugin",
                causeCode,
                filled + " [pythonErrorCode=" + status.code() + "]",
                status.code(),
                cause);
    }

    /**
     * ofCode.
     *
     * @param nodeId nodeId
     * @param errorCode errorCode
     * @param message message
     * @return result
     * @since 0.1.0
     */
    public static NodeExecutionException ofCode(String nodeId, int errorCode, String message) {
        return new NodeExecutionException(
                nodeId,
                "jiuwen.plugin",
                NodeCauseCode.NODE_INVOKE_FAILED,
                message + " [pythonErrorCode=" + errorCode + "]",
                errorCode);
    }

    /**
     * Python-side observability detail {@code cause: {type}: {msg}} for generic execute failures.
     *
     * @param cause original failure
     * @return formatted cause detail; never null
     * @since 0.1.2
     */
    public static String formatCause(Throwable cause) {
        if (cause == null) {
            return "cause: unknown: ";
        }
        String type = cause.getClass().getSimpleName();
        String detail = cause.getMessage();
        return "cause: " + type + ": " + (detail == null ? "" : detail);
    }
}
