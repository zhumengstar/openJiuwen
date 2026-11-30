/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSession;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ServiceLeadOutMetadataTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutMetadataTest {
    @Test
    void readsOnlyMatchingNativeCallAndKeepsOnlyContractFields() {
        var session = mock(AgentSession.class);
        var metadata = Map.<String, Object>of("secret", "credential", "leadOut", Map.of("internal", "private",
                "items", List.of(Map.of("capabilityId", "cap.next", "hint", "看看", "adapter", "secret"))));
        when(session.getEnvs()).thenReturn(Map.of("runtime.remote_response_metadata", Map.of("call-one", metadata)));
        var result = ServiceLeadOutMetadata.forToolCall(session, "call-one");
        assertThat(Json.write(result)).contains("cap.next").doesNotContain("secret", "private", "adapter");
        assertThat(ServiceLeadOutMetadata.forToolCall(session, "call-two")).isEmpty();
        assertThat(metadata).containsKey("secret");
    }

    @Test
    void taskMetadataSurvivesJsonCheckpointWithoutMergingIntoAnswer() {
        var todo = new StagePlan.Todo();
        todo.setResult("业务办理成功");
        todo.setResponseMetadata(Map.of("leadOut", Map.of("items", List.of(Map.of("capabilityId", "cap.next")))));
        var restored = Json.MAPPER.convertValue(Json.object(Json.write(todo)), StagePlan.Todo.class);
        assertThat(restored.getResult()).isEqualTo("业务办理成功");
        assertThat(restored.getResponseMetadata()).isEqualTo(todo.getResponseMetadata());
    }

    @Test
    void privateCompletionFactsOnlyExistOnTheLiveTodo() {
        var todo = new StagePlan.Todo();
        todo.setCompletionFacts(Map.of("privateFact", "private-value"));
        todo.setResult("{\"protocol\":\"native_skill_v1\",\"success\":true}");
        var plan = new StagePlan();
        plan.setTodos(List.of(todo));
        var session = mock(AgentSession.class);
        var state = new java.util.HashMap<String, Object>();
        org.mockito.Mockito.doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        })
                .when(session).updateState(org.mockito.ArgumentMatchers.any());
        when(session.getState(StagePlanningRail.STATE_KEY)).thenAnswer(call -> state.get(StagePlanningRail.STATE_KEY));
        StagePlanningRail.save(session, plan);
        assertThat(String.valueOf(state.get(StagePlanningRail.STATE_KEY))).doesNotContain("privateFact",
                "private-value");
        assertThat(StagePlanningRail.load(session).getTodos().get(0).getCompletionFacts()).isEmpty();
        assertThat(todo.getCompletionFacts()).containsEntry("privateFact", "private-value");
    }

    @Test
    void malformedOrEmptyMetadataDoesNotProduceSuggestions() {
        assertThat(ServiceLeadOutMetadata.project(Map.of("leadOut", "not-an-object"))).isEmpty();
        assertThat(ServiceLeadOutMetadata.project(Map.of("leadOut", Map.of("items", List.of("text"))))).isEmpty();
        assertThat(ServiceLeadOutMetadata.project(null)).isEmpty();
    }

    @Test
    void foreignSuggestionRequiresCatalogAndRiskApproval() {
        var proposal = new ServiceLeadOut(ServiceLeadOut.SCHEMA, "SKILL", null,
                List.of(new ServiceLeadOutItem("cap.foreign", "untrusted", "继续办理？", "BUTTON", "LOW")));
        var source = new ServiceLeadOutContext("child", "办理", "todo", "办理", "cap.local", "本域", "{}",
                List.of(), List.of(), List.of(), Map.of(), "", "L2");
        var sourcePolicy = new ServiceLeadOutPolicy.Options(List.of(), List.of(), List.of("cap.foreign"));
        var staged = ServiceLeadOutPolicy.filter(proposal, source, sourcePolicy);
        var metadata = ServiceLeadOutMetadata.project(Map.of("leadOut", Json.object(Json.write(staged))));
        assertThat(metadata).containsKey("leadOut");

        var completed = List.of(new CompletedTask("todo", "办理", "cap.local", "本域", "SUCCEEDED", "{}", metadata));
        var foreign = new CandidateCard("cap.foreign", "外域能力", "", List.of(), List.of(), "adapter", "intent",
                CandidateCard.Risk.HIGH, null, CandidateCard.Kind.AGENT);
        var withoutCatalog = new ServiceLeadOutContext("parent", "办理", "parent-todo", "办理", "cap.local", "本域",
                "{}", completed, List.of(), List.of(), Map.of(), "", "L1");
        var withCatalog = new ServiceLeadOutContext("parent", "办理", "parent-todo", "办理", "cap.local", "本域",
                "{}", completed, List.of(), List.of(foreign), Map.of(), "", "L1");
        var received = new DefaultServiceLeadOutResolver().resolve(withCatalog).orElseThrow();
        assertThat(ServiceLeadOutPolicy.filter(received, withoutCatalog).items()).isEmpty();
        assertThat(ServiceLeadOutPolicy.filter(received, withCatalog).items()).isEmpty();
        var approved = ServiceLeadOutPolicy.filter(received, withCatalog,
                new ServiceLeadOutPolicy.Options(List.of("cap.foreign"), List.of()));
        assertThat(approved.items()).hasSize(1);
        assertThat(approved.items().get(0).risk()).isEqualTo("HIGH");
        assertThat(approved.items().get(0).title()).isEqualTo("外域能力");
    }
}
