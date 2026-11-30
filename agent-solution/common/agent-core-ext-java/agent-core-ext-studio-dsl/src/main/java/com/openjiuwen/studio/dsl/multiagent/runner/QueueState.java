/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Queue aggregate states (Python {@code core/enums.py:QueueState}). Unused by the live pump path
 * like the Python oracle; carried for protocol parity.
 *
 * @since 0.1.1
 */
public enum QueueState {
    /**
     * * * "processing".
     */
    PROCESSING("processing"),

    /**
     * * * "suspended".
     */
    SUSPENDED("suspended"),

    /**
     * * * "idle".
     */
    IDLE("idle"),

    /**
     * * * "draining".
     */
    DRAINING("draining");

    private final String value;

    QueueState(String value) {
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
