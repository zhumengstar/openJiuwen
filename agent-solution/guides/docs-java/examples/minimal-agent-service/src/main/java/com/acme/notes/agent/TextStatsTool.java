/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.agent;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.List;
import java.util.Map;

/**
 * A deterministic Tool with no external side effects.
 *
 * @since 2026-09-24
 */
public final class TextStatsTool extends LocalFunction {
    public TextStatsTool() {
        super(ToolCard.builder()
                        .id("text_stats")
                        .name("text_stats")
                        .description("Count characters, words, and lines in text")
                        .inputParams(Map.of(
                                "type", "object",
                                "properties", Map.of("text", Map.of(
                                        "type", "string",
                                        "description", "Text to inspect")),
                                "required", List.of("text")))
                        .build(),
                TextStatsTool::execute);
    }

    static Map<String, Object> execute(Map<String, Object> inputs) {
        String text = String.valueOf(inputs.getOrDefault("text", ""));
        long characterCount = text.codePointCount(0, text.length());
        long wordCount = text.isBlank() ? 0 : text.trim().split("\\s+").length;
        long lineCount = text.isEmpty() ? 0 : text.lines().count();
        return Map.of(
                "characters", characterCount,
                "words", wordCount,
                "lines", lineCount);
    }
}
