/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Member agent lifecycle states (Python {@code core/enums.py:AgentStatus}). Unused by the live
 * pump path like the Python oracle; carried for protocol parity.
 *
 * @since 0.1.1
 */
public enum AgentStatus {
    /**
     * * * "pending".
     */
    PENDING("pending"),

    /**
     * * * "running".
     */
    RUNNING("running"),

    /**
     * * * "completed".
     */
    COMPLETED("completed"),

    /**
     * * * "failed".
     */
    FAILED("failed");

    private final String value;

    AgentStatus(String value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return Python enum string value
     * @since 0.1.1
     */
    public String getValue() {
        return value;
    }
}
