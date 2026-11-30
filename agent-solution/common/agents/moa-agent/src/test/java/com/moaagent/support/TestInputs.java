/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.support;

import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.List;
import java.util.Map;

/**
 * Creates native callback inputs for rail tests.
 *
 * @since 0.1.0
 */
public final class TestInputs {
    private TestInputs() { }

    /**
     * Creates invoke callback inputs.
     *
     * @param query request query
     * @param conversationId conversation identifier
     * @param result invoke result
     * @return callback inputs
     */
    public static InvokeInputs invoke(Object query, String conversationId, Map<String, Object> result) {
        InvokeInputs input = new InvokeInputs();
        input.setQuery(query);
        input.setConversationId(conversationId);
        input.setResult(result);
        return input;
    }

    /**
     * Creates tool callback inputs.
     *
     * @param call tool call
     * @param name tool name
     * @param args tool arguments
     * @param result tool result
     * @param message tool message
     * @return callback inputs
     */
    public static ToolCallInputs tool(Object call, String name, Object args, Object result, Object message) {
        ToolCallInputs input = new ToolCallInputs();
        input.setToolCall(call);
        input.setToolName(name);
        input.setToolArgs(args);
        input.setToolResult(result);
        input.setToolMsg(message);
        return input;
    }

    /**
     * Creates model callback inputs.
     *
     * @param messages model messages
     * @param tools model tools
     * @param response model response
     * @return callback inputs
     */
    public static ModelCallInputs model(List<?> messages, List<?> tools, Object response) {
        ModelCallInputs input = new ModelCallInputs();
        input.setMessages(messages == null ? null : new java.util.ArrayList<>(messages));
        input.setTools(tools == null ? null : new java.util.ArrayList<>(tools));
        input.setResponse(response);
        return input;
    }
}
