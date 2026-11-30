/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Records what a member agent does into its {@link MemberActivity}: every tool call (arguments, result or error) and
 * every model reply.
 *
 * <p>The record is bound per invocation by conversation id: the caller runs the member inside
 * {@link #observe(String, MemberActivity, Supplier)}, and {@code beforeInvoke} keeps it in the callback context for
 * the rest of the invocation (not in the invoke inputs, which end up in session state a checkpointer may persist).
 * Invocations without a record are left alone.</p>
 *
 * <p>Lowest priority, so the recorded result is the text the other after-tool rails settled on (for example the JSON
 * text of {@code ToolResultJsonRail}).</p>
 *
 * @since 0.1.3
 */
public class MemberActivityRail extends AgentRail {
    /** Runs after every other rail (higher runs first). */
    public static final int PRIORITY = 0;

    /** Callback-context key of the bound record. */
    public static final String EXTRA_KEY = "_member_activity";

    private static final Map<String, MemberActivity> ACTIVE = new ConcurrentHashMap<>();

    /**
     * Creates the rail.
     */
    public MemberActivityRail() {
        setPriority(PRIORITY);
    }

    /**
     * Runs a member invocation with its record bound to the conversation id.
     *
     * @param conversationId conversation id the member is invoked with (unique per invocation)
     * @param activity record (null: run unobserved)
     * @param invocation member invocation
     * @param <T> result type
     * @return invocation result
     */
    public static <T> T observe(final String conversationId, final MemberActivity activity,
            final Supplier<T> invocation) {
        if (activity == null || conversationId == null) {
            return invocation.get();
        }
        ACTIVE.put(conversationId, activity);
        try {
            return invocation.get();
        } finally {
            ACTIVE.remove(conversationId, activity);
        }
    }

    @Override
    public void beforeInvoke(final AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof InvokeInputs inputs && inputs.getConversationId() != null) {
            MemberActivity activity = ACTIVE.get(inputs.getConversationId());
            if (activity != null) {
                ctx.getExtra().put(EXTRA_KEY, activity);
            }
        }
    }

    @Override
    public void beforeToolCall(final AgentCallbackContext ctx) {
        Optional<MemberActivity> activity = activityOf(ctx);
        if (activity.isPresent() && ctx.getInputs() instanceof ToolCallInputs inputs) {
            activity.get().toolStarted(callId(inputs).orElse(null), inputs.getToolName(), inputs.getToolArgs());
        }
    }

    @Override
    public void afterToolCall(final AgentCallbackContext ctx) {
        Optional<MemberActivity> activity = activityOf(ctx);
        if (activity.isEmpty() || !(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        if (inputs.getToolResult() instanceof ToolOutput output && !output.isSuccess()) {
            activity.get().toolFinished(callId(inputs).orElse(null), inputs.getToolName(), true,
                    String.valueOf(output.getError()));
            return;
        }
        String text = inputs.getToolMsg() instanceof ToolMessage message ? message.getContentAsString()
                : AbilityManager.buildToolMessageContent(inputs.getToolResult());
        activity.get().toolFinished(callId(inputs).orElse(null), inputs.getToolName(), false, text);
    }

    @Override
    public void onToolException(final AgentCallbackContext ctx) {
        Optional<MemberActivity> activity = activityOf(ctx);
        if (activity.isPresent() && ctx.getInputs() instanceof ToolCallInputs inputs) {
            String message = ctx.getException() == null ? "tool failed" : String.valueOf(ctx.getException()
                    .getMessage());
            activity.get().toolFinished(callId(inputs).orElse(null), inputs.getToolName(), true, message);
        }
    }

    @Override
    public void afterModelCall(final AgentCallbackContext ctx) {
        Optional<MemberActivity> activity = activityOf(ctx);
        if (activity.isPresent() && ctx.getInputs() instanceof ModelCallInputs inputs) {
            activity.get().modelResponded(inputs.getResponse() instanceof BaseMessage message
                    ? message.getContentAsString() : null);
        }
    }

    private static Optional<MemberActivity> activityOf(final AgentCallbackContext ctx) {
        return ctx.getExtra() != null && ctx.getExtra().get(EXTRA_KEY) instanceof MemberActivity activity
                ? Optional.of(activity) : Optional.empty();
    }

    private static Optional<String> callId(final ToolCallInputs inputs) {
        return inputs.getToolCall() instanceof ToolCall call ? Optional.ofNullable(call.getId()) : Optional.empty();
    }
}
