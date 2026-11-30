/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevTaskMode;

/**
 * Tests for {@link SkillDevState}.
 */
class SkillDevStateTest {

    @Test
    @DisplayName("constructor sets defaults")
    void constructorDefaults() {
        SkillDevState s = new SkillDevState("t1");
        assertThat(s.taskId()).isEqualTo("t1");
        assertThat(s.stage()).isEqualTo(SkillDevStage.INIT);
        assertThat(s.mode()).isEqualTo(SkillDevTaskMode.CREATE);
        assertThat(s.iteration()).isEqualTo(0);
        assertThat(s.input()).isEmpty();
        assertThat(s.referenceTexts()).isEmpty();
        assertThat(s.feedbackHistory()).isEmpty();
        assertThat(s.zipPath()).isNull();
        assertThat(s.zipSize()).isEqualTo(0);
    }

    @Test
    @DisplayName("setters return self for fluent chaining")
    void settersAreFluent() {
        SkillDevState s = new SkillDevState("t1")
                .setStage(SkillDevStage.PLAN)
                .setMode(SkillDevTaskMode.MODIFY)
                .setIteration(2)
                .setInput(Map.of("k", "v"));
        assertThat(s.stage()).isEqualTo(SkillDevStage.PLAN);
        assertThat(s.mode()).isEqualTo(SkillDevTaskMode.MODIFY);
        assertThat(s.iteration()).isEqualTo(2);
        assertThat(s.input()).containsEntry("k", "v");
    }

    @Test
    @DisplayName("touch updates updatedAt")
    void touchUpdatesUpdatedAt() {
        SkillDevState s = new SkillDevState("t1");
        String before = s.updatedAt();
        s.touch();
        assertThat(s.updatedAt()).isNotEqualTo(before);
    }

    @Test
    @DisplayName("toCheckpointDict round-trips all 17 fields")
    void checkpointDictRoundTrip() {
        SkillDevState s = new SkillDevState("t1");
        s.setStage(SkillDevStage.PLAN);
        s.setMode(SkillDevTaskMode.MODIFY);
        s.setIteration(3);
        Map<String, Object> input = new HashMap<>();
        input.put("query", "test");
        s.setInput(input);
        s.setReferenceTexts(List.of("ref1", "ref2"));
        s.setExistingSkillMd("# existing");
        s.setPlan(Map.of("steps", List.of("a", "b")));
        s.setPlanConfirmedAt("2026-01-01 00:00:00");
        s.setEvals(Map.of("suite", "core"));
        s.setEvalResults(Map.of("rate", 0.5));
        List<Map<String, Object>> feedback = new ArrayList<>();
        feedback.add(Map.of("comment", "looks good"));
        s.setFeedbackHistory(feedback);
        s.setDescOptimizeResult(Map.of("best", "x"));
        s.setZipPath("/tmp/x.zip");
        s.setZipSize(123);
        s.setError("oops");
        s.setAttempt(4);
        s.nextEventSequence();
        s.nextEventSequence();
        s.setCancelled(true);

        Map<String, Object> ck = s.toCheckpointDict();
        SkillDevState restored = SkillDevState.fromCheckpointDict(ck);
        assertThat(restored.taskId()).isEqualTo("t1");
        assertThat(restored.stage()).isEqualTo(SkillDevStage.PLAN);
        assertThat(restored.mode()).isEqualTo(SkillDevTaskMode.MODIFY);
        assertThat(restored.iteration()).isEqualTo(3);
        assertThat(restored.input()).containsEntry("query", "test");
        assertThat(restored.referenceTexts()).containsExactly("ref1", "ref2");
        assertThat(restored.existingSkillMd()).isEqualTo("# existing");
        assertThat(restored.plan()).containsKey("steps");
        assertThat(restored.planConfirmedAt()).isEqualTo("2026-01-01 00:00:00");
        assertThat(restored.evals()).containsKey("suite");
        assertThat(restored.evalResults()).containsKey("rate");
        assertThat(restored.feedbackHistory()).hasSize(1);
        assertThat(restored.descOptimizeResult()).containsKey("best");
        assertThat(restored.zipPath()).isEqualTo("/tmp/x.zip");
        assertThat(restored.zipSize()).isEqualTo(123);
        assertThat(restored.error()).isEqualTo("oops");
        assertThat(restored.attempt()).isEqualTo(4);
        assertThat(restored.eventSequence()).isEqualTo(2);
        assertThat(restored.cancelled()).isTrue();
    }

    @Test
    @DisplayName("fromCheckpointDict with null returns null")
    void fromCheckpointDictNullSafe() {
        assertThat(SkillDevState.fromCheckpointDict(null)).isNull();
    }
}
