/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.discovery.HandoffSpec;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.execution.LocalAgentDelegate;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOut;
import com.moaagent.agent.leadout.ServiceLeadOutItem;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * HandoffExecutionTest
 *
 * @since 2026-10-06
 */
class HandoffExecutionTest {
    @ParameterizedTest
    @MethodSource("cases")
    void acceptedL1TargetRunsThroughL2LoopToItsOwnExecutor(CandidateCard.Kind kind, HandoffSpec.Mode mode) {
        ParentHop hop = parentHop(mode);
        var entry = hop.entry();
        var parent = hop.session();
        var firstHop = hop.request();
        var resources = hop.resources();
        var receiver = session(firstHop.getExtraFields());
        var child = new CandidateCard(entry.id(), entry.name(), "", List.of(), List.of(), "business-executor",
                entry.intent(), CandidateCard.Risk.LOW, null, kind);
        var childPack = new CandidatePack(List.of(child));
        var delegate = mock(LocalAgentDelegate.class);
        when(delegate.start(eq(receiver), anyString(), any())).thenReturn(new LocalAgentDelegate.Step(null,
                Map.of("protocol", "native_skill_v1", "success", true, "output", "容量已查询"), Map.of()));
        var childEngine = new ExecutionEngine(resources, "business-executor", delegate);
        InterruptRequest leaf = null;
        var childPlanning = new StagePlanningRail(childPack, CapabilityDiscovery.catalog(childPack), childEngine);
        try (var router = new IntentRouter((query, current) -> {
            assertThat(mode).isEqualTo(HandoffSpec.Mode.COMPOSE);
            assertThat(query).isEqualTo("好的");
            return java.util.List.copyOf(List.of(child));
        }, query -> TaskCardinality.SINGLE, childPack, Duration.ofSeconds(2))) {
            CapabilityDiscovery discovery = (input, candidates) -> {
                assertThat(input.query()).isEqualTo("好的");
                return childPack.cards();
            };
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery, childPlanning, childEngine),
                    invoke(receiver, firstHop.getMessage()));
            if (mode == HandoffSpec.Mode.COMPOSE) {
                assertThat(StagePlanningRail.load(receiver).getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
                verifyNoInteractions(delegate);
                stage(childPlanning, receiver, "stage_plan", Json.write(Map.of("tasks",
                        List.of(Map.of("query", "好的", "candidate_ids", List.of(child.id()))))));
                stage(childPlanning, receiver, "stage_bind_next", "{}");
                stage(childPlanning, receiver, "stage_finalize", "{}");
                leaf = stage(childPlanning, receiver, "stage_execute_next", "{}").orElse(null);
            }
            if (mode != HandoffSpec.Mode.COMPOSE && kind == CandidateCard.Kind.WORKFLOW) {
                leaf = assertInstanceOf(ToolInterruptionState.class,
                        receiver.getState(InterruptConstants.INTERRUPTION_KEY))
                        .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator()
                        .next();
            }
        }
        var childPlan = StagePlanningRail.load(receiver);
        assertThat(childPlan.getRequest()).isEqualTo("好的");
        assertThat(childPlan.getTodos().get(0).getBinding()).isEqualTo(child);
        assertThat(StagePlanningRail.load(parent).getPhase()).isEqualTo(StagePlan.Phase.EXECUTING);
        verifyChildOutcome(kind, childPlan, leaf, receiver, delegate);
    }

    private static ParentHop parentHop(HandoffSpec.Mode mode) {
        var entry = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(), "support-l2",
                "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.AGENT, Map.of(),
                new HandoffSpec(mode, mode == HandoffSpec.Mode.TARGET ? List.of() : List.of("cap.capacity")));
        var parentPack = new CandidatePack(List.of(entry));
        var parent = session(Map.of());
        var resources = new ExecutionResources(Path.of("target/handoff-execution"));
        var parentEngine = new ExecutionEngine(resources);
        var progress = ProgressNarrationCoordinator.disabled();
        var followUp = new ServiceLeadOutFollowUpCoordinator(
                new ServiceLeadOutFollowUpCoordinator.Settings(true, Duration.ofMinutes(5)));
        followUp.register(parent, "source-task", new ServiceLeadOut(null, "L2", null,
                List.of(new ServiceLeadOutItem(entry.id(), entry.name(), "查最新容量", "TEXT", "LOW"))),
                        "需要查最新容量吗？");
        try (var router = new IntentRouter((input, current) ->
                java.util.List.copyOf(List.of(entry)),
                query -> TaskCardinality.SINGLE, parentPack, Duration.ofSeconds(2))) {
            var discovery = CapabilityDiscovery.catalog(parentPack);
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(parentPack, discovery, parentEngine), parentEngine, progress, followUp),
                    invoke(parent, "好的"));
        }
        var firstHop = assertInstanceOf(ToolInterruptionState.class,
                parent.getState(InterruptConstants.INTERRUPTION_KEY))
                .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator().next();
        assertThat(firstHop.getExtraFields()).containsEntry("agentName", "support-l2");
        var firstLeadOut = Json.object(Json.object(firstHop.getExtraFields().get(IntentHandoff.METADATA_KEY))
                .get("serviceLeadOut"));
        assertThat(firstLeadOut).containsEntry("displayedText", "需要查最新容量吗？")
                .containsEntry("reply", "好的");
        return new ParentHop(entry, parent, firstHop, resources);
    }

    private static void verifyChildOutcome(CandidateCard.Kind kind, StagePlan childPlan, InterruptRequest leaf,
            AgentSession receiver, LocalAgentDelegate delegate) {
        if (kind == CandidateCard.Kind.SKILL) {
            verify(delegate).start(eq(receiver), anyString(), argThat(request -> "好的".equals(request.query())
                    && "查询容量".equals(request.intent())));
            assertThat(childPlan.getPhase()).isEqualTo(StagePlan.Phase.COMPLETED);
        } else {
            assertThat(leaf).isNotNull();
            assertThat(leaf.getExtraFields()).containsEntry("agentName", "business-executor");
            assertThat(Json.object(leaf.getMessage())).containsEntry("query", "好的").containsEntry("intent",
                    "查询容量");
            assertThat(Json.object(leaf.getExtraFields().get(IntentHandoff.METADATA_KEY)))
                    .containsEntry("mode", "TARGET");
            var leafLeadOut = Json.object(Json.object(leaf.getExtraFields().get(IntentHandoff.METADATA_KEY))
                    .get("serviceLeadOut"));
            assertThat(leafLeadOut).containsEntry("displayedText", "需要查最新容量吗？")
                    .containsEntry("reply", "好的");
            verifyNoInteractions(delegate);
        }
    }

    private record ParentHop(CandidateCard entry, AgentSession session, InterruptRequest request,
            ExecutionResources resources) {
    }

    static java.util.stream.Stream<Arguments> cases() {
        return java.util.stream.Stream.of(CandidateCard.Kind.WORKFLOW, CandidateCard.Kind.SKILL)
                .flatMap(kind -> java.util.stream.Stream.of(HandoffSpec.Mode.TARGET, HandoffSpec.Mode.COMPOSE)
                        .map(mode -> Arguments.of(kind, mode)));
    }

    @Test
    void unresolvedSingleCandidateWaitsForNativeSelectionBeforeExecuting() {
        var card = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(), "business-executor",
                "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.WORKFLOW);
        var pack = new CandidatePack(List.of(card));
        var handoff = new IntentHandoff(HandoffSpec.Mode.SELECT, "好的", "", List.of(card.id()), Map.of());
        var session = session(Map.of(IntentHandoff.METADATA_KEY, handoff.context()));
        var discovery = mock(CapabilityDiscovery.class);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-selection")));
        try (var router = new IntentRouter((query, current) -> java.util.List.copyOf(List.of()),
                query -> TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(2))) {
            var rail = new IntentRoutingRail(router, discovery, new StagePlanningRail(pack, discovery, engine), engine);
            RailTestSupport.invoke(rail, invoke(session, "好的"));
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.SELECTING);
            assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
            var pending = assertInstanceOf(ToolInterruptionState.class,
                    session.getState(InterruptConstants.INTERRUPTION_KEY))
                    .getInterruptedTools().values().iterator().next();
            assertThat(pending.getInterruptRequests().values().iterator().next().getMessage()).contains("1. 查询容量");
            var call = pending.getToolCall();
            var inputs = TestInputs.tool(call, call.getName(), "{}", null, null);
            rail.beforeToolCall(AgentCallbackContext.builder().session(session).inputs(inputs)
                    .extra(new HashMap<>(Map.of(InterruptConstants.RESUME_USER_INPUT_KEY,
                            Map.of(call.getId(), "1"))))
                    .build());
            assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EXECUTING);
            var leaf = assertInstanceOf(ToolInterruptionState.class,
                    session.getState(InterruptConstants.INTERRUPTION_KEY))
                    .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator().next();
            assertThat(leaf.getExtraFields()).containsEntry("agentName", "business-executor");
        }
        verifyNoInteractions(discovery);
    }

    @Test
    void invalidIncomingTargetRetainsMetadataWithoutStartingExecution() {
        var card = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(),
                "business-executor", "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.WORKFLOW);
        var pack = new CandidatePack(List.of(card));
        var handoff = new IntentHandoff(HandoffSpec.Mode.TARGET, "好的", "missing", List.of(),
                Map.of("displayedText", "需要查最新容量吗？", "reply", "办吧"));
        var session = session(Map.of(IntentHandoff.METADATA_KEY, handoff.context()));
        var discovery = mock(CapabilityDiscovery.class);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-invalid")));
        try (var router = explicitOnly(pack)) {
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(pack, discovery, engine), engine), invoke(session, "好的"));
        }
        assertThat(IntentHandoff.current(session)).isEqualTo(handoff.serviceLeadOut());
        assertThat(StagePlanningRail.load(session).getPhase()).isEqualTo(StagePlan.Phase.EMPTY);
        verifyNoInteractions(discovery);
    }

    @Test
    void childRetainsOriginalCustomerReplyWhenDelegatedTaskDiffers() {
        var card = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(),
                "business-executor", "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.WORKFLOW);
        var pack = new CandidatePack(List.of(card));
        var handoff = new IntentHandoff(HandoffSpec.Mode.TARGET, "安排查询", card.intent(), List.of(),
                Map.of("displayedText", "需要查最新容量吗？", "reply", "好的", "sourceAgent", "l1"));
        var session = session(Map.of(IntentHandoff.METADATA_KEY, handoff.context()));
        var discovery = CapabilityDiscovery.catalog(pack);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-original-reply")));
        try (var router = explicitOnly(pack)) {
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(pack, discovery, engine), engine), invoke(session, "安排查询"));
        }
        assertThat(IntentHandoff.forModel(session, "新请求"))
                .containsEntry("reply", "好的").containsEntry("displayedText", "需要查最新容量吗？");
        var leaf = assertInstanceOf(ToolInterruptionState.class,
                session.getState(InterruptConstants.INTERRUPTION_KEY))
                .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator().next();
        assertThat(Json.object(Json.object(leaf.getExtraFields().get(IntentHandoff.METADATA_KEY))
                .get("serviceLeadOut"))).containsEntry("reply", "好的");
    }

    @Test
    void unrelatedSelectionForwardsLeadOutWithoutRewritingQuery() {
        var card = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(),
                "business-executor", "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.WORKFLOW);
        var pack = new CandidatePack(List.of(card));
        var handoff = new IntentHandoff(HandoffSpec.Mode.SELECT, "查询容量", "", List.of(),
                Map.of("displayedText", "需要推荐活动吗？", "reply", "查询容量"));
        var session = session(Map.of(IntentHandoff.METADATA_KEY, handoff.context()));
        var discovery = CapabilityDiscovery.catalog(pack);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-unrelated")));
        try (var router = new IntentRouter((input, current) -> {
            assertThat(input.query()).isEqualTo("查询容量");
            assertThat(input.serviceLeadOut()).containsEntry("displayedText", "需要推荐活动吗？");
            return java.util.List.copyOf(List.of(card));
        }, query -> {
            assertThat(query.query()).isEqualTo("查询容量");
            return TaskCardinality.SINGLE;
        }, pack, Duration.ofSeconds(2))) {
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(pack, discovery, engine), engine), invoke(session, "查询容量"));
        }
        assertThat(IntentHandoff.forModel(session, "查询容量")).containsEntry("reply", "查询容量");
        assertThat(IntentHandoff.current(session)).containsEntry("displayedText", "需要推荐活动吗？");
        var request = assertInstanceOf(ToolInterruptionState.class,
                session.getState(InterruptConstants.INTERRUPTION_KEY))
                .getInterruptedTools().values().iterator().next().getInterruptRequests().values().iterator().next();
        assertThat(Json.object(request.getExtraFields().get(IntentHandoff.METADATA_KEY)).get("serviceLeadOut"))
                .isEqualTo(handoff.serviceLeadOut());
    }

    @Test
    void composeRecallsOriginalQueryAndRestrictsResultsToHandoffScope() {
        CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
        CandidateCard allowed = pack.cards().get(0);
        var handoff = new IntentHandoff(HandoffSpec.Mode.COMPOSE, "原始组合请求", "",
                List.of(allowed.id()), Map.of());
        var session = session(Map.of(IntentHandoff.METADATA_KEY, handoff.context()));
        var requests = new java.util.ArrayList<String>();
        CapabilityDiscovery discovery = (input, candidates) -> {
            requests.add(input.query());
            return pack.cards();
        };
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-compose")));
        try (var router = explicitOnly(pack)) {
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(pack, discovery, engine), engine), invoke(session, handoff.query()));
        }
        assertThat(requests).containsExactly(handoff.query());
        assertThat(StagePlanningRail.load(session).getRecalled()).containsExactly(allowed);
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
    }

    @Test
    void independentRequestClearsPreviouslyAcceptedExchange() {
        var card = new CandidateCard("cap.capacity", "查询容量", "", List.of(), List.of(),
                "business-executor", "查询容量", CandidateCard.Risk.LOW, null, CandidateCard.Kind.WORKFLOW);
        var pack = new CandidatePack(List.of(card));
        var session = session(Map.of());
        IntentHandoff.remember(session, "好的", Map.of("displayedText", "需要查最新容量吗？"));
        assertThat(IntentHandoff.forModel(session, "查询容量")).containsEntry("reply", "好的");
        var discovery = CapabilityDiscovery.catalog(pack);
        var engine = new ExecutionEngine(new ExecutionResources(Path.of("target/handoff-new-request")));
        try (var router = explicitOnly(pack)) {
            RailTestSupport.invoke(new IntentRoutingRail(router, discovery,
                    new StagePlanningRail(pack, discovery, engine), engine),
                    invoke(session, Json.write(Map.of("query", "查询容量", "intent", card.intent()))));
        }
        assertThat(IntentHandoff.forModel(session, "查询容量")).isEmpty();
    }

    private static Optional<InterruptRequest> stage(StagePlanningRail planning, AgentSession session, String name,
            String args) {
        var tool = ToolCall.builder().id(name).name(name).arguments(args).build();
        var inputs = TestInputs.tool(tool, name, args, null, null);
        try {
            planning.beforeToolCall(AgentCallbackContext.builder().session(session).inputs(inputs)
                    .extra(new HashMap<>()).build());
            assertThat(String.valueOf(inputs.getToolResult())).doesNotContain("\"error\"");
            return Optional.empty();
        } catch (ToolInterruptException exception) {
            return Optional.of(exception.getRequest());
        }
    }

    private static IntentRouter explicitOnly(CandidatePack pack) {
        return new IntentRouter((query, session) -> {
            throw new AssertionError("明确目标不应重猜");
        },
                query -> {
                    throw new AssertionError("明确目标不应重猜");
                }, pack, Duration.ofSeconds(2));
    }

    private static AgentCallbackContext invoke(AgentSession session, String query) {
        return AgentCallbackContext.builder().session(session).inputs(TestInputs.invoke(query, null, null)).build();
    }

    private static AgentSession session(Map<String, Object> metadata) {
        var session = mock(AgentSession.class);
        var state = new HashMap<String, Object>();
        when(session.getSessionId()).thenReturn("same-conversation");
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        when(session.getEnv("runtime.request_context")).thenReturn(Json.write(Map.of("metadata", metadata)));
        return session;
    }
}
