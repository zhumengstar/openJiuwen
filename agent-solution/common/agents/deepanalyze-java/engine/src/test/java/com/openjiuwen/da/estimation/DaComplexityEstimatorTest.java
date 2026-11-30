/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.estimation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * DaComplexityEstimator 单测：三档估算、确定性可重复、配置覆盖、因子明细。
 *
 * @since 0.1.1
 */
class DaComplexityEstimatorTest {
    private final DaComplexityEstimator estimator = new DaComplexityEstimator(15, 30, 60);

    @Test
    void estimate_shortSimpleInput_returnsSimpleTier() {
        // Given / When
        ComplexityEstimate estimate = estimator.estimate("你好");
        // Then
        assertThat(estimate.tier()).isEqualTo(ComplexityEstimate.Tier.SIMPLE);
        assertThat(estimate.suggestedRounds()).isEqualTo(15);
        assertThat(estimate.factors()).containsKeys("lengthScore", "keywordScore", "sentenceScore",
                "agentTypePrior", "totalScore");
    }

    @Test
    void estimate_agentTypePrior_countsIntoTotalScore() {
        // Given：先验档位 2 的估算器（子 Agent 场景预留形态）
        DaComplexityEstimator withPrior = new DaComplexityEstimator(15, 30, 60, 2);
        // When：仅先验 2 分即达中等档
        ComplexityEstimate estimate = withPrior.estimate("短");
        // Then
        assertThat(estimate.tier()).isEqualTo(ComplexityEstimate.Tier.MEDIUM);
        assertThat(estimate.factors().get("agentTypePrior")).isEqualTo(2);
    }

    @Test
    void estimate_nullInput_returnsSimpleTier() {
        // Given / When
        ComplexityEstimate estimate = estimator.estimate(null);
        // Then
        assertThat(estimate.tier()).isEqualTo(ComplexityEstimate.Tier.SIMPLE);
    }

    @Test
    void estimate_mediumInput_returnsMediumTier() {
        // Given：两个因子各得 1 分（关键词命中 + 句数达标）
        String input = "请分析这份材料。重点是什么。结论有哪些。";
        // When
        ComplexityEstimate estimate = estimator.estimate(input);
        // Then
        assertThat(estimate.tier()).isEqualTo(ComplexityEstimate.Tier.MEDIUM);
        assertThat(estimate.suggestedRounds()).isEqualTo(30);
    }

    @Test
    void estimate_complexInput_returnsComplexTier() {
        // Given：长文本 + 多个复杂关键词 + 多句
        StringBuilder builder = new StringBuilder("请对以下材料做深度、全面的对比分析并输出评估报告：");
        for (int i = 0; i < 10; i++) {
            builder.append("第").append(i).append("段材料内容需要逐段梳理、汇总与分析。");
        }
        String input = builder.toString();
        // When
        ComplexityEstimate estimate = estimator.estimate(input);
        // Then
        assertThat(estimate.tier()).isEqualTo(ComplexityEstimate.Tier.COMPLEX);
        assertThat(estimate.suggestedRounds()).isEqualTo(60);
    }

    @Test
    void estimate_sameInputTwice_deterministic() {
        // Given
        String input = "请分析并对比两个方案的优劣，输出报告。";
        // When
        ComplexityEstimate first = estimator.estimate(input);
        ComplexityEstimate second = estimator.estimate(input);
        // Then：确定性可重复
        assertThat(first.tier()).isEqualTo(second.tier());
        assertThat(first.suggestedRounds()).isEqualTo(second.suggestedRounds());
        assertThat(first.factors()).isEqualTo(second.factors());
    }

    @Test
    void estimate_configOverride_usesCustomRounds() {
        // Given：配置覆盖三档轮次
        DaComplexityEstimator custom = new DaComplexityEstimator(5, 10, 20);
        // When / Then
        assertThat(custom.estimate("短").suggestedRounds()).isEqualTo(5);
        assertThat(custom.estimate("请分析这份材料。重点是什么。结论有哪些。").suggestedRounds()).isEqualTo(10);
    }
}
