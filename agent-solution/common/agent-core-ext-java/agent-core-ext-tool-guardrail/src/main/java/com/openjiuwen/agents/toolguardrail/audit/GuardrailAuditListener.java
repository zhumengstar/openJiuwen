/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.audit;

/**
 * Outbound extension point for guardrail decision summaries.
 *
 * <p>This is the only outbound seam of the module. The signature uses JDK types and module-owned
 * types only, so the extension never depends on the host, the runtime, or any platform audit
 * infrastructure. Implementations own asynchrony and failure isolation: the extension delivers a
 * record once, never retries, and never lets a listener failure affect the tool call.</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface GuardrailAuditListener {
    /**
     * Receives one decision summary.
     *
     * @param record the decision summary, never null
     * @since 0.1.1
     */
    void onDecision(GuardrailDecisionRecord record);

    /**
     * Returns a listener that discards every record, used when the host injects none.
     *
     * @return no-op listener
     * @since 0.1.1
     */
    static GuardrailAuditListener noop() {
        return record -> {
        };
    }
}
