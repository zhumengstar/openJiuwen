/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.AskUserRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;

/**
 * Regression tests for ResearchAskUserRail.
 *
 * @since 0.1.1
 */
class ResearchAskUserRailTest {
    private static final String QUESTIONS = """
            {"questions":[{"header":"预算","question":"每月预算多少元？","options":[
            {"label":"4000元","description":"月预算4000元"},
            {"label":"8000元","description":"月预算8000元"}]}]}
            """;

    @Test
    void firstQuestionInterruptsWithNonEmptyNativePayload() {
        var exception = assertThrows(ToolInterruptException.class,
                () -> new ResearchAskUserRail().beforeToolCall(context(QUESTIONS, null)));
        assertThat(exception.getRequest()).isInstanceOf(AskUserRequest.class);
        assertThat(exception.getRequest().getMessage()).contains("每月预算多少元");
        assertThat(exception.getToolCall().getId()).isEqualTo("ask-1");
    }

    @Test
    void stringAnswerResumesAsNativeToolResultWithoutInterrupting() {
        var context = context(QUESTIONS, "4000元，评估36个月");
        new ResearchAskUserRail().beforeToolCall(context);
        assertThat(context.getExtra()).containsEntry("_skip_tool", true);
        assertThat(context.getExtra().toString()).contains("4000元，评估36个月");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"{}", "{\"questions\":[]}", "{\"query\":\"预算？\"}", "not-json",
            "{\"questions\":[{\"header\":\"预算\",\"question\":\"预算？\",\"options\":[]}]}",
            "{\"questions\":[{\"header\":\"预算\",\"question\":\" \"}]}"})
    void malformedQuestionReturnsRepairableError(String arguments) {
        var context = context(arguments, null);
        new ResearchAskUserRail().beforeToolCall(context);
        assertThat(context.getExtra()).containsEntry("_skip_tool", true);
        assertThat(context.getExtra().toString()).contains("ask_user 参数无效");
    }

    @Test
    void ordinaryBusinessToolsAreNotIntercepted() {
        var context = AgentCallbackContext.builder()
                .inputs(ToolCallInputs.builder().toolName("search_sources").toolArgs("{}").build()).build();
        new ResearchAskUserRail().beforeToolCall(context);
        assertThat(context.getExtra()).doesNotContainKey("_skip_tool");
    }

    private static AgentCallbackContext context(String arguments, String answer) {
        var extra = new LinkedHashMap<String, Object>();
        if (answer != null) {
            extra.put(ToolInterruptionState.RESUME_USER_INPUT_KEY, answer);
        }
        var call = ToolCall.builder().id("ask-1").name("ask_user").arguments(arguments).build();
        return AgentCallbackContext.builder()
                .inputs(ToolCallInputs.builder().toolCall(call).toolName("ask_user").toolArgs(arguments).build())
                .extra(extra).build();
    }
}
