/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.agent_adapter.EvolutionHelpers.EvolutionProgressStatus;
import com.openjiuwen.swarm.server.runtime.agent_adapter.EvolutionHelpers.EvolutionPushContext;
import com.openjiuwen.swarm.server.runtime.agent_adapter.EvolutionHelpers.EvolutionSlashResult;
import com.openjiuwen.swarm.server.runtime.agent_adapter.EvolutionHelpers.EvolutionStatusUpdate;

/**
 * Compatibility tests for {@link EvolutionHelpers}, mirroring the
 * constant + slash-command + event-payload helpers in Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/evolution_helpers.py}.
 */
class EvolutionHelpersTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void evolutionFilenameMatchesPython() {
            assertThat(EvolutionHelpers.EVOLUTION_FILENAME).isEqualTo("evolutions.json");
        }

        @Test
        void noopStagesCoverAllThree() {
            assertThat(EvolutionHelpers.TEAM_EVOLUTION_NOOP_STAGES)
                    .containsExactlyInAnyOrder(
                            EvolutionHelpers.TEAM_EVOLUTION_NOOP_STAGE,
                            EvolutionHelpers.TEAM_EVOLUTION_NOOP_NO_SKILL_STAGE,
                            EvolutionHelpers.TEAM_EVOLUTION_NOOP_NO_SIGNAL_STAGE,
                            EvolutionHelpers.TEAM_EVOLUTION_NOOP_NO_RECORDS_STAGE);
        }

        @Test
        void noopMarkersContainExpectedPhrases() {
            assertThat(EvolutionHelpers.TEAM_EVOLUTION_NOOP_MARKERS)
                    .contains("no existing skill found");
            assertThat(EvolutionHelpers.TEAM_EVOLUTION_NO_SIGNAL_MARKERS)
                    .contains("no actionable evolution signals detected");
        }

        @Test
        void timeoutsAddUp() {
            assertThat(EvolutionHelpers.resolveEvolutionEventTimeoutSec())
                    .isEqualTo(EvolutionHelpers.TEAM_EVOLUTION_EVENT_TIMEOUT_SEC
                            + EvolutionHelpers.TEAM_EVOLUTION_EVENT_TIMEOUT_GRACE_SEC);
        }
    }

    @Nested
    @DisplayName("data records")
    class Records {

        @Test
        void pushContextCarriesAllFields() {
            EvolutionPushContext ctx = new EvolutionPushContext("collecting", "running", "reviewer", "");
            assertThat(ctx.stage()).isEqualTo("collecting");
            assertThat(ctx.message()).isEqualTo("running");
            assertThat(ctx.skillName()).isEqualTo("reviewer");
        }

        @Test
        void statusUpdateCoercesNullsToEmpty() {
            EvolutionStatusUpdate u = new EvolutionStatusUpdate(null, null, null);
            assertThat(u.stage()).isEmpty();
            assertThat(u.message()).isEmpty();
            assertThat(u.detail()).isEmpty();
        }

        @Test
        void progressStatusCoercesNaNRatio() {
            EvolutionProgressStatus p = new EvolutionProgressStatus(
                    "reviewer", "collecting", "msg", "det",
                    0.0, 0.0, Double.NaN);
            assertThat(p.ratio()).isEqualTo(0.0);
        }
    }

    @Nested
    @DisplayName("slash-command helpers")
    class SlashCommands {

        @Test
        void nullQueryProducesDefaultEvolutionCommand() {
            EvolutionSlashResult r = EvolutionHelpers.evolutionSlashResult(null);
            assertThat(r.commandName()).isEqualTo("evolve");
            assertThat(r.rawQuery()).isEmpty();
        }

        @Test
        void recognizedCommandNameIsReturned() {
            assertThat(EvolutionHelpers.evolutionSlashCommandName("/evolve_simplify foo"))
                    .isEqualTo("evolve_simplify");
        }

        @Test
        void unrecognizedSlashFallsBackToEvolve() {
            assertThat(EvolutionHelpers.evolutionSlashCommandName("/unknown_command"))
                    .isEqualTo("evolve");
        }

        @Test
        void displayLevelErrorOnErrorType() {
            assertThat(EvolutionHelpers.evolutionSlashDisplayLevel("error", "anything"))
                    .isEqualTo("error");
        }

        @Test
        void displayLevelWarningOnRegularWarningPhrase() {
            assertThat(EvolutionHelpers.evolutionSlashDisplayLevel(
                    "info", "结果: 未生成可保存经验")).isEqualTo("warning");
        }

        @Test
        void displayLevelInfoOtherwise() {
            assertThat(EvolutionHelpers.evolutionSlashDisplayLevel("info", "all good"))
                    .isEqualTo("info");
        }

        @Test
        void displayLevelHandlesNullContent() {
            assertThat(EvolutionHelpers.evolutionSlashDisplayLevel("info", null))
                    .isEqualTo("info");
        }

        @Test
        void customWarningPhrasesOverrideDefaults() {
            assertThat(EvolutionHelpers.evolutionSlashDisplayLevel(
                    "info", "contains specialphrase", List.of("specialphrase")))
                    .isEqualTo("warning");
        }
    }

    @Nested
    @DisplayName("event payload helpers")
    class EventHelpers {

        @Test
        void nullEventReturnsEmptyPayload() {
            assertThat(EvolutionHelpers.eventPayloadDict(null)).isEmpty();
        }

        @Test
        void mapEventReturnedAsLinkedHashMap() {
            Map<String, Object> m = Map.of("a", 1, "b", 2);
            Map<String, Object> r = EvolutionHelpers.eventPayloadDict(m);
            assertThat(r).containsEntry("a", 1).containsEntry("b", 2);
        }

        @Test
        void eventTypeReadsNameFromEnum() {
            assertThat(EvolutionHelpers.eventType(Thread.State.RUNNABLE)).isEqualTo("RUNNABLE");
        }

        @Test
        void evolutionMetaFromPayloadPullsEmbeddedDict() {
            Map<String, Object> payload = Map.of("evolution_meta",
                    Map.of("stage", "collecting", "skill_name", "reviewer"));
            Map<String, Object> meta = EvolutionHelpers.evolutionMetaFromPayload(payload);
            assertThat(meta).containsEntry("stage", "collecting");
        }

        @Test
        void evolutionMetaFromParamsDelegatesToPayload() {
            Map<String, Object> params = Map.of("evolution_meta", Map.of("stage", "x"));
            assertThat(EvolutionHelpers.evolutionMetaFromParams(params))
                    .containsEntry("stage", "x");
        }

        @Test
        void evolutionMetaFromParamsOnNonMapReturnsEmpty() {
            assertThat(EvolutionHelpers.evolutionMetaFromParams("not a map")).isEmpty();
        }
    }

    @Nested
    @DisplayName("answer helpers")
    class AnswerHelpers {

        @Test
        void answerSelectsOptionFalseOnNull() {
            assertThat(EvolutionHelpers.answerSelectsOption(null, List.of("approve"))).isFalse();
        }

        @Test
        void answerSelectsOptionFalseOnEmptyLabels() {
            assertThat(EvolutionHelpers.answerSelectsOption("approve", List.of())).isFalse();
        }

        @Test
        void answerSelectsOptionTrueOnLabelMatch() {
            assertThat(EvolutionHelpers.answerSelectsOption("I approve", List.of("approve", "reject")))
                    .isTrue();
        }

        @Test
        void answersSelectOptionShortCircuits() {
            List<Map<String, Object>> answers = List.of(
                    Map.of("value", Map.of("action", "none")),
                    Map.of("value", Map.of("action", "approve")));
            assertThat(EvolutionHelpers.answersSelectOption(answers, List.of("approve"))).isTrue();
        }

        @Test
        void approvedRecordIdsFromAnswersEmptyListOnNull() {
            assertThat(EvolutionHelpers.approvedRecordIdsFromAnswers(null,
                    List.of("approve"), List.of("reject"))).isEmpty();
        }

        @Test
        void recordIdsFromPendingApprovalReturnsEmpty() {
            // Stub: the underlying read path is blocked.
            assertThat(EvolutionHelpers.recordIdsFromPendingApproval(null, null)).isEmpty();
        }
    }

    @Nested
    @DisplayName("predicates")
    class Predicates {

        @Test
        void approvalEventRecognized() {
            assertThat(EvolutionHelpers.isEvolutionApprovalEvent("EVOLUTION_APPROVAL_REQUEST"))
                    .isTrue();
        }

        @Test
        void nonApprovalEventRejected() {
            assertThat(EvolutionHelpers.isEvolutionApprovalEvent("EVOLUTION_OUTCOME")).isFalse();
        }

        @Test
        void rejectionEventKind() {
            assertThat(EvolutionHelpers.evolutionEventKind("EVOLUTION_REJECTION_NOTICE"))
                    .isEqualTo("rejection");
        }

        @Test
        void approvalEventKind() {
            assertThat(EvolutionHelpers.evolutionEventKind("EVOLUTION_APPROVAL_REQUEST"))
                    .isEqualTo("approval");
        }

        @Test
        void outcomeEventKind() {
            assertThat(EvolutionHelpers.evolutionEventKind("EVOLUTION_OUTCOME_NOTICE"))
                    .isEqualTo("outcome");
        }

        @Test
        void unknownEventKind() {
            assertThat(EvolutionHelpers.evolutionEventKind("OTHER_EVENT")).isEqualTo("other");
        }

        @Test
        void outcomeEventPredicate() {
            assertThat(EvolutionHelpers.isEvolutionOutcomeEvent("EVOLUTION_OUTCOME_NOTICE"))
                    .isTrue();
            assertThat(EvolutionHelpers.isEvolutionOutcomeEvent("EVOLUTION_APPROVAL_REQUEST"))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("status response builder")
    class StatusResponse {

        @Test
        void basicStatusCarriesStageMessageAndDetail() {
            Map<String, Object> r = EvolutionHelpers.evolutionStatusResponse(
                    new EvolutionStatusUpdate("collecting", "running", ""));
            assertThat(r).containsEntry("stage", "collecting");
            assertThat(r).containsEntry("message", "running");
            assertThat(r).containsEntry("detail", "");
        }

        @Test
        void hiddenStageAddsHiddenFlag() {
            Map<String, Object> r = EvolutionHelpers.evolutionStatusResponse(
                    new EvolutionStatusUpdate(EvolutionHelpers.TEAM_EVOLUTION_HIDDEN_STAGE,
                            "m", "d"));
            assertThat(r).containsEntry("hidden", true);
        }

        @Test
        void nonHiddenStageOmitsHiddenFlag() {
            Map<String, Object> r = EvolutionHelpers.evolutionStatusResponse(
                    new EvolutionStatusUpdate("collecting", "m", "d"));
            assertThat(r).doesNotContainKey("hidden");
        }
    }
}
