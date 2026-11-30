/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证业务交互记录、轮次关联及监听器失败隔离。
 *
 * @since 0.1.0
 */
class ConversationInteractionRailTest {
    private final List<ConversationInteraction> events = new ArrayList<>();
    private final ConversationInteractionPublisher publisher = new ConversationInteractionPublisher(
            () -> List.of(events::add));
    private final ConversationInteractionRail rail = new ConversationInteractionRail(publisher, "main");

    @Test
    void businessEntryRecordsInputAndMultipleOutputsWithMetadata() {
        var session = session("查容量，再分配工时", Map.of("channel", "a2a"));
        var context = invoke(session, "query");
        rail.beforeInvoke(context);
        var response = new LinkedHashMap<String, Object>(Map.of("result", "query@1"));
        ResponseMetadataAccessor.put(session, "business", response);
        EventEmitters.emit(context, new OutputEvent("todo_end", Map.of("content", Map.of("capacity", 100))),
                "todo_end", Map.of("todoId", "capacity"));
        response.put("result", "changed");
        EventEmitters.emit(context, new OutputEvent("todo_end", Map.of("content", "分配工时完成")));
        var leadOut = OutputEvent.of(FrontendEventType.SERVICE_LEAD_OUT,
                Map.of("content", "需要查询明细吗？", "data", Map.of("serviceLeadOut", Map.of("token", "offer"))));
        EventEmitters.emit(context, leadOut, "message");
        assertThat(events).extracting(ConversationInteraction::event)
                .containsExactly("input", "todo_end", "todo_end", "service_lead_out");
        assertThat(events.get(0).content()).isEqualTo("查容量，再分配工时");
        assertThat(events.get(0).metadata()).containsEntry("channel", "a2a")
                .containsEntry("messageMetadata", Map.of("client", "mobile"));
        assertThat(events.get(1).content()).isEqualTo(Map.of("capacity", 100));
        assertThat(events.get(1).metadata()).containsEntry("business", Map.of("result", "query@1"))
                .containsEntry("todoId", "capacity");
        assertThat(events.get(3).semanticOutput()).contains(leadOut);
        assertThat(events).extracting(event -> event.identity().requestId())
                .containsOnly(events.get(0).identity().requestId());
        assertThat(events).extracting(event -> event.identity().sequence()).containsExactly(0L, 1L, 2L, 3L);
        assertThat(events.get(0).identity()).satisfies(identity -> {
            assertThat(identity.agentId()).isEqualTo("main");
            assertThat(identity.conversationId()).isEqualTo("visit");
            assertThat(identity.tenantId()).isEqualTo("tenant");
            assertThat(identity.userId()).isEqualTo("user");
        });
    }

    @Test
    void finalAnswerIsRecordedOnceWithoutInternalThinkingOrHandoff() {
        var session = session("问候", Map.of());
        var context = invoke(session, "问候");
        rail.beforeInvoke(context);
        EventEmitters.emit(context, FrontendEventType.THINK_CHUNK, Map.of("content", "内部推理"));
        EventEmitters.emit(context, FrontendEventType.THINK_END, Map.of());
        EventEmitters.emit(context, FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", "您好"));
        assertInstanceOf(InvokeInputs.class, context.getInputs()).setResult(Map.of("answer", "您好"));
        rail.afterInvoke(context);
        rail.afterInvoke(context);
        assertThat(events).extracting(ConversationInteraction::content).containsExactly("问候", "您好");
        assertInstanceOf(InvokeInputs.class, context.getInputs())
                .setResult(Map.of("result_type", "interrupt", "output", "内部委派"));
        rail.afterInvoke(context);
        assertThat(events).hasSize(2);
    }

    @Test
    void directReplyAndErrorAreRecordedWithoutModelOutput() {
        var session = session("不好", Map.of());
        var context = invoke(session, "不好");
        rail.beforeInvoke(context);
        assertInstanceOf(InvokeInputs.class, context.getInputs())
                .setResult(Map.of("result_type", "answer", "answer", "暂不办理。"));
        rail.afterInvoke(context);
        setRequest(session, "重试", Map.of());
        var retry = invoke(session, "重试");
        rail.beforeInvoke(retry);
        assertInstanceOf(InvokeInputs.class, retry.getInputs())
                .setResult(Map.of("result_type", "error", "output", "暂不可用"));
        rail.afterInvoke(retry);
        assertThat(events).extracting(ConversationInteraction::event)
                .containsExactly("input", "answer", "input", "error");
        assertThat(events.get(0).identity().requestId()).isNotEqualTo(events.get(2).identity().requestId());
    }

    @Test
    void identicalUserRepliesAndInteractiveInputStillCreateNewTurns() {
        var session = session("好的", Map.of());
        rail.beforeInvoke(invoke(session, "好的"));
        rail.beforeInvoke(invoke(session, "好的"));
        assertThat(events).hasSize(1);
        setRequest(session, "好的", Map.of());
        var context = AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.invoke(new InteractiveInput("好的"), null, null)).build();
        rail.beforeInvoke(context);
        assertThat(events).hasSize(2);
        assertThat(events.get(1).metadata()).containsKey("interaction");
        assertThat(events.get(1).identity().requestId()).isNotEqualTo(events.get(0).identity().requestId());
    }

    @Test
    void remoteContinuationRestoresTurnWithoutDuplicateInput() {
        var original = session("查容量", Map.of());
        rail.beforeInvoke(invoke(original, "查容量"));
        var continuation = session("查容量", Map.of("runtime.remoteToolResults", Map.of("call", "100"),
                "runtime.remoteBatchId", "batch"));
        continuation.updateState(Map.of(ConversationInteractionContext.TURN_KEY,
                original.getState(ConversationInteractionContext.TURN_KEY)));
        var context = invoke(continuation, "查容量");
        rail.beforeInvoke(context);
        assertInstanceOf(InvokeInputs.class, context.getInputs()).setResult(Map.of("output", "容量100单位"));
        rail.afterInvoke(context);
        assertThat(events).extracting(ConversationInteraction::content).containsExactly("查容量", "容量100单位");
        assertThat(events.get(1).identity().requestId()).isEqualTo(events.get(0).identity().requestId());
        assertThat(events.get(1).identity().sequence()).isEqualTo(1);
        assertThat(events.get(1).metadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void inheritedChildContextCannotPublishParentDialogue() {
        var parent = session("查容量", Map.of());
        rail.beforeInvoke(invoke(parent, "查容量"));
        var child = AgentSessions.create("child", parent.getEnvs(), AgentCard.builder().id("skill").build());
        ConversationInteractionContext.output(child, new OutputEvent("message", Map.of("content", "内部结果")),
                Map.of());
        assertThat(events).hasSize(1);
    }

    @Test
    void recordingFailuresDoNotPreventOtherListenersOrStreamDelivery() {
        var isolating = new ConversationInteractionPublisher(() -> List.of(interaction -> {
            throw new UnsupportedOperationException("listener failed");
        }, events::add));
        var session = session("查询", Map.of());
        isolating.begin(session, TestInputs.invoke("查询", null, null), "main");
        var context = invoke(session, "查询");
        var output = new OutputEvent("message", Map.of("content", "完成"));
        assertThatCode(() -> EventEmitters.emit(context, output, "message", Map.of("invalid", new Object())))
                .doesNotThrowAnyException();
        EventEmitters.emit(context, output);
        assertThat(events).extracting(ConversationInteraction::content).containsExactly("查询", "完成");
        verify(session, org.mockito.Mockito.times(2)).writeStream(any());
    }

    private static AgentCallbackContext invoke(AgentSession session, String query) {
        return AgentCallbackContext.builder().session(session).inputs(TestInputs.invoke(query, null, null))
                .build();
    }

    private static AgentSession session(String query, Map<String, Object> metadata) {
        var session = spy(AgentSessions.create("visit", Map.of(ResponseMetadataAccessor.RESPONSE_METADATA,
                new LinkedHashMap<String, Object>()), AgentCard.builder().id("main").build()));
        doNothing().when(session).writeStream(any());
        setRequest(session, query, metadata);
        return session;
    }

    private static void setRequest(AgentSession session, String query, Map<String, Object> metadata) {
        session.getInner().config().setEnvs(Map.of("runtime.request_context", Json.write(Map.of(
                "conversationId", "visit", "tenantId", "tenant", "userId", "user", "metadata", metadata,
                "messages", List.of(Map.of("role", "user", "content", query,
                        "metadata", Map.of("client", "mobile")))))));
    }
}
