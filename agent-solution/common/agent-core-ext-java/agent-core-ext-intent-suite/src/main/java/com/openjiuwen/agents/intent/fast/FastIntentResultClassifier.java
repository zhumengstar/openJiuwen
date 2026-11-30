/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.Map;

/**
 * Classifies final results without knowing customer control protocols.
 */
final class FastIntentResultClassifier {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FastIntentResultClassifier() {
    }

    static Kind classify(AgentCallbackContext context, ToolCallInputs inputs, FastIntentInvocationState state) {
        Object value = inputs.getToolResult();
        if (context.getException() != null || context.hasForceFinishRequest() || value == null
                || value instanceof Throwable) {
            return Kind.INCOMPLETE;
        }
        if (state.isControl(value)) {
            return Kind.CONTROL;
        }
        Object decoded = value;
        if (value instanceof String json) {
            try {
                decoded = MAPPER.readValue(json, Object.class);
            } catch (JsonProcessingException ignored) {
                decoded = value;
            }
        }
        if (decoded instanceof Map<?, ?> map) {
            if (isFalse(map.get("ok"))) {
                return Kind.FAILURE;
            }
            if (map.get("_interrupt") != null || "interrupt".equals(map.get("result_type"))
                    || "__interaction__".equals(map.get("type"))
                    || com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERACTION
                            .equals(map.get("type"))) {
                return Kind.INCOMPLETE;
            }
        }
        return Kind.COMPLETE;
    }

    private static boolean isFalse(Object value) {
        return Boolean.FALSE.equals(value) || value instanceof String text && "false".equalsIgnoreCase(text.trim());
    }

    enum Kind {
        INCOMPLETE,
        FAILURE,
        CONTROL,
        COMPLETE
    }
}
