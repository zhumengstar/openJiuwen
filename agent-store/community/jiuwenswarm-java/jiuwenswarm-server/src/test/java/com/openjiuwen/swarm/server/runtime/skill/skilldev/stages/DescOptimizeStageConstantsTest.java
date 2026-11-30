/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link DescOptimizeStageConstants}.
 */
class DescOptimizeStageConstantsTest {

    @Test
    @DisplayName("MAX_ITERATIONS matches Python constant (5)")
    void maxIterations() {
        assertThat(DescOptimizeStageConstants.MAX_ITERATIONS).isEqualTo(5);
    }

    @Test
    @DisplayName("HOLDOUT_RATIO matches Python constant (0.4)")
    void holdoutRatio() {
        assertThat(DescOptimizeStageConstants.HOLDOUT_RATIO).isEqualTo(0.4);
    }

    @Test
    @DisplayName("HOLDOUT_RATIO is in valid (0, 1) range")
    void holdoutRatioInRange() {
        assertThat(DescOptimizeStageConstants.HOLDOUT_RATIO).isBetween(0.0, 1.0);
    }
}
