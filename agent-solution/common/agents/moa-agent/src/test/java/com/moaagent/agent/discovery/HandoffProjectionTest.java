/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.routing.context.LeadOutModelProjection;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * HandoffProjectionTest
 *
 * @since 2026-10-06
 */
class HandoffProjectionTest {
    @Test
    void projectionIsOnlyAddedToCurrentModelInputsNotPersistentHistory() {
        var handoff = new IntentHandoff(HandoffSpec.Mode.COMPOSE, "好的", "", List.of(),
                Map.of("displayedText", "需要一起安排查增用吗？"));
        var session = mock(AgentSession.class);
        when(session.getEnv("runtime.request_context")).thenReturn(Json.write(Map.of("metadata",
                Map.of(IntentHandoff.METADATA_KEY, handoff.context()))));
        var plan = new StagePlan();
        plan.setRequest("好的");
        Map<String, Object> state = new java.util.HashMap<>();
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        StagePlanningRail.save(session, plan);
        clearInvocations(session);
        var persistent = mock(ModelContext.class);
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("L2 自己的历史"), new UserMessage("安排查增用")))).build();
        var callback = AgentCallbackContext.builder().session(session).inputs(inputs).context(persistent).build();
        new RequestCapabilityRail().beforeModelCall(callback);
        assertThat(inputs.getMessages()).hasSize(4);
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(0)).getContentAsString())
                .isEqualTo("L2 自己的历史");
        assertThat(inputs.getMessages().get(1)).isInstanceOf(AssistantMessage.class);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .contains("需要一起安排查增用吗？");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("安排查增用");
        new RequestCapabilityRail().beforeModelCall(callback);
        assertThat(inputs.getMessages()).hasSize(4);
        verifyNoInteractions(persistent);
        verify(session, never()).updateState(anyMap());
    }

    @Test
    void originalReplyAlreadyInCurrentInputIsNotRepeated() {
        var handoff = new IntentHandoff(HandoffSpec.Mode.TARGET, "好的", "容量查询", List.of(),
                Map.of("displayedText", "需要查容量吗？"));
        var session = mock(AgentSession.class);
        when(session.getEnv("runtime.request_context")).thenReturn(Json.write(Map.of("metadata",
                Map.of(IntentHandoff.METADATA_KEY, handoff.context()))));
        var plan = new StagePlan();
        plan.setRequest("好的");
        var state = new java.util.HashMap<String, Object>();
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        StagePlanningRail.save(session, plan);
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(new UserMessage("好的")))).build();
        new RequestCapabilityRail().beforeModelCall(AgentCallbackContext.builder().session(session)
                .inputs(inputs).build());
        assertThat(inputs.getMessages()).hasSize(2);
        assertThat(inputs.getMessages().get(0)).isInstanceOf(AssistantMessage.class);
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .isEqualTo("好的");
    }

    @Test
    void laterModelCallsKeepAcceptedExchangeBeforeOriginalReply() {
        var session = mock(AgentSession.class);
        var state = new java.util.HashMap<String, Object>();
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        IntentHandoff.remember(session, "好的", Map.of("displayedText", "需要查最新容量吗？"));
        var plan = new StagePlan();
        plan.setRequest("好的");
        StagePlanningRail.save(session, plan);
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("好的"), new AssistantMessage("请补充工作区"), new UserMessage("工作区W1234")))).build();
        var ctx = AgentCallbackContext.builder().session(session).inputs(inputs).build();

        new RequestCapabilityRail().beforeModelCall(ctx);

        assertThat(inputs.getMessages()).hasSize(4);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(0)).getContentAsString())
                .contains("需要查最新容量吗？");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .isEqualTo("请补充工作区");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("工作区W1234");
    }

    @Test
    void trimmedOriginalReplyProjectsExchangeBeforeRetainedConversation() {
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new SystemMessage("system"), new AssistantMessage("请补充工作区"),
                new UserMessage("工作区W1234")))).build();
        var exchange = Map.<String, Object>of("sourceAgent", "support-l1",
                "displayedText", "需要查最新容量吗？", "reply", "好的");

        LeadOutModelProjection.project(inputs, exchange, "好的");

        assertThat(inputs.getMessages()).hasSize(5);
        assertThat(inputs.getMessages().get(0)).isInstanceOf(SystemMessage.class);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .contains("需要查最新容量吗？");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("请补充工作区");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(4)).getContentAsString())
                .isEqualTo("工作区W1234");
        LeadOutModelProjection.project(inputs, exchange, "好的");
        assertThat(inputs.getMessages()).hasSize(5);
    }

    @Test
    void repeatedShortReplyAnchorsAtCurrentDelegationNotOldHistory() {
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("好的"), new AssistantMessage("上次已完成"),
                new UserMessage("好的"), new AssistantMessage("请补充工作区"),
                new UserMessage("工作区W1234")))).build();

        LeadOutModelProjection.project(inputs,
                Map.of("displayedText", "要查最新容量吗？", "reply", "好的"), "好的");

        assertThat(inputs.getMessages()).hasSize(6);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .isEqualTo("上次已完成");
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .contains("要查最新容量吗？");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(3)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(4)).getContentAsString())
                .isEqualTo("请补充工作区");
    }

    @Test
    void acceptedExchangeSurvivesOwnSessionReset() {
        var state = new java.util.HashMap<String, Object>();
        var session = mock(AgentSession.class);
        when(session.getState(anyString())).thenAnswer(call -> state.get(call.getArgument(0)));
        doAnswer(call -> {
            state.putAll(call.getArgument(0));
            return null;
        }).when(session).updateState(anyMap());
        IntentHandoff.remember(session, "好的", Map.of("sourceAgent", "support-l2",
                "displayedText", "需要查最新容量吗？", "token", "private"));
        var plan = new StagePlan();
        plan.setRequest("查操作明细");
        StagePlanningRail.save(session, plan);
        session.updateState(Map.of(IntentRoutingRail.RESET_CONTEXT, true));

        var persistent = mock(ModelContext.class);
        var inputs = ModelCallInputs.builder().messages(new ArrayList<>(List.of(
                new UserMessage("旧请求"), new UserMessage("查操作明细")))).build();
        var callback = AgentCallbackContext.builder().session(session).inputs(inputs).context(persistent).build();
        new RequestCapabilityRail().beforeModelCall(callback);
        assertThat(inputs.getMessages()).hasSize(3);
        assertThat(assertInstanceOf(AssistantMessage.class, inputs.getMessages().get(0)).getContentAsString())
                .contains("support-l2", "需要查最新容量吗？").doesNotContain("private");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(1)).getContentAsString())
                .isEqualTo("好的");
        assertThat(assertInstanceOf(UserMessage.class, inputs.getMessages().get(2)).getContentAsString())
                .contains("查操作明细");
        verify(persistent).setMessages(argThat(messages -> messages.size() == 1
                && messages.get(0) instanceof UserMessage));
        new RequestCapabilityRail().beforeModelCall(callback);
        assertThat(inputs.getMessages()).hasSize(3);
        var unrelated = mock(AgentSession.class);
        assertThat(IntentHandoff.forModel(unrelated, "查操作明细")).isEmpty();
    }
}
