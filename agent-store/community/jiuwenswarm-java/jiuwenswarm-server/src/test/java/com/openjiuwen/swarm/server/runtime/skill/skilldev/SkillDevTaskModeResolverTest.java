/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

/**
 * Tests for {@link SkillDevTaskModeResolver}.
 */
class SkillDevTaskModeResolverTest {

    @Test
    @DisplayName("null params defaults to CREATE")
    void nullDefaultsToCreate() {
        assertThat(SkillDevTaskModeResolver.determineTaskMode(null))
                .isEqualTo(SkillDevTaskMode.CREATE);
    }

    @Test
    @DisplayName("empty params defaults to CREATE")
    void emptyDefaultsToCreate() {
        assertThat(SkillDevTaskModeResolver.determineTaskMode(Map.of()))
                .isEqualTo(SkillDevTaskMode.CREATE);
    }

    @Test
    @DisplayName("existing_skill present -> MODIFY")
    void existingSkillWinsOverResources() {
        Map<String, Object> p = new HashMap<>();
        p.put("existing_skill", "reviewer");
        p.put("resources", "abc");
        assertThat(SkillDevTaskModeResolver.determineTaskMode(p))
                .isEqualTo(SkillDevTaskMode.MODIFY);
    }

    @Test
    @DisplayName("resources present -> CREATE_WITH_RESOURCES")
    void resourcesGivesCreateWithResources() {
        Map<String, Object> p = new HashMap<>();
        p.put("resources", "abc");
        assertThat(SkillDevTaskModeResolver.determineTaskMode(p))
                .isEqualTo(SkillDevTaskMode.CREATE_WITH_RESOURCES);
    }

    @Test
    @DisplayName("resources with empty list still triggers CREATE_WITH_RESOURCES")
    void emptyListStillCounts() {
        assertThat(SkillDevTaskModeResolver.determineTaskMode(Map.of("resources", List.of())))
                .isEqualTo(SkillDevTaskMode.CREATE_WITH_RESOURCES);
    }

    @Test
    @DisplayName("neither key present defaults to CREATE")
    void noKeysDefaultsToCreate() {
        Map<String, Object> p = new HashMap<>();
        p.put("unrelated", "x");
        assertThat(SkillDevTaskModeResolver.determineTaskMode(p))
                .isEqualTo(SkillDevTaskMode.CREATE);
    }
}
