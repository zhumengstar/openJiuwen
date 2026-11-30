/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Puts the tool messages that answer one assistant turn back into the order of its tool calls.
 *
 * <p>The core appends tool messages in completion order, so with parallel calls that need a permission confirmation
 * the request can carry results in a different order than the calls; some OpenAI-compatible models pair results by
 * position rather than by tool_call_id and read each result as the other call's. Before each model call this rail
 * reorders every run of tool messages that directly follows an assistant message with tool calls; ids it does not
 * know keep their relative order at the end. The stored context is not changed.</p>
 *
 * @since 0.1.3
 */
public class ToolMessageOrderRail extends AgentRail {
    /** Callback priority (higher runs first): late, after rails that add messages. */
    public static final int PRIORITY = 10;

    private static final Logger LOGGER = LoggerFactory.getLogger(ToolMessageOrderRail.class);

    /**
     * Creates the rail.
     */
    public ToolMessageOrderRail() {
        setPriority(PRIORITY);
    }

    /**
     * Before a model call: reorders tool-message runs to follow their assistant message's tool calls.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs) || inputs.getMessages() == null) {
            return;
        }
        List<Object> reordered = reorder(inputs.getMessages());
        if (reordered != inputs.getMessages()) {
            inputs.setMessages(reordered);
        }
    }

    /**
     * Reorders tool-message runs.
     *
     * @param messages request messages
     * @return reordered copy, or {@code messages} itself when the order is already right
     */
    static List<Object> reorder(final List<Object> messages) {
        List<Object> result = new ArrayList<>(messages);
        boolean isChanged = false;
        for (int i = 0; i < result.size(); i++) {
            if (!(result.get(i) instanceof AssistantMessage assistant) || assistant.getToolCalls() == null
                    || assistant.getToolCalls().size() < 2) {
                continue;
            }
            List<String> ids = assistant.getToolCalls().stream().map(ToolCall::getId).toList();
            int end = i + 1;
            List<ToolMessage> run = new ArrayList<>();
            while (end < result.size() && result.get(end) instanceof ToolMessage toolMessage) {
                run.add(toolMessage);
                end++;
            }
            List<ToolMessage> sorted = new ArrayList<>(run);
            sorted.sort(Comparator.comparingInt(message -> position(ids, message)));
            if (!sorted.equals(run)) {
                for (int k = 0; k < sorted.size(); k++) {
                    result.set(i + 1 + k, sorted.get(k));
                }
                isChanged = true;
            }
            i = end - 1;
        }
        if (!isChanged) {
            return messages;
        }
        LOGGER.info("tool messages reordered to follow the tool call order");
        return result;
    }

    private static int position(final List<String> ids, final ToolMessage message) {
        int index = ids.indexOf(message.getToolCallId());
        return index < 0 ? Integer.MAX_VALUE : index;
    }
}
