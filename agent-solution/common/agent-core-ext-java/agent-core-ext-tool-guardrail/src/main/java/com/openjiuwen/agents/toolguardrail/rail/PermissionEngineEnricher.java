/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

/**
 * Optional lookup that recovers the rule behind an ALLOW decision.
 *
 * <p>An allowed call leaves no trace in the callback context, so its matched rule cannot be read
 * back. When the host wants complete audit fields it can supply an enricher that re-runs the pure
 * decision function against the same snapshot. This affects audit completeness only and never the
 * decision itself; it is off by default because it doubles evaluation cost on the hot path.</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface PermissionEngineEnricher {
    /**
     * Returns the rule that allowed the call.
     *
     * @param toolName normalized tool name
     * @param toolArgs tool arguments as passed to the call, may be null
     * @return matched rule, or empty when unknown
     * @since 0.1.1
     */
    String matchedRuleFor(String toolName, Object toolArgs);
}
