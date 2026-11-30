/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

/**
 * Diagnosable IR load / assembly failure.
 *
 * @since 0.1.1
 */
public final class IrAssembleException extends RuntimeException {
    private final String code;

    /**
     * Creates a new IrAssembleException instance.
     *
     * @param code String value
     * @param message String value
     */
    public IrAssembleException(String code, String message) {
        super(message);
        this.code = code == null ? "IR_ASSEMBLE_FAILED" : code;
    }

    /**
     * Creates a new IrAssembleException instance.
     *
     * @param code String value
     * @param message String value
     * @param cause Throwable value
     */
    public IrAssembleException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code == null ? "IR_ASSEMBLE_FAILED" : code;
    }

    /**
     * code.
     *
     * @return String result
     */
    public String code() {
        return code;
    }
}
