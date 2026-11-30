/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Compatibility tests for {@link CompactPartialPrompts}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/compact_partial_prompts.py}.
 *
 * <p>The class is a pure data carrier (string constants) so the tests
 * assert structure rather than behavior: presence of the model-facing
 * directives, parity with the Python source, and absence of accidental
 * drift.
 */
class CompactPartialPromptsTest {

    @Test
    void noToolsPreambleMatchesPython() {
        assertThat(CompactPartialPrompts.NO_TOOLS_PREAMBLE)
                .startsWith("CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.")
                .contains("Do NOT use any tools whatsoever.")
                .contains("Tool calls will be REJECTED and will waste your only turn.")
                .endsWith("<analysis> block followed by a <summary> block.\n\n");
    }

    @Test
    void partialCompactPromptMentionsRecencyAndAnalysis() {
        String p = CompactPartialPrompts.PARTIAL_COMPACT_PROMPT;
        assertThat(p).contains("RECENT portion");
        assertThat(p).contains("<analysis>");
        assertThat(p).contains("<summary>");
        assertThat(p).contains("Primary Request and Intent");
        assertThat(p).contains("Optional Next Step");
    }

    @Test
    void partialCompactUpToPromptMentionsPrefixedSummary() {
        String p = CompactPartialPrompts.PARTIAL_COMPACT_UP_TO_PROMPT;
        assertThat(p).contains("placed at the start of a continuing session");
        assertThat(p).contains("Work Completed");
        assertThat(p).contains("Context for Continuing Work");
    }

    @Test
    void fromAndUpToPromptsAreNotIdentical() {
        assertThat(CompactPartialPrompts.PARTIAL_COMPACT_PROMPT)
                .isNotEqualTo(CompactPartialPrompts.PARTIAL_COMPACT_UP_TO_PROMPT);
    }

    @Test
    void noToolsPreambleIsShorterThanBothCompacts() {
        assertThat(CompactPartialPrompts.NO_TOOLS_PREAMBLE.length())
                .isLessThan(CompactPartialPrompts.PARTIAL_COMPACT_PROMPT.length());
        assertThat(CompactPartialPrompts.NO_TOOLS_PREAMBLE.length())
                .isLessThan(CompactPartialPrompts.PARTIAL_COMPACT_UP_TO_PROMPT.length());
    }
}
