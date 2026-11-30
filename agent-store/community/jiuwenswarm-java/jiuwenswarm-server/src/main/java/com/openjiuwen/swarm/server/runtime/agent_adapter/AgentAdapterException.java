/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

/** Stable adapter failure exposed to protocol translators without leaking implementation details. */
public final class AgentAdapterException extends RuntimeException {
    private final String code;

    /** Create a typed adapter failure. */
    public AgentAdapterException(String code, String message) {
        super(message);
        this.code = code == null || code.isBlank() ? "AGENT_ADAPTER_ERROR" : code;
    }

    /** Create a typed adapter failure with its internal cause retained. */
    public AgentAdapterException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code == null || code.isBlank() ? "AGENT_ADAPTER_ERROR" : code;
    }

    /** Return the stable programmatic failure code. */
    public String code() {
        return code;
    }
}
