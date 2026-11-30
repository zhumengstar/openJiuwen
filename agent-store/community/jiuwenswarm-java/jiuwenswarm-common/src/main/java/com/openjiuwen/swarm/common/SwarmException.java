/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common;

/**
 * Lightweight unchecked exception for the {@code swarm.common} layer.
 *
 * <p>Carries an optional integer {@code code} and the original {@code cause}. Used at module boundaries to wrap
 * checked exceptions ({@link java.io.IOException}, {@link java.security.GeneralSecurityException}) so the public API
 * stays unchecked.
 *
 * @since 0.2.0
 */
public class SwarmException extends RuntimeException {

    private final int code;

    /**
     * @param message message
     * @since 0.2.0
     */
    public SwarmException(String message) {
        super(message);
        this.code = 0;
    }

    /**
     * @param message message
     * @param cause original cause
     * @since 0.2.0
     */
    public SwarmException(String message, Throwable cause) {
        super(message, cause);
        this.code = 0;
    }

    /**
     * @param code numeric error code
     * @param message message
     * @param cause original cause
     * @since 0.2.0
     */
    public SwarmException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * @return numeric error code (0 when unset)
     * @since 0.2.0
     */
    public int getCode() {
        return code;
    }
}
