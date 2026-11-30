/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * AskUserArgsNormalizingRail: legacy single-question arguments become {@code questions[]}.
 */
class AskUserArgsNormalizingRailTest {
    @Test
    void legacyQuestionArgsNormalizedToQuestionsArray() {
        String legacy = "{\"question\":\"Scope?\",\"options\":[\"All\",\"Register only\"]}";

        String normalized = AskUserArgsNormalizingRail.normalizeLegacyArgs(legacy).orElseThrow();

        assertThat(normalized).isEqualTo("{\"questions\":[{\"question\":\"Scope?\","
                + "\"options\":[{\"label\":\"All\"},{\"label\":\"Register only\"}]}]}");
        assertThat(AskUserArgsNormalizingRail.normalizeLegacyArgs(normalized)).as("already questions[]").isEmpty();
        assertThat(AskUserArgsNormalizingRail.normalizeLegacyArgs("not json")).isEmpty();
    }
}
