/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

/** Safe typed error returned by read-only project Git inspection. */
public final class ProjectGitException extends RuntimeException {
    private final String code;

    /** Create an error with a stable public code. */
    public ProjectGitException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** @return stable wire error code */
    public String code() {
        return code;
    }
}
