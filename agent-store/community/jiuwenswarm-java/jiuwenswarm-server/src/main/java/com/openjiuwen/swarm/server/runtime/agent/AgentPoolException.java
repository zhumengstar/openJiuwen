/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

/** Stable lifecycle failure surfaced by the agent pool boundary. */
public final class AgentPoolException extends RuntimeException {
    private final String code;

    public AgentPoolException(String code, String message) {
        super(message);
        this.code = code;
    }

    public AgentPoolException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
