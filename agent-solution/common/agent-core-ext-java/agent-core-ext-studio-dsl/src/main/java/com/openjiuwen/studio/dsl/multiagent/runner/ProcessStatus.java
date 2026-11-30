/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Pump-loop processing outcome (Python {@code core/enums.py:ProcessStatus}).
 *
 * @since 0.1.1
 */
public enum ProcessStatus {
    /**
     * * * "completed" — envelope dispatched successfully.
     */
    COMPLETED("completed"),

    /**
     * * * "suspended".
     */
    SUSPENDED("suspended"),

    /**
     * * * "error" — envelope processing failed.
     */
    ERROR("error"),

    /**
     * * * "no_messages" — shutdown sentinel received.
     */
    NO_MESSAGES("no_messages"),

    /**
     * * * "interrupted" — runner stopped.
     */
    INTERRUPTED("interrupted");

    private final String value;

    ProcessStatus(String value) {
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
