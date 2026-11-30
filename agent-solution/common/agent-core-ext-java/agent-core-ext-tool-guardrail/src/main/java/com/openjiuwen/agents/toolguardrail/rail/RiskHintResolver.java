/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import java.util.List;

/**
 * Grades the risk of the call awaiting confirmation.
 *
 * <p>The guardrail publishes facts, not sentences: the confirmation payload carries the command,
 * the rules it matched and this grade, and the client composes whatever wording it shows. That is
 * why nothing here returns prose.</p>
 *
 * @since 0.1.1
 */

public interface RiskHintResolver {
    /** Grade for a call whose confirmation was raised by a hard rule. */
    String HIGH = "high";

    /** Grade for a call that needs confirming because of the tool itself, not a rule about it. */
    String MEDIUM = "medium";

    /**
     * Grades one call.
     *
     * @param toolName tool awaiting confirmation
     * @param matchedRules rule identifiers behind the decision, file-guard hits included
     * @return {@link #HIGH} or {@link #MEDIUM}
     * @since 0.1.1
     */
    String riskHintFor(String toolName, List<String> matchedRules);

    /**
     * Default grading, by what the decision came from.
     *
     * <p>A built-in safety rule, a command rule or a file-guard rule is about this very call, so it
     * grades high. A tool-level decision or the configured default says nothing about the call
     * itself — every invocation of that tool would be treated the same way — so it grades medium.
     * The engine always names what it matched, so there is no "nothing matched" case to fall back
     * on.</p>
     *
     * @return default resolver
     * @since 0.1.1
     */
    static RiskHintResolver defaults() {
        return (toolName, matchedRules) -> {
            if (matchedRules == null) {
                return MEDIUM;
            }
            for (String rule : matchedRules) {
                if (rule != null && (rule.startsWith("tiered_policy:builtin")
                        || rule.startsWith("tiered_policy:rules") || rule.startsWith("file_guard"))) {
                    return HIGH;
                }
            }
            return MEDIUM;
        };
    }
}
