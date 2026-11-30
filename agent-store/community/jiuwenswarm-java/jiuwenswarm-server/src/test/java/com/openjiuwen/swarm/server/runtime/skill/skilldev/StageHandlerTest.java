/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;

/**
 * Tests for the migrated {@link StageHandler} base + {@link
 * StageHandler.StageResult}.
 */
class StageHandlerTest {

    @Test
    @DisplayName("StageResult carries the next stage")
    void stageResultCarriesNextStage() {
        StageHandler.StageResult r = new StageHandler.StageResult(SkillDevStage.PLAN);
        assertThat(r.nextStage()).isEqualTo(SkillDevStage.PLAN);
    }

    @Test
    @DisplayName("StageResult equality + hashCode")
    void stageResultEquality() {
        StageHandler.StageResult a = new StageHandler.StageResult(SkillDevStage.PLAN);
        StageHandler.StageResult b = new StageHandler.StageResult(SkillDevStage.PLAN);
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    @DisplayName("Subclass execute returns CompletableFuture<StageResult>")
    void subclassExecuteReturnsStageResult() {
        StageHandler handler = new StageHandler() {
            @Override
            public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
                return CompletableFuture.completedFuture(
                        new StageResult(SkillDevStage.COMPLETED));
            }
        };
        StageHandler.StageResult r = handler.execute(null).join();
        assertThat(r.nextStage()).isEqualTo(SkillDevStage.COMPLETED);
    }
}
