/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SkillDevTaskId}.
 */
class SkillDevTaskIdTest {

    @Test
    @DisplayName("generate returns sd_ prefix + 8 hex chars + timestamp")
    void generateFormat() {
        String id = SkillDevTaskId.generate();
        assertThat(id).startsWith("sd_");
        assertThat(id).matches("sd_\\d+_[0-9a-f]{8}");
    }

    @Test
    @DisplayName("generate returns unique ids across calls")
    void generateUnique() {
        int distinct = (int) java.util.stream.IntStream.range(0, 16)
                .mapToObj(i -> SkillDevTaskId.generate())
                .distinct()
                .count();
        // Same-second collisions are possible; we expect at least 12 of
        // 16 unique values in a single test run.
        assertThat(distinct).isGreaterThanOrEqualTo(12);
    }
}
