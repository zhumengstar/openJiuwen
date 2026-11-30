/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.AskUserRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;

/**
 * Keep the native continuation protocol, but never suspend on an empty/malformed question.
 *
 * @since 0.1.1
 */
public class ResearchAskUserRail extends AskUserRail {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        if (!hasUsableQuestions(toolCall)) {
            // Returning a tool error lets the model repair its arguments in this turn.
            // The built-in rail otherwise accepts {} and exposes an unanswerable, empty interrupt.
            return reject("ask_user 参数无效：questions 必须是非空数组，每项必须包含非空 question 和 header，"
                    + "以及2-4个带 label、description 的 options。请按工具契约重新调用，不要提交空问题。"
                    + (userInput instanceof String answer && !answer.isBlank() ? " 用户已补充：" + answer : ""));
        }
        return super.resolveInterrupt(context, toolCall, userInput);
    }

    private static boolean hasUsableQuestions(ToolCall call) {
        if (call == null || call.getArguments() == null || call.getArguments().isBlank()) {
            return false;
        }
        try {
            JsonNode arguments = MAPPER.readTree(call.getArguments());
            if (arguments == null) {
                return false;
            }
            JsonNode questions = arguments.path("questions");
            if (!questions.isArray() || questions.isEmpty()) {
                return false;
            }
            for (JsonNode question : questions) {
                if (!hasText(question, "question") || !hasText(question, "header")) {
                    return false;
                }
                JsonNode options = question.path("options");
                if (!options.isArray() || options.size() < 2 || options.size() > 4) {
                    return false;
                }
                for (JsonNode option : options) {
                    if (!hasText(option, "label") || !hasText(option, "description")) {
                        return false;
                    }
                }
            }
            return true;
        } catch (JsonProcessingException exception) {
            return false;
        }
    }

    private static boolean hasText(JsonNode node, String field) {
        return node.path(field).isTextual() && !node.path(field).asText().isBlank();
    }
}
