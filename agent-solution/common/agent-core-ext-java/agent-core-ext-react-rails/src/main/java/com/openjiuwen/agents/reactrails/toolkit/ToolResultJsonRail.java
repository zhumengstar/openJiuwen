/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Hands tool results to the model (and to tool_result stream chunks) as JSON text.
 *
 * <p>When the core builds the tool message ({@link AbilityManager#buildToolMessageContent}) it uses
 * only {@code data.content} when present, and otherwise the Java toString of the ToolOutput —
 * {@code ToolOutput(success=true, data={k=v, ...})}. Map/List toString is not JSON; values containing
 * commas, equals signs or braces become ambiguous to the model. After the call this rail rewrites a
 * successful result to {@code {content: <JSON text>}}. Left untouched: failures (the core sends the
 * error text), data that already has a content key, a tool message another rail already rewrote, and
 * data that cannot be serialized.</p>
 *
 * <p>Lowest priority, so other after-tool rails still see the original structure.</p>
 *
 * @since 0.1.3
 */
public class ToolResultJsonRail extends AgentRail {
    /** Runs last (higher runs first). */
    public static final int PRIORITY = 1;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Creates the rail.
     */
    public ToolResultJsonRail() {
        setPriority(PRIORITY);
    }

    /**
     * After a tool call: successful results are rewritten as JSON text.
     *
     * @param ctx callback context
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            rewrite(inputs);
        }
    }

    static void rewrite(final ToolCallInputs inputs) {
        if (!(inputs.getToolResult() instanceof ToolOutput output) || !output.isSuccess()) {
            return;
        }
        Object data = output.getData();
        if (data == null || data instanceof Map<?, ?> map && map.containsKey("content")) {
            return;
        }
        if (!(inputs.getToolMsg() instanceof ToolMessage message)
                || !Objects.equals(message.getContentAsString(), AbilityManager.buildToolMessageContent(output))) {
            return;
        }
        Optional<String> text = render(data);
        if (text.isEmpty()) {
            return;
        }
        inputs.setToolResult(ToolOutput.builder().success(true).data(Map.of("content", text.get())).build());
        inputs.setToolMsg(new ToolMessage(text.get(), message.getToolCallId(), message.getName()));
    }

    static Optional<String> render(final Object data) {
        if (data instanceof String text) {
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        }
        try {
            return Optional.of(JSON.writeValueAsString(data));
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }
}
