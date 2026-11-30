/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import com.openjiuwen.agents.reactrails.RailPriorities;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Opt-in presentation of ToolCard properties. Register once after all blocking or
 * argument-changing before callbacks. This rail does not directly modify tool inputs or results.
 * Presentation boundaries isolate host RuntimeExceptions as required by FEAT-038.
 * Control interruptions and JVM Errors retain their original propagation semantics.
 *
 * @since 2026-09-08
 */
public final class ToolScriptRail extends AgentRail {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ToolScriptRail.class);

    /**
     * Creates a tool script rail using the configured callback priority.
     */
    public ToolScriptRail() {
        setPriority(RailPriorities.TOOL_SCRIPT_EVENT);
    }

    /**
     * Emits the configured start event before a tool call when the call is eligible.
     *
     * @param ctx callback context
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        try {
            ctx.getExtra().remove(ToolScriptKeys.ATTEMPT_STATE);
            if (Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool")) || ctx.hasForceFinishRequest()
                    || !(ctx.getInputs() instanceof ToolCallInputs inputs)
                    || ctx.getAgent() == null) {
                return;
            }
            Object ability = ctx.getAgent().getAbilityManager().get(inputs.getToolName()).orElse(null);
            if (!(ability instanceof ToolCard card)) {
                return;
            }
            String callId = (ToolCall.class.cast(inputs.getToolCall())) == null
                    ? null
                    : (ToolCall.class.cast(inputs.getToolCall())).getId();
            var snapshot = ToolScriptResolver.snapshot(card.getProperties(), inputs.getToolArgs(),
                    ctx.getRetryAttempt(), inputs.getToolName(), callId);
            if (snapshot.isPresent()) {
                ToolScriptAttemptState state = snapshot.orElseThrow();
                ctx.getExtra().put(ToolScriptKeys.ATTEMPT_STATE, state);
                emit(ctx, state, ToolScriptKeys.START, state.start());
            }
        } catch (RuntimeException error) {
            // FEAT-038 presentation boundary: finite exception lists cannot isolate arbitrary hosts.
            rethrowControlInterruption(error);
            warn(ctx, "BEFORE_CALLBACK_FAILED");
        }
    }

    /**
     * Emits the configured end event after a tool call when a matching snapshot exists.
     *
     * @param ctx callback context
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        try {
            Object stored = ctx.getExtra().remove(ToolScriptKeys.ATTEMPT_STATE);
            if (!(stored instanceof ToolScriptAttemptState state) || state.attempt() != ctx.getRetryAttempt()
                    || !(ctx.getInputs() instanceof ToolCallInputs inputs) || interrupted(ctx.getException())) {
                return;
            }
            Object result = ctx.getException() == null ? inputs.getToolResult() : Map.of();
            emit(ctx, state, ToolScriptKeys.END, ToolScriptResolver.end(state, result));
        } catch (RuntimeException error) {
            rethrowControlInterruption(error);
            warn(ctx, "AFTER_CALLBACK_FAILED");
        }
    }

    /**
     * Isolates optional diagnostic identity lookup from the tool callback.
     *
     * @param ctx callback context
     * @param category diagnostic category
     */
    private static void warn(AgentCallbackContext ctx, String category) {
        String tool = null;
        String callId = null;
        try {
            if (ctx != null && ctx.getInputs() instanceof ToolCallInputs inputs) {
                tool = inputs.getToolName();
                var call = (ToolCall.class.cast(inputs.getToolCall()));
                callId = call == null ? null : call.getId();
            }
        } catch (RuntimeException error) {
            rethrowControlInterruption(error);
        }
        warn(tool, callId, category);
    }

    static void warn(String tool, String callId, String category) {
        LOG.warn("tool={} tool_call_id={} errorCategory={}", logValue(tool), logValue(callId), category);
    }

    private static String logValue(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.substring(0, Math.min(value.length(), 128)).replaceAll("[^\\p{L}\\p{N}_.:@/-]", "_");
    }

    private static boolean interrupted(Throwable exception) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = exception; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ToolInterruptException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Preserves direct and wrapped control interruptions at presentation boundaries.
     *
     * @param error host failure
     * @throws RuntimeException the original failure when it carries a control interruption
     */
    static void rethrowControlInterruption(RuntimeException error) {
        if (interrupted(error)) {
            throw error;
        }
    }

    /**
     * Attempts one event write without retrying a failed stream.
     *
     * @param ctx callback context
     * @param state attempt snapshot
     * @param event event name
     * @param content configured presentation text
     */
    private static void emit(AgentCallbackContext ctx, ToolScriptAttemptState state, String event, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        try {
            var session = ctx.getSession();
            if (session != null) {
                session.writeStream(new OutputSchema("custom", 0,
                        ToolScriptEventBuilder.build(event, content, state, session)));
            }
        } catch (RuntimeException error) {
            rethrowControlInterruption(error);
            warn(state.tool(), state.callId(), "STREAM_WRITE_FAILED");
        }
    }
}