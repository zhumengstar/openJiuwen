/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.context;

/**
 * Workflow status enum, mirroring the Python
 * {@code jiuwen/controller/context_manager/workflow_context.py:WorkflowStatus}.
 *
 * @since 0.1.1
 */
public enum WorkflowStatus {
    /**
     * Not started yet.
     */
    PENDING("pending"),

    /**
     * Currently running.
     */
    RUNNING("running"),

    /**
     * Executed successfully.
     */
    COMPLETED("completed"),

    /**
     * Execution failed.
     */
    FAILED("failed"),

    /**
     * Interrupted (awaiting user input / resume).
     */
    INTERRUPTED("interrupted");

    private final String value;

    WorkflowStatus(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }

    /**
     * Resolve from a string value; unknown values fall back to {@link #PENDING}.
     *
     * @param value string value
     * @return matching enum or {@link #PENDING}
     * @since 0.1.1
     */
    public static WorkflowStatus fromString(String value) {
        for (WorkflowStatus status : values()) {
            if (status.value.equals(value)) {
                return status;
            }
        }
        return PENDING;
    }
}
