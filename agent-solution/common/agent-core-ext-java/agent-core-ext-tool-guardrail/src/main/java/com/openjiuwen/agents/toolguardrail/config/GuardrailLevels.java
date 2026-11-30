/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.config;

import java.util.List;
import java.util.Locale;

/**
 * The three decision values a guardrail configuration may carry.
 *
 * <p>Strictness runs deny &gt; ask &gt; allow. This module does not merge configurations — layering
 * and its strictness discipline belong to whoever writes the configuration files — so only
 * validation and normalization live here.</p>
 *
 * @since 0.1.2
 */
public final class GuardrailLevels {
    /** Let the call through. */
    public static final String ALLOW = "allow";

    /** Suspend and ask the user. */
    public static final String ASK = "ask";

    /** Refuse the call. */
    public static final String DENY = "deny";

    /** Accepted values, least strict first. */
    public static final List<String> ORDERED = List.of(ALLOW, ASK, DENY);

    private GuardrailLevels() {
    }

    /**
     * Validates a level and returns it trimmed and lower-cased.
     *
     * <p>There is deliberately no lenient variant that hands back null or an empty value for an
     * unusable input: a decision that silently becomes nothing is a guardrail that silently stops
     * guarding. Callers that allow a level to be absent check for absence themselves and skip the
     * call.</p>
     *
     * @param level raw value
     * @param fieldPath configuration path reported when the value is rejected
     * @return normalized value, never null
     * @throws IllegalArgumentException when the value is null or not one of the three
     * @since 0.1.2
     */
    public static String require(String level, String fieldPath) {
        String normalized = level == null ? "" : level.trim().toLowerCase(Locale.ROOT);
        if (!ORDERED.contains(normalized)) {
            throw new IllegalArgumentException(fieldPath + ": expected one of " + ORDERED + " but was '" + level + "'");
        }
        return normalized;
    }
}
