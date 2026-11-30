/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.HashMap;

/**
 * 测试夹具：工具调用的回调上下文（调用 id 为 {@link #CALL_ID}，extra 为空的可变 Map）。
 */
final class ToolCallContexts {
    static final String CALL_ID = "call_1";

    private ToolCallContexts() {
    }

    // agent、session、arguments 为 null 时不设
    static AgentCallbackContext toolCall(final ReActAgent agent, final AgentSessionApi session, final String toolName,
            final String arguments) {
        ToolCall call = new ToolCall();
        call.setId(CALL_ID);
        call.setName(toolName);
        if (arguments != null) {
            call.setArguments(arguments);
        }
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(call);
        inputs.setToolName(toolName);
        return AgentCallbackContext.builder().agent(agent).session(session).inputs(inputs).extra(new HashMap<>())
                .build();
    }
}
