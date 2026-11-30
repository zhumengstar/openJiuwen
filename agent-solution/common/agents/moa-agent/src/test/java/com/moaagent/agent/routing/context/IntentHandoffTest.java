/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.HandoffSpec.Mode;
import com.moaagent.agent.discovery.HandoffSpec;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSession;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * IntentHandoffTest
 *
 * @since 2026-10-06
 */
class IntentHandoffTest {
    private final CandidateCard workflow = card("cap.capacity", "容量查询", CandidateCard.Kind.WORKFLOW);
    private final CandidateCard skill = card("cap.combo", "组合办理", CandidateCard.Kind.SKILL);
    private final CandidatePack pack = new CandidatePack(List.of(workflow, skill));

    @Test
    void switchOnSameTextDoesNotReuseOriginalTargetOrCandidateScope() {
        var handoff = new IntentHandoff(Mode.TARGET, "好的", workflow.intent(), List.of(), Map.of());
        var current = session(handoff);
        IntentRecognition recall = mock(IntentRecognition.class);
        when(recall.recognize(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(current)))
                .thenReturn(List.of(skill));
        try (var router = router(recall)) {
            assertThat(router.route("好的", workflow.intent(), current).candidates()).containsExactly(workflow);
            assertThat(router.routeSwitch("好的", skill.intent(), current).candidates()).containsExactly(skill);
        }
    }

    @Test
    void definiteTargetRoutesWithoutRecallOrRewrite() {
        IntentRecognition recall = mock(IntentRecognition.class);
        for (CandidateCard target : pack.cards()) {
            var handoff = new IntentHandoff(Mode.TARGET, "好的", target.intent(), List.of(), Map.of());
            try (var router = router(recall)) {
                var decision = router.route("好的", target.intent(), session(handoff));
                assertThat(decision.fast()).isTrue();
                assertThat(decision.candidates()).containsExactly(target);
                assertThat(decision.candidates().get(0).risk()).isEqualTo(CandidateCard.Risk.HIGH);
            }
        }
        verifyNoInteractions(recall);
    }

    @Test
    void selectionSeesLocalHistoryAndProjectionWithoutMutatingState() {
        Mode mode = Mode.SELECT;
        var handoff = new IntentHandoff(mode, "办吧", "", List.of(workflow.id()),
                Map.of("displayedText", "需要查最新容量吗？", "sourceAgent", "other-l2"));
        var session = session(handoff);
        when(session.getState("local-history")).thenReturn("L2 自己此前的查询");
        IntentRecognition recall = mock(IntentRecognition.class);
        when(recall.recognize(RoutingAnalysisInput.current("办吧", session), session)).thenAnswer(call -> {
            assertThat((Object) call.getArgument(1)).isSameAs(session);
            assertThat(session.getState("local-history")).isEqualTo("L2 自己此前的查询");
            assertThat(IntentHandoff.incoming(session, "办吧").orElseThrow().serviceLeadOut())
                    .containsEntry("displayedText", "需要查最新容量吗？");
            return java.util.List.copyOf(List.of(workflow, skill));
        });
        try (var router = router(recall)) {
            var decision = router.route("办吧", "", session);
            assertThat(decision.candidates()).containsExactly(workflow);
            assertThat(decision.fast()).isTrue();
            assertThat(decision.action()).isEqualTo(IntentRouter.Action.FAST);
        }
        verify(recall).recognize(RoutingAnalysisInput.current("办吧", session), session);
        verify(session, never()).updateState(anyMap());
    }

    @Test
    void composeUsesScopedPlanningWithoutDependingOnRecallOrCardinality() {
        var handoff = new IntentHandoff(Mode.COMPOSE, "accept", "", List.of(workflow.id()),
                Map.of("displayedText", "Arrange the services?", "reply", "accept"));
        IntentRecognition recall = mock(IntentRecognition.class);
        var cardinality = mock(com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis.class);
        try (var router = new IntentRouter(recall, cardinality, pack, Duration.ofSeconds(2))) {
            var decision = router.route("accept", "", session(handoff));
            assertThat(decision.fast()).isFalse();
            assertThat(decision.candidates()).containsExactly(workflow);
            assertThat(decision.reason()).isEqualTo("handoff_compose");
        }
        verifyNoInteractions(recall, cardinality);
    }

    @Test
    void invalidTargetScopeAndConflictingIntentFailClosed() {
        IntentRecognition recall = mock(IntentRecognition.class);
        try (var router = router(recall)) {
            var unknown = new IntentHandoff(Mode.TARGET, "好的", "missing", List.of(), Map.of());
            assertThat(router.route("好的", "", session(unknown)).reason()).startsWith("analysis_");
            var select = new IntentHandoff(Mode.SELECT, "好的", "", List.of("unknown"), Map.of());
            assertThat(router.route("好的", "", session(select)).reason()).startsWith("analysis_");
            var compose = new IntentHandoff(Mode.COMPOSE, "好的", "", List.of(workflow.id()), Map.of());
            assertThat(router.route("好的", workflow.intent(), session(compose)).reason()).startsWith("analysis_");
        }
        verifyNoInteractions(recall);
    }

    @Test
    void newUserIntentDoesNotReuseOrGetBlockedByPreviousHandoff() {
        var previous = new IntentHandoff(Mode.TARGET, "好的", workflow.intent(), List.of(), Map.of());
        var session = session(previous);
        IntentRecognition recall = mock(IntentRecognition.class);
        when(recall.recognize(RoutingAnalysisInput.current("新请求", session),
                session)).thenReturn(java.util.List.copyOf(List.of(skill)));
        try (var router = router(recall)) {
            assertThat(router.route("新请求", "", session).candidates()).containsExactly(skill);
        }
        verify(recall).recognize(RoutingAnalysisInput.current("新请求", session), session);
        assertThat(IntentHandoff.incoming(session, "新请求")).isEmpty();
    }

    @Test
    void candidateScopeIsNotAnAuthorizationAndNoMatchDoesNotTakeFastPath() {
        var handoff = new IntentHandoff(Mode.SELECT, "好的", "", List.of(workflow.id()), Map.of());
        try (var router = router((query, session) -> java.util.List.copyOf(List.of()))) {
            var decision = router.route("好的", "", session(handoff));
            assertThat(decision.fast()).isFalse();
            assertThat(decision.reason()).isEqualTo("handoff_select_unresolved");
        }
    }

    @Test
    void projectionCopiesOnlyBoundedPublicFields() {
        var handoff = new IntentHandoff(Mode.SELECT, "行", "", List.of(), Map.of(
                "displayedText", "需要查容量吗", "sourceTask", "task-1", "cookie", "secret",
                "history", "private-history", "selectedCapabilityId", skill.id(),
                "offers", List.of(Map.of("capabilityId", workflow.id(), "hint", "查最新容量", "token", "secret"))));
        assertThat(Json.write(handoff.context())).contains("secret", "private-history", "selectedCapabilityId");
        assertThat(Json.write(IntentHandoff.modelProjection(handoff.serviceLeadOut())))
                .contains("需要查容量吗", "查最新容量")
                .doesNotContain("secret", "private-history", "selectedCapabilityId", skill.id());
        assertThatThrownBy(() -> IntentHandoff.modelProjection(
                Map.of("displayedText", "长".repeat(4097)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IntentHandoff(Mode.COMPOSE, "行", workflow.intent(), List.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void catalogHandoffDoesNotChangeLocalSkill() {
        String yaml = """
                candidates:
                  - id: cap.domain
                    name: 支持安排
                    risk: LOW
                    versatile: {adapter: support-l2, intent: 支持安排}
                    handoff: {mode: COMPOSE, candidateCapabilityIds: [cap.capacity]}
                """;
        var loaded = CandidatePack.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        assertThat(loaded.cards().get(0).handoff()).isEqualTo(new HandoffSpec(Mode.COMPOSE, List.of("cap.capacity")));
        assertThat(skill.handoff().mode()).isEqualTo(Mode.TARGET);
        assertThat(IntentHandoff.outgoing(loaded.cards().get(0), "好的", Map.of()).targetIntent()).isEmpty();
        assertThatThrownBy(() -> new CandidateCard("cap.bad", "bad", "", List.of(), List.of(), "skill", "bad",
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL, Map.of(),
                        new HandoffSpec(Mode.COMPOSE, List.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private IntentRouter router(IntentRecognition recall) {
        return new IntentRouter(recall, query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(2));
    }

    static AgentSession session(IntentHandoff handoff) {
        var session = mock(AgentSession.class);
        when(session.getSessionId()).thenReturn("conversation-l2");
        when(session.getEnv("runtime.request_context")).thenReturn(Json.write(Map.of("metadata",
                Map.of(IntentHandoff.METADATA_KEY, handoff.context()))));
        return session;
    }

    private static CandidateCard card(String id, String intent, CandidateCard.Kind kind) {
        return new CandidateCard(id, intent, "", List.of(), List.of(), "business", intent,
                CandidateCard.Risk.HIGH, null, kind);
    }
}
