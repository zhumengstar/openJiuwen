/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Handler types of the controller, mirroring the Python
 * {@code jiuwen/controller/common/enum.py:HandlerType} values.
 *
 * @since 0.1.1
 */
public enum HandlerType {
    /**
     * Workflow handler.
     */
    WORKFLOW("Workflow"),

    /**
     * Text handler.
     */
    TEXT("Text");

    private final String value;

    HandlerType(String value) {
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
}
