/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * DaCompressionPromptRail 单测：构造约束、优先级与非 DeepAgent 输入的空转。
 *
 * @since 0.1.1
 */
class DaCompressionPromptRailTest {
    @Test
    void constructor_blankPrompt_throwsIllegalArgumentException() {
        // Given / When / Then
        assertThatThrownBy(() -> new DaCompressionPromptRail("  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank");
    }

    @Test
    void priority_invoked_matchesNativeContextProcessorRail() {
        // Given
        DaCompressionPromptRail rail = new DaCompressionPromptRail("assembled prompt");
        // When / Then：与 core 原生 ContextProcessorRail 同优先级（85）
        assertThat(rail.priority()).isEqualTo(85);
    }

    @Test
    void init_nonDeepAgent_noOp() {
        // Given
        DaCompressionPromptRail rail = new DaCompressionPromptRail("assembled prompt");
        // When
        rail.init(new Object());
        // Then
        assertThat(rail.installedProcessors()).isEmpty();
    }

    @Test
    void getCustomCompressionPrompt_invoked_returnsAssembledPrompt() {
        // Given
        DaCompressionPromptRail rail = new DaCompressionPromptRail("assembled prompt");
        // When / Then
        assertThat(rail.getCustomCompressionPrompt()).isEqualTo("assembled prompt");
    }
}
