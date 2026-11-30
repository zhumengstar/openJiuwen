/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.continuation.IntentSwitch;
import com.moaagent.agent.continuation.IntentSwitchPolicy;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.recognition.PackIntentRecognition;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Exercises real routing/planning at both MOA levels without requiring local sockets. */
class HierarchicalIntentSwitchIT {
    private static CandidateCard card(String id, String keyword, String adapter) {
        return new CandidateCard(id, keyword, keyword, List.of(keyword), List.of(keyword), adapter, id,
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.AGENT);
    }

    @Test
    void versatileSignalIsHandledLocallyOrPropagatedToL1WithSharedBudget() {
        try (var l1 = new Level("l1", List.of(card("support", "配额", "support-l2"),
                card("assign", "分配工时", "versatile-assign")));
                var l2 = new Level("l2", List.of(card("earn", "增加配额", "versatile-earn"),
                        card("capacity", "配额容量", "versatile-capacity")))) {
            InterruptRequest first = delegated(l1.start("增加配额", "support", Map.of()));
            assertThat(first.getExtraFields()).containsEntry("agentName", "support-l2");
            InterruptRequest workflow = delegated(l2.start("增加配额", "earn", first.getExtraFields()));
            assertThat(workflow.getExtraFields()).containsEntry("agentName", "versatile-earn");

            InterruptRequest local = delegated(l2.resume(Map.of("type", IntentSwitch.IN_SCOPE_TYPE,
                    "intent", "capacity"), "查询配额容量"));
            assertThat(local.getExtraFields()).containsEntry("agentName", "versatile-capacity")
                    .containsEntry(IntentSwitch.COUNT_METADATA, 1);

            Map<String, Object> propagated = l2.resume(Map.of("type", IntentSwitch.TYPE), "我要分配工时");
            String signal = String.valueOf(propagated.get("output"));
            assertThat(IntentSwitch.detected(signal)).isTrue();
            assertThat(Json.object(signal)).containsEntry("user_query", "我要分配工时")
                    .containsEntry("moa_switch_hops", 2);
            InterruptRequest assign = delegated(l1.resume(signal, "我要分配工时"));
            assertThat(assign.getExtraFields()).containsEntry("agentName", "versatile-assign")
                    .containsEntry(IntentSwitch.COUNT_METADATA, 2);
            assertThat(StagePlanningRail.load(l2.session).getPhase()).isEqualTo(StagePlan.Phase.SUSPENDED);
        }
    }

    private static InterruptRequest delegated(Map<String, Object> result) {
        assertThat(result).containsEntry("result_type", "interrupt");
        var output = org.junit.jupiter.api.Assertions.assertInstanceOf(
                com.openjiuwen.core.session.stream.OutputSchema.class, ((List<?>) result.get("state")).get(0));
        var interaction = org.junit.jupiter.api.Assertions.assertInstanceOf(
                com.openjiuwen.core.session.interaction.InteractionOutput.class, output.getPayload());
        var request = org.junit.jupiter.api.Assertions.assertInstanceOf(
                ToolCallInterruptRequest.class, interaction.getValue());
        return InterruptRequests.create(request.getMessage(), request.getExtraFields(), Map.of(), "");
    }

    private static final class Level implements AutoCloseable {
        private final IntentRouter router;
        private final IntentRoutingRail routing;
        private AgentSession session;

        private Level(String id, List<CandidateCard> cards) {
            CandidatePack pack = new CandidatePack(cards);
            CapabilityDiscovery discovery = CapabilityDiscovery.catalog(pack);
            ExecutionEngine engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "switch-it", id)));
            StagePlanningRail planning = new StagePlanningRail(pack, discovery, engine);
            router = new IntentRouter(new PackIntentRecognition(pack), input -> TaskCardinality.SINGLE,
                    pack, Duration.ofSeconds(2));
            routing = new IntentRoutingRail(router, discovery, planning, engine,
                    ProgressNarrationCoordinator.disabled(), ServiceLeadOutFollowUpCoordinator.disabled(),
                    new IntentSwitchPolicy(5));
            session = AgentSessions.create("switch-it-" + id + "-" + UUID.randomUUID(), new HashMap<>(),
                    com.openjiuwen.core.singleagent.schema.AgentCard.builder().id(id).build(),
                    List.of(com.openjiuwen.core.session.stream.StreamMode.OUTPUT));
        }

        private Map<String, Object> start(String query, String intent, Map<String, Object> metadata) {
            context(query, metadata);
            var callback = AgentCallbackContext.builder().session(session)
                    .inputs(TestInputs.invoke(Json.write(Map.of("query", query, "intent", intent)), null, null))
                    .build();
            RailTestSupport.invoke(routing, callback);
            return callback.consumeForceFinish().getResult();
        }

        private Map<String, Object> resume(Object result, String query) {
            context(query, Map.of());
            StagePlan plan = StagePlanningRail.load(session);
            ToolCall call = ToolCall.builder().id(plan.getPendingCall()).name(plan.getPendingTool())
                    .arguments("{}").build();
            var callback = AgentCallbackContext.builder().session(session).extra(new HashMap<>(Map.of(
                    InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(call.getId(), result))))
                    .inputs(TestInputs.tool(call, call.getName(), "{}", null, null)).build();
            routing.beforeToolCall(callback);
            return callback.consumeForceFinish().getResult();
        }

        private void context(String query, Map<String, Object> metadata) {
            AgentSession fresh = AgentSessions.create(session.getSessionId(), Map.of("runtime.request_context",
                    Json.write(Map.of("messages", List.of(Map.of("role", "user", "content", query)),
                            "metadata", metadata))),
                    com.openjiuwen.core.singleagent.schema.AgentCard.builder()
                            .id(String.valueOf(session.getAgentId())).build(),
                    List.of(com.openjiuwen.core.session.stream.StreamMode.OUTPUT));
            fresh.getInner().state().setState(session.dumpState());
            session = fresh;
        }

        @Override
        public void close() {
            router.close();
        }
    }
}
