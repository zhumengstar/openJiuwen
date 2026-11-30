/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.exec;

import com.openjiuwen.core.common.exception.ExecutionError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;

import java.util.Map;

/**
 * Distinguishable node failure surface (FEAT-031 MUST).
 *
 * <p>Extends the core {@link ExecutionError} for the same reason Python's {@code JiuWenBaseException}
 * extends the engine's {@code ExecutionError}: {@code Vertex.runExecutable} rethrows {@code BaseError}
 * unchanged but wraps every other throwable into {@code WORKFLOW_COMPONENT_EXECUTION_ERROR} (dropping
 * the cause), which would erase the business error code while it crosses the core boundary — e.g. a
 * nested sub-workflow's child failure. The core status stays {@code WORKFLOW_COMPONENT_EXECUTION_ERROR}
 * so the outward code is unchanged; the Python code travels in {@link #errorCode()}.
 *
 * @since 2026-08-17
 */
public class NodeExecutionException extends ExecutionError {
    /**
     * Python {@code JiuWenBaseException} carries an error_code; Java failures that have no
     * business code fall back to the same sentinel Python uses for non-business exceptions
     * ({@code exception_handler._format_inner_exception}).
     */
    public static final int NO_ERROR_CODE = -1;

    private final String nodeId;
    private final String nodeType;
    private final NodeCauseCode causeCode;
    private final int errorCode;

    /**
     * NodeExecutionException.
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param causeCode causeCode
     * @param reason reason
     */
    public NodeExecutionException(String nodeId, String nodeType, NodeCauseCode causeCode, String reason) {
        this(nodeId, nodeType, causeCode, reason, NO_ERROR_CODE, null);
    }

    /**
     * NodeExecutionException.
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param causeCode causeCode
     * @param reason reason
     * @param cause cause
     */
    public NodeExecutionException(
            String nodeId, String nodeType, NodeCauseCode causeCode, String reason, Throwable cause) {
        this(nodeId, nodeType, causeCode, reason, NO_ERROR_CODE, cause);
    }

    /**
     * NodeExecutionException carrying the Python business error code.
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param causeCode causeCode
     * @param reason reason
     * @param errorCode Python error code ({@link #NO_ERROR_CODE} when none)
     */
    public NodeExecutionException(
            String nodeId, String nodeType, NodeCauseCode causeCode, String reason, int errorCode) {
        this(nodeId, nodeType, causeCode, reason, errorCode, null);
    }

    /**
     * NodeExecutionException carrying the Python business error code.
     *
     * @param nodeId nodeId
     * @param nodeType nodeType
     * @param causeCode causeCode
     * @param reason reason
     * @param errorCode Python error code ({@link #NO_ERROR_CODE} when none)
     * @param cause cause
     */
    public NodeExecutionException(
            String nodeId, String nodeType, NodeCauseCode causeCode, String reason, int errorCode, Throwable cause) {
        super(
                StatusCode.WORKFLOW_COMPONENT_EXECUTION_ERROR,
                format(nodeId, nodeType, causeCode, reason),
                null,
                cause,
                Map.of());
        this.nodeId = nodeId;
        this.nodeType = nodeType;
        this.causeCode = causeCode;
        this.errorCode = errorCode;
    }

    private static String format(String nodeId, String nodeType, NodeCauseCode code, String reason) {
        return "nodeId=" + nodeId + ", nodeType=" + nodeType + ", causeCode=" + code + ", reason=" + reason;
    }

    /**
     * nodeId.
     *
     * @return result
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * nodeType.
     *
     * @return result
     */
    public String nodeType() {
        return nodeType;
    }

    /**
     * causeCode.
     *
     * @return result
     */
    public NodeCauseCode causeCode() {
        return causeCode;
    }

    /**
     * Python business error code, or {@link #NO_ERROR_CODE} when the failure carries none.
     *
     * @return error code
     */
    public int errorCode() {
        return errorCode;
    }
}
