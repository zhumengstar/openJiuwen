/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.config;

import java.util.List;
import java.util.Objects;

/**
 * One command-level rule: a wildcard pattern over the command, the decision it produces, and the
 * tools it applies to.
 *
 * <p>{@code pattern} is a whole-string wildcard match ({@code *} and {@code ?}), not a regular
 * expression: no anchoring is needed and regex metacharacters carry no meaning.</p>
 *
 * @param id rule identifier, unique within one configuration
 * @param pattern wildcard pattern matched against the whole command
 * @param action decision produced on a match
 * @param tools tools the rule applies to; empty means the shell tool only
 * @since 0.1.2
 */
public record RuleConfig(String id, String pattern, String action, List<String> tools) {
    /** Tools a rule applies to when it does not name any: command-level rules only mean something for the shell. */
    public static final List<String> DEFAULT_TOOLS = List.of("bash");

    /**
     * Canonical constructor: validates and normalizes.
     *
     * @since 0.1.2
     */
    public RuleConfig {
        Objects.requireNonNull(id, "rules[].id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("rules[].id: must not be blank");
        }
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("rules[" + id + "].pattern: must not be blank");
        }
        action = GuardrailLevels.require(action, "rules[" + id + "].action");
        tools = tools == null || tools.isEmpty() ? DEFAULT_TOOLS : List.copyOf(tools);
    }
}
