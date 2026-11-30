/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.DescOptimizeStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.EvaluateStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.GenerateStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.ImproveStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.InitStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.PackageStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.PlanStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.TestDesignStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.TestRunStageHandler;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.stages.ValidateStageHandler;

/**
 * Tests for {@link SkillDevStageTable}.
 *
 * <p>Mirrors the 10-entry {@code STAGE_HANDLERS} dict in Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/pipeline.py}.
 * The suspension-point stages ({@code PLAN_CONFIRM}, {@code REVIEW},
 * {@code DESC_OPTIMIZE_CONFIRM}) and the terminal
 * {@code COMPLETED}/{@code ERROR} are intentionally NOT in the table;
 * they are handled by the pipeline runner / {@code SUSPENSION_POINTS}
 * set, not by a stage handler class.</p>
 */
class SkillDevStageTableTest {

    /** The exact set of stages Python's STAGE_HANDLERS dict registers. */
    private static final SkillDevStage[] HANDLED_STAGES = new SkillDevStage[]{
            SkillDevStage.INIT,
            SkillDevStage.PLAN,
            SkillDevStage.GENERATE,
            SkillDevStage.VALIDATE,
            SkillDevStage.TEST_DESIGN,
            SkillDevStage.TEST_RUN,
            SkillDevStage.EVALUATE,
            SkillDevStage.IMPROVE,
            SkillDevStage.PACKAGE,
            SkillDevStage.DESC_OPTIMIZE,
    };

    @Test
    @DisplayName("table size matches Python's 10-entry STAGE_HANDLERS dict")
    void tableSizeMatchesPython() {
        assertThat(SkillDevStageTable.STAGE_HANDLERS).hasSize(HANDLED_STAGES.length);
    }

    @Test
    @DisplayName("table keys are exactly the 10 stages Python's STAGE_HANDLERS dict registers")
    void tableKeysMatchPython() {
        assertThat(SkillDevStageTable.STAGE_HANDLERS.keySet())
                .containsExactlyInAnyOrder(HANDLED_STAGES);
    }

    @Test
    @DisplayName("table does not register suspension-point stages (PLAN_CONFIRM, REVIEW, DESC_OPTIMIZE_CONFIRM)")
    void tableOmitsSuspensionPoints() {
        assertThat(SkillDevStageTable.STAGE_HANDLERS)
                .doesNotContainKey(SkillDevStage.PLAN_CONFIRM)
                .doesNotContainKey(SkillDevStage.REVIEW)
                .doesNotContainKey(SkillDevStage.DESC_OPTIMIZE_CONFIRM);
    }

    @Test
    @DisplayName("table does not register terminal stages (COMPLETED, ERROR)")
    void tableOmitsTerminalStages() {
        assertThat(SkillDevStageTable.STAGE_HANDLERS)
                .doesNotContainKey(SkillDevStage.COMPLETED)
                .doesNotContainKey(SkillDevStage.ERROR);
    }

    @Test
    @DisplayName("each entry maps to the correct handler class")
    void eachEntryMapsToCorrectHandler() {
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.INIT))
                .isEqualTo(InitStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.PLAN))
                .isEqualTo(PlanStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.GENERATE))
                .isEqualTo(GenerateStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.VALIDATE))
                .isEqualTo(ValidateStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.TEST_DESIGN))
                .isEqualTo(TestDesignStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.TEST_RUN))
                .isEqualTo(TestRunStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.EVALUATE))
                .isEqualTo(EvaluateStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.IMPROVE))
                .isEqualTo(ImproveStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.PACKAGE))
                .isEqualTo(PackageStageHandler.class);
        assertThat(SkillDevStageTable.STAGE_HANDLERS.get(SkillDevStage.DESC_OPTIMIZE))
                .isEqualTo(DescOptimizeStageHandler.class);
    }

    @Test
    @DisplayName("table is unmodifiable")
    void tableIsUnmodifiable() {
        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class,
                () -> SkillDevStageTable.STAGE_HANDLERS.put(
                        SkillDevStage.INIT, InitStageHandler.class));
    }
}
