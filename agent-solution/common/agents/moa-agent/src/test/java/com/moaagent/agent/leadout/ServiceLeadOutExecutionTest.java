/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.OutputSchema;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ServiceLeadOutExecutionTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutExecutionTest {
    @TempDir
    Path workspace;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fastA2aUsesMatchingMetadataAfterSuccess(boolean success) {
        var state = new HashMap<String, Object>();
        var responses = new HashMap<String, Object>();
        var events = new ArrayList<Object>();
        var session = mock(AgentSession.class);
        when(session.getSessionId()).thenReturn("test");
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        doAnswer(call -> {
            events.add(call.getArgument(0));
            return null;
        }).when(session).writeStream(any());
        when(session.getEnvs()).thenReturn(Map.of("runtime.remote_response_metadata", responses));
        var done = card("cap.done");
        var pack = new CandidatePack(List.of(done, card("cap.next")));
        var coordinator = new ServiceLeadOutCoordinator(pack, new DefaultServiceLeadOutResolver());
        var rail = new StagePlanningRail(CapabilityDiscovery.catalog(pack),
                new ExecutionEngine(new ExecutionResources(workspace)), new StagePlanningRail.Services(

                        (request, scope) -> ConditionDecision.blocked("unused"),
                        ProgressNarrationCoordinator.disabled(), coordinator));
        rail.beginRequest(session, "办理", pack.cards());
        assertThat(rail.startFast(session, done, "办理")).isPresent();
        var callId = StagePlanningRail.load(session).getPendingCall();
        responses.put(callId, Map.of("leadOut", Map.of("items", List.of(Map.of("capabilityId", "cap.next")))));
        responses.put("unrelated", Map.of("leadOut", Map.of("items", List.of(Map.of("capabilityId", "secret")))));
        var answer = Json.write(Map.of("success", success));
        rail.finishFast(session, ToolCall.builder().id(callId).name("moa_fast_delegate").arguments("{}")
                .build(), answer);
        var task = StagePlanningRail.load(session).getTodos().get(0);
        assertThat(task.getResult()).isEqualTo(answer);
        var suggestions = events.stream().filter(OutputSchema.class::isInstance).map(OutputSchema.class::cast)
                .map(OutputSchema::getPayload).map(Json::object)
                .filter(event -> com.moaagent.agent.interaction.OutputEvent.fromPayload(event).semantic()
                        .is(com.moaagent.agent.interaction.FrontendEventType.SERVICE_LEAD_OUT)).toList();
        if (success) {
            assertThat(task.getResponseMetadata()).containsKey("leadOut");
            assertThat(suggestions).hasSize(1);
            assertThat(Json.write(suggestions)).contains("cap.next").doesNotContain("secret", "runtime.");
        } else {
            assertThat(task.getResponseMetadata()).isEmpty();
            assertThat(suggestions).isEmpty();
        }
        rail.beginRequest(session, "下一轮", pack.cards());
        assertThat(session.getState(ServiceLeadOutCoordinator.STATE_KEY)).isEqualTo("{\"items\":[]}");
        assertThat(StagePlanningRail.load(session).getTodos()).isEmpty();
    }

    private static CandidateCard card(String id) {
        return new CandidateCard(id, id, "public", List.of(), List.of(), "adapter-" + id, "intent-" + id,
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.AGENT);
    }
}
