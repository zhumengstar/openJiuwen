/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.symphony;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.swarm.agents.harness.common.ToolProgressContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Streaming lifecycle support for Symphony orchestration tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.rails.symphony.tool_stream_events}.
 *
 * <p>Owns Symphony-specific stream progress and completion behavior for the
 * {@code symphony_compose_graph} tool. The progress token is stashed in the
 * callback context's extra map under {@link #PROGRESS_TOKEN_KEY}.
 */
public class SymphonyToolStreamHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SymphonyToolStreamHandler.class);

    public static final String COMPOSE_TOOL_NAME = "symphony_compose_graph";

    private static final String PROGRESS_TOKEN_KEY = "_symphony_tool_progress_token";

    private static final List<String> RESULT_FIELDS = List.of(
            "graph_status",
            "graph_build",
            "direct_display",
            "continue_after_display",
            "followup_action"
    );

    /**
     * Return {@code true} when {@code toolCall} targets the Symphony compose tool.
     *
     * @param toolCall the tool call to inspect
     * @return {@code true} if the tool call is the compose tool
     */
    public static boolean matches(Object toolCall) {
        return COMPOSE_TOOL_NAME.equals(toolName(toolCall));
    }

    /**
     * Bind a Symphony-specific progress callback to the context.
     *
     * <p>The callback forwards Symphony graph events to the session's stream.
     *
     * @param ctx      the callback context (must have a non-null extra map)
     * @param session  the session to stream progress to
     * @param toolCall the tool call being executed
     */
    public void bindProgress(AgentCallbackContext ctx, AgentSessionApi session, Object toolCall) {
        if (!matches(toolCall)) {
            return;
        }
        Consumer<Void> resetHandle = ToolProgressContext.bindToolProgress(
                event -> emitProgress(session, toolCall, event)
        );
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(PROGRESS_TOKEN_KEY, resetHandle);
        }
    }

    /**
     * Reset the previously bound progress callback.
     *
     * @param ctx the callback context
     */
    @SuppressWarnings("unchecked")
    public void resetProgress(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx != null ? ctx.getExtra() : null;
        if (extra == null) {
            return;
        }
        Object handle = extra.remove(PROGRESS_TOKEN_KEY);
        if (handle instanceof Runnable) {
            ((Runnable) handle).run();
        } else if (handle instanceof Consumer) {
            ((Consumer<Void>) handle).accept(null);
        }
    }

    /**
     * Enrich the result payload with Symphony-specific result fields.
     *
     * @param toolCall  the tool call
     * @param payload   the payload to enrich (mutated in place)
     * @param rawOutput the raw tool output
     */
    public void enrichResultPayload(Object toolCall, Map<String, Object> payload, Object rawOutput) {
        if (!matches(toolCall) || !(rawOutput instanceof Map)) {
            return;
        }
        Map<?, ?> raw = (Map<?, ?>) rawOutput;
        for (String key : RESULT_FIELDS) {
            if (raw.containsKey(key)) {
                payload.put(key, raw.get(key));
            }
        }
    }

    /**
     * Request a forced finish when the tool produced a direct display result.
     *
     * @param ctx      the callback context
     * @param toolCall the tool call
     * @param result   the tool result
     */
    public void requestForceFinish(AgentCallbackContext ctx, Object toolCall, Object result) {
        if (!matches(toolCall)) {
            return;
        }
        String content = directDisplayContent(result);
        if (content.isEmpty() || continuesAfterDisplay(result)) {
            return;
        }
        // Java AgentCallbackContext does not expose request_force_finish yet.
        // TODO(agent-core-java): wire request_force_finish once available.
        LOG.debug("[SymphonyToolStreamHandler] requestForceFinish requested (content len={} bytes) — wiring pending",
                content.length());
    }

    /**
     * Extract the direct-display content from a tool result.
     *
     * @param result the tool result
     * @return the stripped content, or empty string if not a direct display
     */
    private static String directDisplayContent(Object result) {
        if (!(result instanceof Map)) {
            return "";
        }
        Map<?, ?> m = (Map<?, ?>) result;
        Object dd = m.get("direct_display");
        if (!(dd instanceof Boolean) || !(Boolean) dd) {
            return "";
        }
        Object rendered = m.get("content");
        return rendered instanceof String ? ((String) rendered).trim() : "";
    }

    /**
     * Determine whether the tool continues after displaying.
     *
     * @param result the tool result
     * @return {@code true} if the tool continues after display
     */
    private static boolean continuesAfterDisplay(Object result) {
        if (!(result instanceof Map)) {
            return false;
        }
        Object value = ((Map<?, ?>) result).get("continue_after_display");
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue() != 0;
        }
        String s = value == null ? "" : value.toString().trim().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on");
    }

    /**
     * Extract the tool name from a tool call object.
     *
     * @param toolCall the tool call
     * @return the tool name, or empty string
     */
    private static String toolName(Object toolCall) {
        if (toolCall == null) {
            return "";
        }
        if (toolCall instanceof ToolCall) {
            String name = ((ToolCall) toolCall).getName();
            return name == null ? "" : name.trim();
        }
        // Reflection fallback for non-ToolCall objects with a name field
        try {
            var f = toolCall.getClass().getDeclaredField("name");
            f.setAccessible(true);
            Object v = f.get(toolCall);
            return v == null ? "" : v.toString().trim();
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return "";
        }
    }

    /**
     * Emit a Symphony graph progress event to the session stream.
     *
     * @param session  the session to stream to
     * @param toolCall the tool call
     * @param event    the progress event
     */
    private void emitProgress(AgentSessionApi session, Object toolCall, Map<String, Object> event) {
        if (session == null || event == null) {
            return;
        }
        Object graphObj = event.get("graph");
        if (!(graphObj instanceof Map)) {
            return;
        }
        try {
            String toolName = "";
            String toolCallId = "";
            if (toolCall instanceof ToolCall) {
                ToolCall tc = (ToolCall) toolCall;
                toolName = tc.getName() == null ? "" : tc.getName();
                toolCallId = tc.getId() == null ? "" : tc.getId();
            }
            Map<String, Object> payload = new HashMap<>();
            payload.put("tool_name", toolName);
            payload.put("tool_call_id", toolCallId);
            payload.put("status", "in_progress");
            payload.put("beam_search_event", event);

            Map<String, Object> wrapper = new HashMap<>();
            wrapper.put("tool_update", payload);

            OutputSchema output = new OutputSchema("tool_update", 0, wrapper);
            session.writeStream(output);
        } catch (Exception e) {
            LOG.debug("Symphony tool progress emit failed", e);
        }
    }
}
