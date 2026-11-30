/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.audit;

/**
 * Observable outcomes of a tool guardrail evaluation.
 *
 * <p>The observer rail can only witness ALLOW and DENY, and this module's own gate produces the
 * short-circuit outcome. ASK terminates the callback chain by throwing a tool interrupt, so no
 * observer runs for it: the host emits the ASK record at its interrupt mapping point using this
 * same record type, and the runtime writes the ASK terminal record separately.</p>
 *
 * @since 0.1.1
 */
public enum GuardrailDecision {
    /** The permission engine allowed the call. */
    ALLOW,

    /** The permission engine denied the call. */
    DENY,

    /** The allowed-tools gate rejected the call before the engine ran. */
    SHORT_CIRCUIT_DENY,

    /**
     * The engine asked for user confirmation.
     *
     * <p>No terminal counterpart is recorded here: an allowed or refused confirmation resumes
     * through the whole guardrail chain and is captured as {@link #ALLOW} or {@link #DENY} on that
     * pass. Ending the whole task is not an action this release accepts.</p>
     */
    ASK
}
