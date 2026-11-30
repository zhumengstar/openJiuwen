/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.TreeSet;

/**
 * Turns a call to an unmounted tool name into a tool error the model can correct, instead of a failed task (the core
 * throws "Ability not found in resource_mgr"; models following prompt text or old habits, e.g. think or finish, hit
 * this often). For a name unknown to the agent's ability manager and the resource manager, the core skip marker
 * ({@code _skip_tool} in ctx.extra, read by AbilityManager) is set and a tool message is written, so the loop simply
 * continues.
 *
 * <p>Runs ahead of the core permission rail (90), so an unknown name never becomes a permission confirmation.</p>
 *
 * @since 0.1.3
 */
public class UnknownToolRail extends AgentRail {
    /** Callback priority (higher runs first). */
    public static final int PRIORITY = 96;

    /** Core skip marker key (read by AbilityManager.executeAfterBeforeToolCall). */
    static final String SKIP_TOOL_KEY = "_skip_tool";

    private static final Logger LOGGER = LoggerFactory.getLogger(UnknownToolRail.class);

    private static final int MAX_LISTED_TOOLS = 60;

    private final boolean isMountedOnly;

    /**
     * Creates the rail (a tool registered in the process resource manager counts as known).
     */
    public UnknownToolRail() {
        this(false);
    }

    /**
     * Creates the rail.
     *
     * @param isMountedOnly true: only tools mounted on this agent count as known (sub-agents that must not
     *     reach tools registered for other agents)
     */
    public UnknownToolRail(final boolean isMountedOnly) {
        this.isMountedOnly = isMountedOnly;
        setPriority(PRIORITY);
    }

    /**
     * Before a tool call: an unknown tool name gets a tool error and the execution is skipped.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        Optional<String> message = unknownToolMessage(ctx.getAgent(), inputs.getToolName(), isMountedOnly);
        if (message.isEmpty()) {
            return;
        }
        LOGGER.info("unknown tool call rejected tool={}", inputs.getToolName());
        String callId = inputs.getToolCall() instanceof ToolCall toolCall ? toolCall.getId() : null;
        ctx.getExtra().put(SKIP_TOOL_KEY, true);
        inputs.setToolResult(message.orElseThrow());
        inputs.setToolMsg(new ToolMessage(message.orElseThrow(), callId, inputs.getToolName()));
    }

    /**
     * Tool error text for a tool name that is not mounted (shared with permission hosts).
     *
     * @param agent current agent (null: no judgement)
     * @param toolName tool name the model called
     * @return error text for an unknown name; empty when known or undecidable
     */
    public static Optional<String> unknownToolMessage(final BaseAgent agent, final String toolName) {
        return unknownToolMessage(agent, toolName, false);
    }

    private static Optional<String> unknownToolMessage(final BaseAgent agent, final String toolName,
            final boolean isMountedOnly) {
        if (agent == null || toolName == null || toolName.isBlank()
                || agent.getAbilityManager().get(toolName).isPresent()
                || !isMountedOnly && Runner.resourceMgr().getTool(toolName) != null) {
            return Optional.empty();
        }
        TreeSet<String> names = new TreeSet<>(agent.getAbilityManager().getTools().keySet());
        StringBuilder listed = new StringBuilder();
        int count = 0;
        for (String name : names) {
            if (count++ >= MAX_LISTED_TOOLS) {
                listed.append(", ...");
                break;
            }
            listed.append(listed.length() == 0 ? "" : ", ").append(name);
        }
        return Optional.of("Unknown tool: " + toolName + ". It is not available in this session; "
                + "do not call it again. Available tools: " + listed);
    }
}
