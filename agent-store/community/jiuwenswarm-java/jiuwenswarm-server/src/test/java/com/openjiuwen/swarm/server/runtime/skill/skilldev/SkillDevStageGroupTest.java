/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

/**
 * Tests for {@link SkillDevStageGroup}.
 */
class SkillDevStageGroupTest {

    @Test
    @DisplayName("STAGE_GROUPS has 6 canonical entries")
    void sixGroupsPresent() {
        assertThat(SkillDevStageGroup.STAGE_GROUPS).hasSize(6);
    }

    @Test
    @DisplayName("STAGE_GROUPS first entry is plan / INIT+PLAN+PLAN_CONFIRM")
    void firstGroupIsPlan() {
        SkillDevStageGroup.StageGroup plan = SkillDevStageGroup.STAGE_GROUPS.get(0);
        assertThat(plan.id()).isEqualTo("plan");
        assertThat(plan.label()).isEqualTo("需求分析与规划");
        assertThat(plan.stages())
                .containsExactlyInAnyOrder(SkillDevStage.INIT,
                        SkillDevStage.PLAN,
                        SkillDevStage.PLAN_CONFIRM);
    }

    @Test
    @DisplayName("computeTodos(COMPLETED) marks all groups as completed")
    void completedTodos() {
        var todos = SkillDevStageGroup.computeTodos(
                SkillDevStage.COMPLETED, null);
        assertThat(todos).hasSize(6);
        assertThat(todos).allMatch(t -> "completed".equals(t.status()));
    }

    @Test
    @DisplayName("computeTodos(ERROR) marks all groups as cancelled")
    void errorTodos() {
        var todos = SkillDevStageGroup.computeTodos(
                SkillDevStage.ERROR, null);
        assertThat(todos).hasSize(6);
        assertThat(todos).allMatch(t -> "cancelled".equals(t.status()));
    }

    @Test
    @DisplayName("computeTodos(PLAN) marks plan as in_progress, others pending")
    void planTodos() {
        var todos = SkillDevStageGroup.computeTodos(
                SkillDevStage.PLAN, null);
        assertThat(todos).hasSize(6);
        assertThat(todos.get(0).status()).isEqualTo("in_progress");
        assertThat(todos.get(0).id()).isEqualTo("plan");
        for (int i = 1; i < todos.size(); i++) {
            assertThat(todos.get(i).status()).isEqualTo("pending");
        }
    }

    @Test
    @DisplayName("computeTodos(REVIEW) marks test group as in_progress")
    void reviewTodos() {
        var todos = SkillDevStageGroup.computeTodos(
                SkillDevStage.REVIEW, null);
        assertThat(todos.get(2).id()).isEqualTo("test");
        assertThat(todos.get(2).status()).isEqualTo("in_progress");
    }

    @Test
    @DisplayName("computeTodos with null mode returns all groups")
    void nullModeReturnsAllGroups() {
        var todos = SkillDevStageGroup.computeTodos(
                SkillDevStage.PLAN, null);
        assertThat(todos).hasSize(6);
    }
}
