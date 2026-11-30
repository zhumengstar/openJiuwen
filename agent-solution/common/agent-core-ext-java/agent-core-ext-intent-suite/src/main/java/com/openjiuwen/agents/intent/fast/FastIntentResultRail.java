/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Handles only a recorded fast ToolCall; ordinary slow-path results are untouched.
 *
 * @since 0.1.1
 */
public final class FastIntentResultRail extends AgentRail {
    /**
     * Callback order used by this fast-intent Rail.
     */
    public static final int PRIORITY = 120;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FastIntentResultRail.class);

    private final String prefix;

    public FastIntentResultRail(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public int getPriority() {
        return PRIORITY;
    }

    @Override
    public void afterToolCall(AgentCallbackContext context) {
        Optional<FastIntentInvocationState> invocationState = FastIntentInvocationState.from(context);
        if (invocationState.isEmpty() || !(context.getInputs() instanceof ToolCallInputs inputs)
                || (ToolCall.class.cast(inputs.getToolCall())) == null) {
            return;
        }
        FastIntentInvocationState state = invocationState.orElseThrow();
        if (!state.owns((ToolCall.class.cast(inputs.getToolCall())).getId())
                || !(ToolCall.class.cast(inputs.getToolCall())).getId().startsWith(prefix)) {
            return;
        }
        FastIntentResultClassifier.Kind classification = FastIntentResultClassifier.classify(context, inputs, state);
        LOG.info("Fast intent result toolCallId={} classification={} kind={}",
                (ToolCall.class.cast(inputs.getToolCall())).getId(), classification, state.kind());
        switch (classification) {
            case CONTROL -> {
                try {
                    state.reclassify();
                } catch (IllegalStateException exception) {
                    context.requestForceFinish(failure(exception.getMessage()));
                }
            }
            case COMPLETE -> {
                context.requestForceFinish(answer(inputs.getToolResult()));
                state.completed();
            }
            case FAILURE, INCOMPLETE -> {
                // Existing failure and interrupt Rails own these outcomes.
                return;
            }
        }
    }

    static Map<String, Object> answer(Object result) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("output", result == null ? "" : String.valueOf(result));
        answer.put("result_type", "answer");
        answer.put("result", result);
        return answer;
    }

    static Map<String, Object> failure(String code) {
        return Map.of("output", code, "result_type", "error", "code", code, "ok", false);
    }
}
