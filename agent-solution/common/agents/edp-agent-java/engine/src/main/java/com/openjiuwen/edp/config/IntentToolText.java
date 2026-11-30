/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Stores immutable tool presentation text for one intent.
 *
 * @since 2026-09-08
 */
public record IntentToolText(String toolStart, String toolEnd, List<DescriptionKeyword> descriptionKeywords) {
    public IntentToolText {
        descriptionKeywords = List.copyOf(descriptionKeywords);
    }

    /**
     * Stores an intent keyword and its optional presentation text.
     *
     * @since 2026-09-08
     */
    public record DescriptionKeyword(String keyword, String toolStart, String toolEnd) {
    }

    static IntentToolText parse(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw invalid("intent must be an object");
        }
        List<DescriptionKeyword> keywords = new ArrayList<>();
        if (map.containsKey("description_keywords")) {
            if (!(map.get("description_keywords") instanceof List<?> items)) {
                throw invalid("description_keywords must be a list");
            }
            Set<String> seen = new HashSet<>();
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> rule) || !(rule.get("keyword") instanceof String keyword)
                        || keyword.isBlank() || !seen.add(keyword.trim())) {
                    throw invalid("keyword must be a unique nonblank string");
                }
                keywords.add(new DescriptionKeyword(keyword.trim(), text(rule, "tool_start").orElse(null),
                        text(rule, "tool_end").orElse(null)));
            }
        }
        return new IntentToolText(text(map, "tool_start").orElse(null), text(map, "tool_end").orElse(null), keywords);
    }

    /**
     * Resolves the configured text for a description and lifecycle phase.
     *
     * @param description tool description used for keyword matching
     * @param start true to resolve tool-start text, false for tool-end text
     * @return matching text or the intent-level fallback
     */
    public String resolve(String description, boolean start) {
        return resolveKeyword(description, start).orElse(start ? toolStart : toolEnd);
    }

    private Optional<String> resolveKeyword(String description, boolean start) {
        if (description == null) {
            return Optional.empty();
        }
        for (DescriptionKeyword rule : descriptionKeywords) {
            if (description.contains(rule.keyword())) {
                String selected = start ? rule.toolStart() : rule.toolEnd();
                return selected != null && !selected.isBlank() ? Optional.of(selected) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static Optional<String> text(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            return Optional.empty();
        }
        if (!(value instanceof String text)) {
            throw invalid(key + " must be a string");
        }
        return Optional.of(text);
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("EDPA-INVALID-DESCRIPTION-KEYWORD: " + reason);
    }
}
