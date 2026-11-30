/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Enforces progressive tool disclosure on the model request and on tool calls.
 *
 * <p>Filters ModelCallInputs directly (core's ProgressiveToolRail filters through a callback adapter whose result
 * never reaches ModelCallInputs): a tool is visible when it is in the baseline set (meta tools and the always-visible
 * list) or in the session's loaded set (a session state list written by the host's load tool). A call to a mounted
 * tool outside that set gets a tool error telling the model to load it first, with the core skip marker set so the
 * call never becomes a permission confirmation.</p>
 *
 * <p>The names offered to the model before this rail's own filtering (other rails, e.g. a knowledge-base or
 * web-access gate, may have dropped some already) are kept in session state under {@link #CANDIDATES_KEY},
 * so the host's search tool can leave out tools this session cannot use anyway.</p>
 *
 * @since 0.1.3
 */
public class ProgressiveVisibilityRail extends AgentRail {
    /** Callback priority (higher runs first): after UnknownToolRail (96), ahead of the permission rail (90). */
    public static final int PRIORITY = 94;

    /** Session state key: tool names offered to the model before this rail's filtering (list of strings). */
    public static final String CANDIDATES_KEY = "__progressive_candidate_tool_names__";

    private static final Logger LOGGER = LoggerFactory.getLogger(ProgressiveVisibilityRail.class);

    private final Set<String> baseline;

    private final String stateKey;

    private final String loadToolName;

    /**
     * Creates the rail.
     *
     * @param baseline tool names that are always visible (meta tools included)
     * @param stateKey session state key holding the loaded tool names (a list of strings)
     * @param loadToolName name of the load tool, used in the error text
     */
    public ProgressiveVisibilityRail(final Set<String> baseline, final String stateKey, final String loadToolName) {
        this.baseline = Set.copyOf(baseline);
        this.stateKey = stateKey;
        this.loadToolName = loadToolName;
        setPriority(PRIORITY);
    }

    /**
     * Before a model call: drops tools that are neither baseline nor loaded in this session.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs) || inputs.getTools() == null) {
            return;
        }
        Set<String> visible = visible(ctx.getSession());
        List<ToolInfo> offered = inputs.getTools().stream().map(ToolInfo.class::cast).toList();
        if (ctx.getSession() != null) {
            ctx.getSession().updateState(Map.of(CANDIDATES_KEY, offered.stream().map(ToolInfo::getName).toList()));
        }
        List<ToolInfo> filtered = offered.stream().filter(tool -> visible.contains(tool.getName())).toList();
        if (filtered.size() != inputs.getTools().size()) {
            inputs.setTools(new ArrayList<>(filtered));
        }
    }

    /**
     * Before a tool call: a mounted tool that is not loaded gets a tool error and the execution is skipped
     * (unknown names are left to UnknownToolRail).
     *
     * @param ctx callback context
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String name = inputs.getToolName();
        if (name == null || ctx.getAgent() == null || ctx.getAgent().getAbilityManager().get(name).isEmpty()
                || visible(ctx.getSession()).contains(name)) {
            return;
        }
        String message = "Tool " + name + " is not loaded in this session. Call " + loadToolName
                + " with names=[\"" + name + "\"] first, then call it again.";
        LOGGER.info("progressive tools: rejected unloaded tool {}", name);
        ctx.getExtra().put(UnknownToolRail.SKIP_TOOL_KEY, true);
        inputs.setToolResult(message);
        inputs.setToolMsg(new ToolMessage(message,
                inputs.getToolCall() instanceof ToolCall call ? call.getId() : null, name));
    }

    /**
     * Visible tool names for a session: baseline plus the loaded list in session state.
     *
     * @param session current session (null: baseline only)
     * @return visible tool names
     */
    Set<String> visible(final AgentSessionApi session) {
        Set<String> names = new LinkedHashSet<>(baseline);
        if (session != null && session.getState(stateKey) instanceof List<?> loaded) {
            loaded.forEach(item -> names.add(String.valueOf(item)));
        }
        return names;
    }
}
