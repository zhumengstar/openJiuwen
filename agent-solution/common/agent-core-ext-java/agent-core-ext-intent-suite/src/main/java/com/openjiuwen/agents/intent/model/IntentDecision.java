/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

import java.util.List;

/**
 * Final result of one suite resolution.
 *
 * @param status suite-assigned status
 * @param intentId selected intent identifier
 * @param action generated action
 * @param message failure or unmatched description
 * @param candidates ordered candidates for an ambiguous decision
 *
 * @since 0.1.0
 */
public record IntentDecision(IntentDecisionStatus status, String intentId, IntentAction action, String message,
        List<IntentDefinition> candidates) {
    /**
     * Creates a decision with an immutable copy of its ordered candidates.
     */
    public IntentDecision {
        candidates = List.copyOf(candidates);
    }

    /**
     * Creates a decision without ambiguous candidates.
     *
     * @param status suite-assigned status
     * @param intentId selected intent identifier
     * @param action generated action
     * @param message failure or unmatched description
     */
    public IntentDecision(IntentDecisionStatus status, String intentId, IntentAction action, String message) {
        this(status, intentId, action, message, List.of());
    }
}
