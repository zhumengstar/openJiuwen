/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

/**
 * Tests for the migrated enums in {@link SkillDevEnums}.
 */
class SkillDevEnumsTest {

    @Nested
    @DisplayName("SkillDevStage")
    class StageEnum {

        @Test
        void allFourteenStagesPresent() {
            assertThat(SkillDevStage.values()).hasSize(15);
        }

        @Test
        void stageNameIsLowercase() {
            assertThat(SkillDevStage.PLAN.stageName()).isEqualTo("plan");
            assertThat(SkillDevStage.PLAN_CONFIRM.stageName()).isEqualTo("plan_confirm");
        }

        @Test
        void suspensionPointsAreExactlyThree() {
            assertThat(SkillDevEnums.SUSPENSION_POINTS).hasSize(3);
        }

        @Test
        void isSuspensionPredicateMatchesSet() {
            for (SkillDevStage s : SkillDevStage.values()) {
                assertThat(s.isSuspension())
                        .as("stage %s suspension predicate", s)
                        .isEqualTo(SkillDevEnums.SUSPENSION_POINTS.contains(s));
            }
        }
    }

    @Nested
    @DisplayName("SkillDevTaskMode")
    class TaskModeEnum {

        @Test
        void bothModesPresent() {
            assertThat(SkillDevTaskMode.values())
                    .containsExactly(SkillDevTaskMode.CREATE,
                            SkillDevTaskMode.CREATE_WITH_RESOURCES,
                            SkillDevTaskMode.MODIFY,
                            SkillDevTaskMode.IMPROVE);
        }

        @Test
        void modeNameIsLowercase() {
            assertThat(SkillDevTaskMode.CREATE.modeName()).isEqualTo("create");
            assertThat(SkillDevTaskMode.IMPROVE.modeName()).isEqualTo("improve");
        }
    }

    @Nested
    @DisplayName("SkillDevEventType")
    class EventTypeEnum {

        @Test
        void allElevenTypesPresent() {
            assertThat(SkillDevEventType.values()).hasSize(11);
        }

        @Test
        void typeNameIsLowercase() {
            assertThat(SkillDevEventType.CONFIRM_REQUEST.typeName())
                    .isEqualTo("confirm_request");
        }
    }

    @Nested
    @DisplayName("MAIN_FLOW doc order")
    class MainFlow {

        @Test
        void mainFlowIsTenStages() {
            assertThat(SkillDevEnums.MAIN_FLOW).hasSize(10);
        }

        @Test
        void mainFlowStartsWithInitAndEndsWithImprove() {
            assertThat(SkillDevEnums.MAIN_FLOW.get(0)).isEqualTo(SkillDevStage.INIT);
            assertThat(SkillDevEnums.MAIN_FLOW.get(SkillDevEnums.MAIN_FLOW.size() - 1))
                    .isEqualTo(SkillDevStage.IMPROVE);
        }
    }
}
