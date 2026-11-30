/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.budget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.singleagent.runbudget.RunBudgetConfig;
import com.openjiuwen.da.config.DaProperties;

import org.junit.jupiter.api.Test;

import java.util.Optional;

/**
 * 弹性预算接线器测试：仲裁（显式 max-iterations 恒优先）、配置面搬运
 * （0=未声明回落 core 推导）、兜底包络推导（硬上限+1）、非法值 fail-fast。
 *
 * @since 0.1.4
 */
class DaRunBudgetWirerTest {
    @Test
    void resolve_elasticDisabled_empty() {
        // Given
        DaProperties properties = new DaProperties();
        // When / Then
        assertThat(DaRunBudgetWirer.resolve(properties, false)).isEmpty();
    }

    @Test
    void resolve_explicitMaxIterations_arbitrationWins() {
        // Given：弹性开启但 max-iterations 被显式设置——显式恒优先
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        // When / Then
        assertThat(DaRunBudgetWirer.resolve(properties, true)).isEmpty();
    }

    @Test
    void resolve_elasticEnabled_defaultsFromConfigTree() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        // When
        Optional<RunBudgetConfig> config = DaRunBudgetWirer.resolve(properties, false);
        // Then：保底取配置树默认 30，未声明项保持 null 交 core 推导
        assertThat(config).isPresent();
        assertThat(config.orElseThrow().isTurnEnabled()).isTrue();
        assertThat(config.orElseThrow().getDefaultGuaranteedRounds()).isEqualTo(30);
        assertThat(config.orElseThrow().getSuggestedRounds()).isNull();
        assertThat(config.orElseThrow().getHardLimit()).isNull();
        assertThat(config.orElseThrow().getFirstCheckpoint()).isNull();
    }

    @Test
    void resolve_declaredValues_flowIntoConfig() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        properties.getTurnBudget().setSuggestedRounds(45);
        properties.getTurnBudget().setHardLimit(120);
        properties.getTurnBudget().setFirstCheckpoint(50);
        // When
        RunBudgetConfig config = DaRunBudgetWirer.resolve(properties, false).orElseThrow();
        // Then
        assertThat(config.getSuggestedRounds()).isEqualTo(45);
        assertThat(config.getHardLimit()).isEqualTo(120);
        assertThat(config.getFirstCheckpoint()).isEqualTo(50);
    }

    @Test
    void fallbackMaxIterations_explicitHardLimit_limitPlusOne() {
        // Given
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        properties.getTurnBudget().setHardLimit(120);
        // When / Then：硬上限+1，预留一轮产出最终回答
        assertThat(DaRunBudgetWirer.fallbackMaxIterations(
                DaRunBudgetWirer.resolve(properties, false).orElseThrow())).isEqualTo(121);
    }

    @Test
    void fallbackMaxIterations_noHardLimit_derivedEnvelope() {
        // Given：保底 30，硬上限推导 max(30x2, 200)=200
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        // When / Then
        assertThat(DaRunBudgetWirer.fallbackMaxIterations(
                DaRunBudgetWirer.resolve(properties, false).orElseThrow())).isEqualTo(201);
    }

    @Test
    void resolve_suggestedOverHardLimitFloor_derivesFromSuggested() {
        // Given：建议轮数 150，硬上限推导 max(150x2, 200)=300
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        properties.getTurnBudget().setSuggestedRounds(150);
        // When / Then
        assertThat(DaRunBudgetWirer.fallbackMaxIterations(
                DaRunBudgetWirer.resolve(properties, false).orElseThrow())).isEqualTo(301);
    }

    @Test
    void resolve_coreValidationFailure_wrapsIllegalState() {
        // Given：建议 45 轮但硬上限 30——core 配置校验拒绝（硬上限不得低于保底）
        DaProperties properties = new DaProperties();
        properties.getTurnBudget().setElasticEnabled(true);
        properties.getTurnBudget().setSuggestedRounds(45);
        properties.getTurnBudget().setHardLimit(30);
        // When / Then：包装为带配置树指引的 IllegalStateException
        assertThatThrownBy(() -> DaRunBudgetWirer.resolve(properties, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("deepanalyze.turn-budget");
    }

    @Test
    void turnBudgetSetter_invalidValues_failFast() {
        // Given / When / Then
        DaProperties properties = new DaProperties();
        assertThatThrownBy(() -> properties.getTurnBudget().setSuggestedRounds(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.getTurnBudget().setDefaultGuaranteedRounds(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.getTurnBudget().setHardLimit(-5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.getTurnBudget().setFirstCheckpoint(-2))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
