/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

/**
 * 验证 LogFields 的行为及回归场景。
 *
 * @since 0.1.0
 */
class LogFieldsTest {
    @Test
    void boundsAndSanitizesExternallySuppliedMetadata() {
        assertThat(LogFields.text("id\r\n\t\u2028\u2029")).isEqualTo("id_____");
        assertThat(LogFields.text("x".repeat(200))).hasSize(163).endsWith("...");
        assertThat(LogFields.text(null)).isEqualTo("-");
        assertThat(LogFields.session(null)).isEqualTo("-");
    }

    @Test
    void candidateSummaryOmitsDescriptionsExamplesAndResourceUrls() {
        CandidateCard card = new CandidateCard("cap.test", "private-name", "private-description",
                List.of("private-user-example"), List.of("private-keyword"), "adapter", "intent",
                CandidateCard.Risk.HIGH, new CandidateCard.Resource("https://host/?token=private-token", "a"
                        .repeat(64)));
        assertThat(LogFields.candidate(card)).contains("id=cap.test", "adapter=adapter", "intent=intent", "risk=HIGH")
                .doesNotContain("private", "https://");
        assertThat(LogFields.candidates(Collections.nCopies(30, card))).hasSize(10);
    }
}
