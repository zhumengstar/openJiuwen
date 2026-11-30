/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Queue message lifecycle states (Python {@code core/enums.py:MessageState}).
 *
 * @since 0.1.1
 */
public enum MessageState {
    /**
     * * * "queued".
     */
    QUEUED("queued"),

    /**
     * * * "processing".
     */
    PROCESSING("processing"),

    /**
     * * * "suspended".
     */
    SUSPENDED("suspended"),

    /**
     * * * "completed".
     */
    COMPLETED("completed"),

    /**
     * * * "failed".
     */
    FAILED("failed"),

    /**
     * * * "retry".
     */
    RETRY("retry");

    private final String value;

    MessageState(String value) {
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
