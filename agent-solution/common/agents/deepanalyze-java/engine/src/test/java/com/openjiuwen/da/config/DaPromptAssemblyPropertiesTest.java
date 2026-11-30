/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.DaAssetException;

import org.junit.jupiter.api.Test;

/**
 * 反幻觉档位解析单测：auto 角色映射、显式覆盖、none、非法值（特性 §3.4）。
 *
 * @since 0.1.1
 */
class DaPromptAssemblyPropertiesTest {
    @Test
    void resolveTier_auto_mapsByRole() {
        // Given
        DaPromptAssemblyProperties.SystemPrompt config = new DaPromptAssemblyProperties.SystemPrompt();
        // When / Then：通用→基础、分析/研究→标准、核验/审计→严格；未知角色回落基础
        assertThat(config.resolveAntiHallucinationClause("general")).isEqualTo("anti-hallucination-basic");
        assertThat(config.resolveAntiHallucinationClause("analysis")).isEqualTo("anti-hallucination-standard");
        assertThat(config.resolveAntiHallucinationClause("research")).isEqualTo("anti-hallucination-standard");
        assertThat(config.resolveAntiHallucinationClause("audit")).isEqualTo("anti-hallucination-strict");
        assertThat(config.resolveAntiHallucinationClause("unknown-role")).isEqualTo("anti-hallucination-basic");
    }

    @Test
    void resolveTier_explicitOverride_ignoresMapping() {
        // Given
        DaPromptAssemblyProperties.SystemPrompt config = new DaPromptAssemblyProperties.SystemPrompt();
        config.setAntiHallucinationTier("strict");
        // When / Then：显式覆盖优先于角色映射
        assertThat(config.resolveAntiHallucinationClause("general")).isEqualTo("anti-hallucination-strict");
    }

    @Test
    void resolveTier_none_returnsEmpty() {
        // Given
        DaPromptAssemblyProperties.SystemPrompt config = new DaPromptAssemblyProperties.SystemPrompt();
        config.setAntiHallucinationTier("none");
        // When / Then
        assertThat(config.resolveAntiHallucinationClause("general")).isEmpty();
    }

    @Test
    void resolveTier_invalidValue_throwsDaAssetException() {
        // Given
        DaPromptAssemblyProperties.SystemPrompt config = new DaPromptAssemblyProperties.SystemPrompt();
        config.setAntiHallucinationTier("extreme");
        // When / Then
        assertThatThrownBy(() -> config.resolveAntiHallucinationClause("general"))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("anti-hallucination-tier invalid");
    }
}
