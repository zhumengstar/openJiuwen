/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import java.util.Optional;

/**
 * Workflow types of the controller, mirroring the Python
 * {@code jiuwen/controller/common/enum.py:WorkflowType} values.
 *
 * @since 0.1.1
 */
public enum WorkflowType {
    /**
     * Start workflow (runs first).
     */
    START(0),

    /**
     * End workflow (runs last).
     */
    END(1),

    /**
     * Global workflow (runs on every cycle).
     */
    GLOBAL(2),

    /**
     * General workflow (dispatched by name).
     */
    GENERAL(3),

    /**
     * Default workflow (runs when no intent matched).
     */
    DEFAULT(4),

    /**
     * Intent workflow (matched by intent detection).
     */
    INTENT(5);

    private final int value;

    WorkflowType(int value) {
        this.value = value;
    }

    /**
     * value.
     *
     * @return int value
     * @since 0.1.1
     */
    public int getValue() {
        return value;
    }

    /**
     * Resolve from an int value; unknown values return empty (Python falls back to
     * {@code WorkflowType.GENERAL} at call sites).
     *
     * @param value int value
     * @return matching enum or empty
     * @since 0.1.1
     */
    public static Optional<WorkflowType> fromValue(int value) {
        for (WorkflowType type : values()) {
            if (type.value == value) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
