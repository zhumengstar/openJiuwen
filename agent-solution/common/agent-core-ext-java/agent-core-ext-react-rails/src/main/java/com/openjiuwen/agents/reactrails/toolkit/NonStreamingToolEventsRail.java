/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes tool_call / tool_result stream chunks when the agent runs without streaming.
 *
 * <p>The ReAct loop writes tool lifecycle chunks only for streaming runs. A DeepAgent resume round
 * (the answer to an interrupt: permission confirmation, ask_user) runs the inner agent synchronously,
 * so a stream consumer sees the final answer but none of the tool calls made after the resume. This
 * rail writes chunks of the same shape ({@code tool_call_id}, {@code tool_name}, {@code arguments} /
 * {@code status}, {@code result} or {@code error}) to the session stream in that case; they reach the
 * consumer together with the round's result. Streaming runs are left to the core.</p>
 *
 * <p>Lowest priority, so the result text is the one other after-tool rails settled on. A tool_result chunk is
 * written only for a call whose tool_call chunk this rail wrote: a call interrupted before it runs (permission
 * confirmation) never reaches this rail's before-tool hook, and its empty after-tool pass must not show up as an
 * orphan result; the call is written in full when it runs after the confirmation.</p>
 *
 * @since 0.1.3
 */
public class NonStreamingToolEventsRail extends AgentRail {
    /** Runs after every other after-tool rail (higher runs first). */
    public static final int PRIORITY = 0;

    /** ctx extra key: ids of the calls whose tool_call chunk this rail wrote and whose result is pending. */
    static final String WRITTEN_CALLS_KEY = "_nonstreaming_tool_calls";

    /**
     * Creates the rail.
     */
    public NonStreamingToolEventsRail() {
        setPriority(PRIORITY);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        Optional<AgentSessionApi> session = nonStreamingSession(ctx);
        if (session.isEmpty() || !(ctx.getInputs() instanceof ToolCallInputs inputs)
                || !(inputs.getToolCall() instanceof ToolCall call)) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", call.getId());
        payload.put("tool_name", call.getName());
        payload.put("arguments", call.getArguments());
        session.get().writeStream(new OutputSchema("tool_call", 0, payload));
        writtenCalls(ctx).add(String.valueOf(call.getId()));
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        Optional<AgentSessionApi> session = nonStreamingSession(ctx);
        if (session.isEmpty() || !(ctx.getInputs() instanceof ToolCallInputs inputs)
                || !(inputs.getToolCall() instanceof ToolCall call)
                || !writtenCalls(ctx).remove(String.valueOf(call.getId()))) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", call.getId());
        payload.put("tool_name", call.getName());
        if (inputs.getToolResult() instanceof ToolOutput output && !output.isSuccess()) {
            payload.put("status", "error");
            payload.put("error", output.getError());
        } else {
            payload.put("status", "completed");
            payload.put("result", inputs.getToolMsg() instanceof ToolMessage message
                    ? message.getContentAsString() : AbilityManager.buildToolMessageContent(inputs.getToolResult()));
        }
        session.get().writeStream(new OutputSchema("tool_result", 0, payload));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> writtenCalls(final AgentCallbackContext ctx) {
        return (Set<String>) ctx.getExtra().computeIfAbsent(WRITTEN_CALLS_KEY,
                ignored -> ConcurrentHashMap.newKeySet());
    }

    private static Optional<AgentSessionApi> nonStreamingSession(final AgentCallbackContext ctx) {
        return Boolean.TRUE.equals(ctx.getExtra().get("_streaming"))
                ? Optional.empty() : Optional.ofNullable(ctx.getSession());
    }
}
