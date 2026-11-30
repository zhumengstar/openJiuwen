/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

/**
 * Intent identification method of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/enum.py:IntentIdentificationMethod} values.
 *
 * @since 0.1.1
 */
public enum IntentIdentificationMethod {
    /**
     * Workflow-based intent identification.
     */
    WORKFLOW("WORKFLOW"),

    /**
     * API-based intent identification.
     */
    API("API"),

    /**
     * Default (LLM) intent identification.
     */
    DEFAULT("DEFAULT");

    private final String value;

    IntentIdentificationMethod(String value) {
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
     * Python {@code IntentIdentificationMethod.from_string} parity — returns {@link #DEFAULT}
     * when unmatched.
     *
     * @param valueStr string value
     * @return matching enum or {@link #DEFAULT}
     * @since 0.1.1
     */
    public static IntentIdentificationMethod fromString(String valueStr) {
        for (IntentIdentificationMethod method : values()) {
            if (method.value.equals(valueStr)) {
                return method;
            }
        }
        return DEFAULT;
    }
}
