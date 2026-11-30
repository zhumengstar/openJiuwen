/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * ToolMessageOrderRail: results of parallel calls follow the call order in the request.
 */
class ToolMessageOrderRailTest {
    @Test
    void toolMessagesFollowToolCallOrder() {
        AssistantMessage assistant = assistant("call_a", "call_b");
        ToolMessage resultB = new ToolMessage("B", "call_b", "bash");
        ToolMessage resultA = new ToolMessage("A", "call_a", "bash");
        UserMessage steering = new UserMessage("[STEERING] more");
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(new ArrayList<>(List.of(new UserMessage("q"), assistant, resultB, resultA, steering)));

        new ToolMessageOrderRail().beforeModelCall(AgentCallbackContext.builder().inputs(inputs)
                .extra(new HashMap<>()).build());

        assertThat(inputs.getMessages()).containsExactly(inputs.getMessages().get(0), assistant, resultA, resultB,
                steering);
    }

    @Test
    void alreadyOrderedOrUnknownIdsLeftAlone() {
        AssistantMessage assistant = assistant("call_a", "call_b");
        ToolMessage resultA = new ToolMessage("A", "call_a", "bash");
        ToolMessage resultB = new ToolMessage("B", "call_b", "bash");
        ToolMessage stray = new ToolMessage("X", "call_x", "bash");

        List<Object> ordered = List.of(assistant, resultA, resultB);
        assertThat(ToolMessageOrderRail.reorder(ordered)).isSameAs(ordered);
        assertThat(ToolMessageOrderRail.reorder(List.of(assistant, stray, resultB, resultA)))
                .containsExactly(assistant, resultA, resultB, stray);
    }

    private static AssistantMessage assistant(final String... ids) {
        List<ToolCall> calls = new ArrayList<>();
        for (String id : ids) {
            ToolCall call = new ToolCall();
            call.setId(id);
            call.setName("bash");
            calls.add(call);
        }
        AssistantMessage message = new AssistantMessage("");
        message.setToolCalls(calls);
        return message;
    }
}
