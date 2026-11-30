/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

import java.util.List;

/** Minimal implementation-neutral trace attached to one loop-forest branch. */
public record LoopForestTrace(List<?> phases, TerminalReason terminalReason, int verifyIterations) {
    /** Terminal outcome of a branch. */
    public enum TerminalReason {
        PASSED,
        ACCEPT_PARTIAL,
        MAX_RETRIES_EXCEEDED,
        INCONCLUSIVE
    }

    /**
     * Creates an immutable trace.
     *
     * @param phases trace phases
     * @param terminalReason terminal branch outcome
     * @param verifyIterations verification iterations
     */
    public LoopForestTrace {
        phases = phases == null ? List.of() : List.copyOf(phases);
        java.util.Objects.requireNonNull(terminalReason, "terminalReason");
    }
}