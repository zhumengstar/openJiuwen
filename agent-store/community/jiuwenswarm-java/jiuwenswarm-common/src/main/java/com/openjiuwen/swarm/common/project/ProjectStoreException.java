/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

/**
 * Stable project-domain failure carrying the Web RPC error code.
 *
 * @since 0.2.5
 */
public final class ProjectStoreException extends RuntimeException {
    private final String code;

    /** Create a coded project failure. */
    public ProjectStoreException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** Return the stable public error code. */
    public String code() {
        return code;
    }
}
