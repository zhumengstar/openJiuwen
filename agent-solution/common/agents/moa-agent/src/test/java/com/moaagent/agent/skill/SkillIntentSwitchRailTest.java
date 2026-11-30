/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Verifies that only an ask-user answer can request a skill intent switch.
 *
 * @since 0.1.0
 */
class SkillIntentSwitchRailTest {
    @Test
    void confirmationCannotReusePriorAskUserAnswerToSwitch() {
        var session = AgentSessions.create("switch-confirm-" + UUID.randomUUID(), Map.of(
                "runtime.request_context", Json.write(Map.of("messages", List.of(
                        Map.of("role", "user", "content", "我要查容量"))))),
                com.openjiuwen.core.singleagent.schema.AgentCard.builder().id("skill-test").build(), List.of());
        SkillSession state = new SkillSession();
        state.setExecutionId("execution");
        state.setQuery("增加配额");
        state.save(session);
        var rail = new SkillIntentSwitchRail();
        rail.afterToolCall(callback(session, "ask_user"));
        rail.beforeToolCall(callback(session, "confirm_action"));
        var attempt = callback(session, "switch_intent");
        rail.beforeToolCall(attempt);
        assertThat(attempt.consumeForceFinish()).isNull();
        ToolCallInputs inputs = org.junit.jupiter.api.Assertions.assertInstanceOf(ToolCallInputs.class,
                attempt.getInputs());
        assertThat(inputs.getToolResult().toString()).contains("仅支持在 ask_user");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("ACTIVE");
        assertThat(SkillSession.load(session).orElseThrow().getOutcome()).isEmpty();
    }

    private static AgentCallbackContext callback(AgentSession session, String tool) {
        ToolCall call = ToolCall.builder().id(tool + "-call").name(tool).arguments("{}").build();
        return AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.tool(call, tool, "{}", null, null)).build();
    }
}
