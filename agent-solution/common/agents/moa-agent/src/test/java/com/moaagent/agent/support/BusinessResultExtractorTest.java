/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * BusinessResultExtractorTest
 *
 * @since 2026-10-06
 */
class BusinessResultExtractorTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " 2\n", "SINGLE", "plain analysis\n2", "2<think>analysis</think>",
            "</think>2", "<THINK>analysis</THINK>2", "<think mode=\"on\">analysis</think>2",
            "```\n<think>analysis</think>2\n```",
            "{\"decision\":\"SKIP\",\"reason\":\"literal <think>text</think>\"}"})
    void preservesUnwrappedContentWithoutGuessingAnAnswer(String content) {
        assertThat(BusinessResultExtractor.extract(content)).isEqualTo(content);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<think>analysis</think>2", " \n<think>analysis\n1,2</think> \n2",
            "<think></think>2", "<think>{\"decision\":\"PROCEED\"}</think>2"})
    void removesOnlyTheCompleteLeadingBlock(String content) {
        assertThat(BusinessResultExtractor.extract(content)).isEqualTo("2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<think>2</think>", "<think>SINGLE</think> \n", "<think></think>"})
    void doesNotUseThinkingAsAFinalAnswer(String content) {
        assertThat(BusinessResultExtractor.extract(content)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<think>secret-analysis", "<think>secret-analysis\n2",
            "<think><think>secret-analysis</think></think>2",
            "<think>secret-analysis</think><think>more</think>2",
            "<think>secret-analysis</think></think>2"})
    void rejectsMalformedBlocksWithoutExposingTheirContent(String content) {
        assertThatThrownBy(() -> BusinessResultExtractor.extract(content))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-analysis");
    }

    @Test
    void keepsBusinessPayloadAndLiteralTagsIntact() {
        String business = "{\"decision\":\"SKIP\",\"reason\":\"literal <think>text</think>\"}\n";
        assertThat(BusinessResultExtractor.extract("<think>analysis</think>" + business)).isEqualTo(business);
    }

    @Test
    void thinkingLengthDoesNotConsumeTheCallersBusinessContentLimit() {
        assertThat(BusinessResultExtractor.extract("<think>" + "x".repeat(20000) + "</think>SINGLE"))
                .isEqualTo("SINGLE");
    }
}
