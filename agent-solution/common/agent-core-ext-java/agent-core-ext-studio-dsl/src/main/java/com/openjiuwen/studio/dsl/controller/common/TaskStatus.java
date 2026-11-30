/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Task lifecycle statuses of the controller's task queue, mirroring the Python
 * {@code jiuwen/controller/common/task_type.py:TaskStatus} values.
 *
 * @since 0.1.1
 */
public enum TaskStatus {
    /**
     * Pending execution.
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
     * Cancelled.
     */
    CANCELLED("cancelled"),

    /**
     * Unknown task — the lookup default of {@code TaskQueue.get_task_status} (Python
     * {@code task_queue.py:TaskStatus.UNKNOWN}).
     *
     * @since 0.1.1
     */
    UNKNOWN("unknown");

    private final String value;

    TaskStatus(String value) {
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
     * Python {@code TaskStatus.from_string} parity — returns {@link #PENDING} when unmatched.
     *
     * @param s string value
     * @return matching enum or {@link #PENDING}
     * @since 0.1.1
     */
    public static TaskStatus fromString(String s) {
        for (TaskStatus status : values()) {
            if (status.value.equals(s)) {
                return status;
            }
        }
        return PENDING;
    }
}
