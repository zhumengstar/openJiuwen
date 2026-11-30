/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.replan;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.observability.ObservingRail;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ReplanRail 承重测试 — mock context 证 replan 计数 + 超限 escalate 控制流。
 * mutation-RED: strip replanCount++ → count永远 0 →永不 forceFinish → RED。
 */
class ReplanRailTest {
    @Test
    void underLimitReplanAllowedNoForceFinish() {
        ReplanRail rail = new ReplanRail(2);
        AgentCallbackContext ctx = ctxWithReplanToolCall();

        // First __replan__ call (count=1, under limit=2)
        rail.afterModelCall(ctx);

        assertThat(rail.replanCount(ctx)).isEqualTo(1);
        // mutation-RED: strip replanCount++ → count永远 0 → RED
    }

    @Test
    void atLimitStillAllowedNoForceFinish() {
        ReplanRail rail = new ReplanRail(2);
        AgentCallbackContext ctx = ctxWithReplanToolCall();

        rail.afterModelCall(ctx); // count=1
        rail.afterModelCall(ctx); // count=2 (== max, still allowed — > is the trigger)

        assertThat(rail.replanCount(ctx)).isEqualTo(2);
        // IFF: count==max → allow (not escalate). Only count>max → escalate.
    }

    @Test
    void overLimitEscalatesForceFinish() {
        ReplanRail rail = new ReplanRail(2);
        AgentCallbackContext ctx = ctxWithReplanToolCall();

        rail.afterModelCall(ctx);
        rail.afterModelCall(ctx);
        rail.afterModelCall(ctx);

        assertThat(rail.replanCount(ctx)).isEqualTo(3);
        assertThat(ctx.hasForceFinishRequest()).as("count>max must fire requestForceFinish(degraded)").isTrue();
        Map<String, Object> degraded = ctx.getForceFinishRequest().getResult();
        assertThat(degraded).as("degraded result must explicitly mark criteria_verified=false (attribution invariant)")
                .containsEntry(ObservingRail.VERIFIED_KEY, false);
        // mutation-RED: strip VERIFIED_KEY=false put → key absent → containsEntry RED
    }

    @Test
    void noReplanToolCallNoCounting() {
        ReplanRail rail = new ReplanRail(2);
        AgentCallbackContext ctx = ctxWithNormalAnswer();

        rail.afterModelCall(ctx); // final answer, no tool calls

        assertThat(rail.replanCount(ctx)).isEqualTo(0);
    }

    @Test
    void replanBudgetDoesNotCrossInvocationContexts() {
        ReplanRail rail = new ReplanRail(1);
        AgentCallbackContext firstInvocation = ctxWithReplanToolCall();
        AgentCallbackContext secondInvocation = ctxWithReplanToolCall();

        rail.afterModelCall(firstInvocation);
        rail.afterModelCall(secondInvocation);

        assertThat(secondInvocation.hasForceFinishRequest())
                .as("a fresh invocation must start with a fresh replan budget").isFalse();
    }

    private static AgentCallbackContext ctxWithReplanToolCall() {
        ToolCall replanCall = new ToolCall();
        replanCall.setId("call-1");
        replanCall.setName(ReplanTool.TOOL_NAME);
        replanCall.setArguments("{\"replan_reason\":\"wrong direction\"}");

        AssistantMessage msg = new AssistantMessage();
        msg.setToolCalls(List.of(replanCall));

        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setResponse(msg);

        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs).build();
    }

    private static AgentCallbackContext ctxWithNormalAnswer() {
        AssistantMessage msg = new AssistantMessage("final answer, no tools");
        // toolCalls defaults to null/empty → isFinalAnswer

        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setResponse(msg);

        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs).build();
    }
}