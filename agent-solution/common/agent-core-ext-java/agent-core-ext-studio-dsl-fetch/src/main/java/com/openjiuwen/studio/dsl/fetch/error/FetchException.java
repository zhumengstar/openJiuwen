/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.error;

/**
 * Diagnosable failure during IR pull / bundle write.
 *
 * @since 0.1.1
 */
public final class FetchException extends RuntimeException {
    private final String code;

    /**
     * Creates a new FetchException instance.
     *
     * @param code String value
     * @param message String value
     */
    public FetchException(String code, String message) {
        super(message);
        this.code = code == null ? "FETCH_FAILED" : code;
    }

    /**
     * Creates a new FetchException instance.
     *
     * @param code String value
     * @param message String value
     * @param cause Throwable value
     */
    public FetchException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code == null ? "FETCH_FAILED" : code;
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
