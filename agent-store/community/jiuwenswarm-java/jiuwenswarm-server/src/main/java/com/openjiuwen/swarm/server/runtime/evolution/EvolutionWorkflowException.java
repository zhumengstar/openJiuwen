/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.evolution;

/** Stable domain failure raised by the evolution workflow service. */
public final class EvolutionWorkflowException extends RuntimeException {
    private final String code;

    public EvolutionWorkflowException(String code, String message) {
        super(message);
        this.code = code;
    }

    public EvolutionWorkflowException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
