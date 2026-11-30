/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static com.openjiuwen.agents.orchestration.JsonValues.asList;
import static com.openjiuwen.agents.orchestration.JsonValues.map;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MemberActivityRail：按会话 id 绑定记录，记下成员的工具调用、结果、失败与模型回复；未绑定的调用不受影响。
 */
class MemberActivityRailTest {
    private final MemberActivityRail rail = new MemberActivityRail();

    @Test
    void observedInvocationRecordsToolCallsResultsAndReplies() {
        MemberActivity activity = new MemberActivity("s1", "tech", "", null);
        activity.begin("goal", List.of());
        // core 一次调用只有一个回调上下文，各事件换的是 inputs
        AgentCallbackContext ctx = context(invokeInputs("conv-1"), new HashMap<>());

        MemberActivityRail.observe("conv-1", activity, () -> {
            rail.beforeInvoke(ctx);
            ToolCallInputs ok = toolInputs("call-1", "kb_search", "{\"query\":\"q\"}");
            ctx.setInputs(ok);
            rail.beforeToolCall(ctx);
            ok.setToolMsg(new ToolMessage("{\"hits\":2}", "call-1", "kb_search"));
            rail.afterToolCall(ctx);
            ToolCallInputs failed = toolInputs("call-2", "web_search", "{}");
            ctx.setInputs(failed);
            rail.beforeToolCall(ctx);
            failed.setToolResult(ToolOutput.builder().success(false).error("network off").build());
            rail.afterToolCall(ctx);
            ModelCallInputs model = new ModelCallInputs();
            model.setResponse(new AssistantMessage("两条资料"));
            ctx.setInputs(model);
            rail.afterModelCall(ctx);
            return Boolean.TRUE;
        });

        Map<String, Object> snapshot = activity.snapshot();
        List<?> calls = asList(snapshot.get("tool_calls"));
        assertThat(calls).hasSize(2);
        assertThat(map(calls.get(0))).containsEntry("tool", "kb_search").containsEntry("status", "completed")
                .containsEntry("result", "{\"hits\":2}");
        assertThat(map(calls.get(1))).containsEntry("tool", "web_search").containsEntry("status", "error")
                .containsEntry("result", "network off");
        assertThat(snapshot).containsEntry("model_calls", 1);
    }

    @Test
    void invocationWithoutRecordIsIgnoredAndBindingEnds() {
        MemberActivity activity = new MemberActivity("s1", "tech", "", null);
        AgentCallbackContext ctx = context(invokeInputs("conv-2"), new HashMap<>());

        MemberActivityRail.observe("conv-2", activity, () -> "done");
        rail.beforeInvoke(ctx);
        ctx.setInputs(toolInputs("call-1", "grep", "{}"));
        rail.beforeToolCall(ctx);

        assertThat(ctx.getExtra()).doesNotContainKey(MemberActivityRail.EXTRA_KEY);
        assertThat(activity.snapshot()).containsEntry("tool_call_count", 0);
        assertThat(MemberActivityRail.observe("conv-3", null, () -> "plain")).isEqualTo("plain");
    }

    private static AgentCallbackContext context(final Object inputs, final Map<String, Object> extra) {
        return AgentCallbackContext.builder().inputs(inputs).extra(extra).build();
    }

    private static InvokeInputs invokeInputs(final String conversationId) {
        InvokeInputs inputs = new InvokeInputs();
        inputs.setConversationId(conversationId);
        return inputs;
    }

    private static ToolCallInputs toolInputs(final String callId, final String tool, final String args) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(new ToolCall(callId, "function", tool, args, 0));
        inputs.setToolName(tool);
        inputs.setToolArgs(args);
        return inputs;
    }
}
