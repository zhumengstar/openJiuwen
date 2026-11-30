/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Bounded, source-only fallback. Each section has its own quota; no assistant prose is promoted to fact.
 *
 * @since 2026-10-19
 */
final class ExtractiveSummary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> FILE_FIELDS = List.of("path", "file_path", "filePath", "file");
    private static final List<String> QUERY_FIELDS = List.of("query", "search", "search_query", "pattern");

    private final Excerpts users = new Excerpts("用户请求", 10, 200);
    private final Excerpts tools = new Excerpts("已用工具", 8, 128);
    private final Excerpts files = new Excerpts("相关文件", 20, 200);
    private final Excerpts queries = new Excerpts("搜索词", 15, 200);
    private final Excerpts results = new Excerpts("关键发现（工具原文摘录）", 5, 80);

    private ExtractiveSummary() {
    }

    static String from(List<BaseMessage> messages) {
        ExtractiveSummary summary = new ExtractiveSummary();
        messages.forEach(summary::collect);
        return Stream.of(summary.users, summary.tools, summary.files, summary.queries, summary.results)
                .map(Excerpts::render).collect(Collectors.joining("\n"));
    }

    private void collect(BaseMessage message) {
        if ("user".equals(message.getRole())) {
            users.include(message.getContentAsString());
        }
        if (message instanceof ToolMessage) {
            results.include(message.getContentAsString());
        }
        if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null) {
            assistant.getToolCalls().forEach(call -> {
                tools.include(call.getName());
                collectArguments(call.getArguments());
            });
        }
    }

    private void collectArguments(String arguments) {
        try {
            JsonNode parameters = JSON.readTree(arguments);
            if (parameters != null) {
                includeFields(parameters, FILE_FIELDS, files);
                includeFields(parameters, QUERY_FIELDS, queries);
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Unparseable arguments provide no keyed facts; never guess values from JSON fragments.
        }
    }

    private static void includeFields(JsonNode parameters, List<String> names, Excerpts destination) {
        for (String name : names) {
            for (JsonNode value : parameters.findValues(name)) {
                if (value.isTextual()) {
                    destination.include(value.textValue());
                }
            }
        }
    }

    private static final class Excerpts {
        private final String label;
        private final int maxEntries;
        private final int maxCodePoints;
        private final Set<String> entries = new LinkedHashSet<>();

        Excerpts(String label, int maxEntries, int maxCodePoints) {
            this.label = label;
            this.maxEntries = maxEntries;
            this.maxCodePoints = maxCodePoints;
        }

        void include(String value) {
            if (value == null || value.isBlank() || entries.size() == maxEntries) {
                return;
            }
            // A supplementary character occupies two UTF-16 units, but must remain one excerpt character.
            int end = value.offsetByCodePoints(0, Math.min(maxCodePoints, value.codePointCount(0, value.length())));
            entries.add(end == value.length() ? value : value.substring(0, end) + "…");
        }

        String render() {
            return label + "：\n" + String.join("\n", entries);
        }
    }
}
