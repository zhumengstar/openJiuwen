/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsubworkflow;

import com.openjiuwen.core.common.exception.ExecutionError;
import com.openjiuwen.core.common.exception.StatusCode;

import java.util.Map;

/**
 * Python {@code SubWorkflowStatusCode} / {@code build_sub_workflow_error}.
 *
 * <p>Extends the core {@link ExecutionError} so the core graph rethrows it unchanged instead of
 * wrapping it into {@code WORKFLOW_COMPONENT_EXECUTION_ERROR} — Python does the same by deriving
 * {@code JiuWenBaseException} from {@code ExecutionError} and re-raising it bare
 * ({@code sub_workflow.py} {@code except JiuWenBaseException: raise}). Without this the 101160-101164
 * codes are lost whenever the failure crosses a component boundary (e.g. a nested sub-workflow).
 *
 * @since 2026-08-26
 */
public final class SubWorkflowException extends ExecutionError {
    /**
     * CONFIG_VALIDATION_ERROR.
     *
     * @since 0.1.0
     */
    public static final int CONFIG_VALIDATION_ERROR = 101160;

    /**
     * WORKFLOW_INSTANCE_NOT_FOUND.
     *
     * @since 0.1.0
     */
    public static final int WORKFLOW_INSTANCE_NOT_FOUND = 101161;

    /**
     * EXECUTION_ERROR.
     *
     * @since 0.1.0
     */
    public static final int EXECUTION_ERROR = 101162;

    /**
     * STREAM_ERROR.
     *
     * @since 0.1.0
     */
    public static final int STREAM_ERROR = 101163;

    /**
     * EXECUTION_TIMEOUT.
     *
     * @since 0.1.0
     */
    public static final int EXECUTION_TIMEOUT = 101164;

    private final int errorCode;

    /**
     * SubWorkflowException.
     *
     * @param errorCode errorCode
     * @param message message
     * @since 0.1.0
     */
    public SubWorkflowException(int errorCode, String message) {
        this(errorCode, message, null);
    }

    /**
     * SubWorkflowException.
     *
     * @param errorCode errorCode
     * @param message message
     * @param cause cause
     * @since 0.1.0
     */
    public SubWorkflowException(int errorCode, String message, Throwable cause) {
        super(StatusCode.WORKFLOW_COMPONENT_EXECUTION_ERROR, message, null, cause, Map.of());
        this.errorCode = errorCode;
    }

    /**
     * errorCode.
     *
     * @return result
     * @since 0.1.0
     */
    public int errorCode() {
        return errorCode;
    }

    /**
     * executionError.
     *
     * @param errorMsg errorMsg
     * @return result
     * @since 0.1.0
     */
    public static SubWorkflowException executionError(String errorMsg) {
        return new SubWorkflowException(
                EXECUTION_ERROR, "sub_workflow execution error, reason: " + errorMsg);
    }

    /**
     * executionError.
     *
     * @param errorMsg errorMsg
     * @param cause cause
     * @return result
     * @since 0.1.0
     */
    public static SubWorkflowException executionError(String errorMsg, Throwable cause) {
        return new SubWorkflowException(
                EXECUTION_ERROR, "sub_workflow execution error, reason: " + errorMsg, cause);
    }

    /**
     * streamError.
     *
     * @param errorMsg errorMsg
     * @param cause cause
     * @return result
     * @since 0.1.0
     */
    public static SubWorkflowException streamError(String errorMsg, Throwable cause) {
        return new SubWorkflowException(
                STREAM_ERROR, "sub_workflow stream error, reason: " + errorMsg, cause);
    }

    /**
     * instanceNotFound.
     *
     * @param workflowId workflowId
     * @return result
     * @since 0.1.0
     */
    public static SubWorkflowException instanceNotFound(String workflowId) {
        return new SubWorkflowException(
                WORKFLOW_INSTANCE_NOT_FOUND,
                "sub_workflow instance not found, workflow_id: " + workflowId);
    }

    /**
     * timeout.
     *
     * @param timeoutSeconds timeoutSeconds
     * @return result
     * @since 0.1.0
     */
    public static SubWorkflowException timeout(long timeoutSeconds) {
        return new SubWorkflowException(
                EXECUTION_TIMEOUT,
                "sub_workflow execution timed out after " + timeoutSeconds + "s");
    }
}
