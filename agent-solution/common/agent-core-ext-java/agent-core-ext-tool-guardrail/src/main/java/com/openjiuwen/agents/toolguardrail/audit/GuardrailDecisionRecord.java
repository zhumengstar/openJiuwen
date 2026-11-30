/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.audit;

import java.util.Objects;

/**
 * Immutable summary of one guardrail decision, handed to the host audit listener.
 *
 * <p>Lifetime is a single tool invocation: assembled at the observation point, delivered to the
 * listener, then discarded. This extension neither persists nor aggregates records, and does not
 * carry trace identity: the trace five-tuple is produced and propagated by the runtime, so the host
 * listener completes it from its own context when writing the record to the audit channel.</p>
 *
 * @since 0.1.1
 */
public final class GuardrailDecisionRecord {
    private final GuardrailDecision decision;

    private final String toolName;

    private final String toolCallId;

    private final String matchedRule;

    private final long timestamp;

    /**
     * Creates a decision record.
     *
     * @param decision observed decision, never null
     * @param toolName normalized tool name, never null
     * @param toolCallId tool call identifier, empty when the call carries none
     * @param matchedRule rule that produced the decision, empty when not recoverable
     * @param timestamp epoch millis at observation time
     * @since 0.1.1
     */
    public GuardrailDecisionRecord(GuardrailDecision decision, String toolName, String toolCallId, String matchedRule,
            long timestamp) {
        this.decision = Objects.requireNonNull(decision, "decision");
        this.toolName = toolName == null ? "" : toolName;
        this.toolCallId = toolCallId == null ? "" : toolCallId;
        this.matchedRule = matchedRule == null ? "" : matchedRule;
        this.timestamp = timestamp;
    }

    /**
     * Returns the observed decision.
     *
     * @return decision
     * @since 0.1.1
     */
    public GuardrailDecision getDecision() {
        return decision;
    }

    /**
     * Returns the normalized tool name.
     *
     * @return tool name
     * @since 0.1.1
     */
    public String getToolName() {
        return toolName;
    }

    /**
     * Returns the tool call identifier.
     *
     * @return tool call id, possibly empty
     * @since 0.1.1
     */
    public String getToolCallId() {
        return toolCallId;
    }

    /**
     * Returns the rule that produced the decision.
     *
     * @return matched rule, empty when not recoverable from the callback context
     * @since 0.1.1
     */
    public String getMatchedRule() {
        return matchedRule;
    }

    /**
     * Returns the observation timestamp.
     *
     * @return epoch millis
     * @since 0.1.1
     */
    public long getTimestamp() {
        return timestamp;
    }

    @Override
    public String toString() {
        return "GuardrailDecisionRecord{decision=" + decision + ", toolName=" + toolName + ", toolCallId=" + toolCallId
                + ", matchedRule=" + matchedRule + ", timestamp=" + timestamp + '}';
    }
}
