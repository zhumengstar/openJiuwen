/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import java.util.Map;

/**
 * What the host should do with a confirmation the user returned.
 *
 * <p>Intent only. This module writes no task state and sends no signal; the host applies the
 * outcome through its own transport.</p>
 *
 * @since 0.1.1
 */
public sealed interface ConfirmOutcome {
    /**
     * Continue the suspended call with the user's answer.
     *
     * @param resumeInputs resume input keyed by the tool call it belongs to
     * @since 0.1.1
     */
    record Proceed(Map<String, Object> resumeInputs) implements ConfirmOutcome {
    }

    /**
     * Not a confirmation this module can act on: payload absent, action unknown, or tool call id
     * missing. The host does nothing and lets the ordinary resume path run.
     *
     * @since 0.1.1
     */
    record NotApplicable() implements ConfirmOutcome {
    }
}
