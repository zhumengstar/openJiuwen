/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link AskUserRail} that also accepts the legacy single-question arguments.
 *
 * <p>The core rail reads only {@code questions[]}. A model that still uses the older shape
 * ({@code question} plus a string array {@code options}) produces an interrupt with no question
 * text: the client shows nothing and the task ends with empty output. Before the interrupt decision
 * this rail rewrites the legacy shape to {@code questions[]}. The rail id stays the core class name,
 * so resumed answers find their state.</p>
 *
 * @since 0.1.3
 */
public class AskUserArgsNormalizingRail extends AskUserRail {
    private static final String ASK_USER = "ask_user";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public void beforeToolCall(final AgentCallbackContext context) {
        if (context.getInputs() instanceof ToolCallInputs inputs && inputs.getToolCall() instanceof ToolCall call
                && ASK_USER.equals(call.getName())) {
            normalizeLegacyArgs(call.getArguments()).ifPresent(call::setArguments);
        }
        super.beforeToolCall(context);
    }

    @Override
    protected String railId() {
        return AskUserRail.class.getName();
    }

    /**
     * Rewrites legacy single-question arguments to {@code questions[]}.
     *
     * @param arguments tool call arguments (JSON text)
     * @return rewritten JSON; empty when already in {@code questions[]} form or not legacy
     */
    public static Optional<String> normalizeLegacyArgs(final String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<?, ?> args = JSON.readValue(arguments, Map.class);
            if (args.get("questions") instanceof List<?> || !(args.get("question") instanceof String text)
                    || text.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> question = new LinkedHashMap<>();
            question.put("question", text);
            if (args.get("header") instanceof String header && !header.isBlank()) {
                question.put("header", header);
            }
            if (args.get("options") instanceof List<?> options) {
                question.put("options", options.stream()
                        .map(option -> option instanceof Map<?, ?> map ? map : Map.of("label", String.valueOf(option)))
                        .toList());
            }
            return Optional.of(JSON.writeValueAsString(Map.of("questions", List.of(question))));
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }
}
