/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.support.RailTestSupport;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 验证 InterruptEventRail 的行为及回归场景。
 *
 * @since 0.1.0
 */
class InterruptEventRailTest {
    private final InterruptEventRail rail = new InterruptEventRail();
    private final RailTestSupport.RecordingSession session = new RailTestSupport.RecordingSession();

    @Test
    void askUserInterruptContentComesFromQuestionArgNotLiteralMessage() {
        InterruptRequest request = InterruptRequests.create("ask_user", Map.of(), Map.of(), "");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c1", "function", "ask_user", "{}", null));
        // 框架可能把 ToolInterruptException 包在 RuntimeException 里（cause 链）
        Exception wrapped = new RuntimeException("Error invoking rail callback: beforeToolCall", tie);

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "ask_user",
                Map.of("questions", List.of(Map.of("question", "您要办理哪项取消？"))), wrapped));

        assertThat(RailTestSupport.eventNames(session)).containsExactly("interrupt_start");
        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload.get("tool")).isEqualTo("ask_user");
        assertThat(payload.get("content")).isEqualTo("您要办理哪项取消？");
        assertThat(payload).doesNotContainKey("interrupt_id");
    }

    @Test
    void skipsA2aDelegateInterrupt() {
        InterruptRequest request = InterruptRequests.create("{\"query\":\"x\"}",
                Map.of("agentName", "versatile-workspace", "_interrupt_kind", "a2a_delegate"), Map.of(), "");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c2", "function", "versatile-workspace", "{}", null));

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "versatile-workspace",
                Map.of(), tie));

        assertThat(RailTestSupport.eventNames(session)).isEmpty();
    }

    @Test
    void unwrappedInterruptUsesMessageWhenNoQuestionArg() {
        InterruptRequest request = InterruptRequests.create("远端服务需要补充信息", Map.of(), Map.of(), "", "iv-1");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c3", "function", "versatile-event", "{}", null));

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "versatile-event",
                Map.of(), tie));

        assertThat(RailTestSupport.eventNames(session)).containsExactly("interrupt_start");
        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload.get("content")).isEqualTo("远端服务需要补充信息");
        assertThat(payload.get("interrupt_id")).isEqualTo("iv-1");
    }

    @Test
    void topLevelQuestionArgAlsoWorks() {
        InterruptRequest request = InterruptRequests.create("ask_user", Map.of(), Map.of(), "");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c4", "function", "ask_user", "{}", null));

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "ask_user",
                Map.of("question", "顶层问题格式"), tie));

        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload.get("content")).isEqualTo("顶层问题格式");
    }

    @Test
    void jsonStringLengthArgsQuestionExtractionAlsoWorks() {
        // 生产路径：AbilityManager 把 toolCall.getArguments() 原始 JSON 字符串直传 toolArgs
        InterruptRequest request = InterruptRequests.create("ask_user", Map.of(), Map.of(), "");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c5", "function", "ask_user", "{}", null));

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "ask_user",
                "{\"questions\":[{\"question\":\"您要办理哪项分配工时？\"}]}", tie));

        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload.get("content")).isEqualTo("您要办理哪项分配工时？");
    }

    @Test
    void doubleFallbackFallsToEmptyContent() {
        // question 缺失 + message 是 "ask_user" 字面量（0.1.13 旧行为）→ content 空串兜底
        InterruptRequest request = InterruptRequests.create("ask_user", Map.of(), Map.of(), "");
        ToolInterruptException tie = new ToolInterruptException(request,
                new ToolCall("c6", "function", "ask_user", "{}", null));

        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "ask_user",
                Map.of("options", List.of()), tie));

        Map<String, Object> payload = RailTestSupport.payloadAt(session, 0);
        assertThat(payload.get("content")).isEqualTo("");
    }

    @Test
    void nonInterruptExceptionEmitsNothing() {
        rail.onToolException(RailTestSupport.toolCallExceptionCtx(session, "find_intent",
                Map.of(), new RuntimeException("boom")));

        assertThat(RailTestSupport.eventNames(session)).isEmpty();
    }
}
