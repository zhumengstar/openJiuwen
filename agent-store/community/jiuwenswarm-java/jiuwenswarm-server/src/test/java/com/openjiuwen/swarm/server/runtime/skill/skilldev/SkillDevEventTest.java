/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;

/**
 * Tests for the migrated {@link SkillDevEvent} record.
 */
class SkillDevEventTest {

    @Test
    @DisplayName("three-arg constructor preserves all fields")
    void threeArgConstructor() {
        SkillDevEvent e = new SkillDevEvent(
                SkillDevEventType.CONFIRM_REQUEST,
                Map.of("k", "v"),
                "task-42");
        assertThat(e.eventType()).isEqualTo(SkillDevEventType.CONFIRM_REQUEST);
        assertThat(e.payload()).containsEntry("k", "v");
        assertThat(e.taskId()).isEqualTo("task-42");
    }

    @Test
    @DisplayName("two-arg constructor defaults taskId to empty")
    void twoArgConstructor() {
        SkillDevEvent e = new SkillDevEvent(
                SkillDevEventType.PROGRESS,
                Map.of("k", "v"));
        assertThat(e.eventType()).isEqualTo(SkillDevEventType.PROGRESS);
        assertThat(e.taskId()).isEmpty();
    }

    @Test
    @DisplayName("record equality + hashCode")
    void recordEquality() {
        SkillDevEvent a = new SkillDevEvent(
                SkillDevEventType.PROGRESS, Map.of("k", "v"), "t");
        SkillDevEvent b = new SkillDevEvent(
                SkillDevEventType.PROGRESS, Map.of("k", "v"), "t");
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }
}
