/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.Optional;

/**
 * Action taken after a workflow completes, mirroring the Python
 * {@code jiuwen/controller/common/enum.py:ActionAfterCompletionType} values.
 *
 * @since 0.1.1
 */
public enum ActionAfterCompletionType {
    /**
     * Wait for user input (terminate the current run, resume later).
     */
    WAITING_USER_INPUT("WaitUserInput"),

    /**
     * Continue the controller loop.
     */
    CONTINUE("Continue"),

    /**
     * Terminate the whole task.
     */
    TERMINATE("Terminal");

    private final String value;

    ActionAfterCompletionType(String value) {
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
     * Python {@code ActionAfterCompletionType.from_string} parity.
     *
     * @param valueStr string value
     * @return matching enum or empty when not found
     * @since 0.1.1
     */
    public static Optional<ActionAfterCompletionType> fromString(String valueStr) {
        for (ActionAfterCompletionType actionType : values()) {
            if (actionType.value.equals(valueStr)) {
                return Optional.of(actionType);
            }
        }
        return Optional.empty();
    }
}
