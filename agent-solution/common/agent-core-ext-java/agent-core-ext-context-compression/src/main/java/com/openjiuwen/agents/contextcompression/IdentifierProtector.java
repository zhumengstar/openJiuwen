/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.context.schema.OffloadMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Exact values only: prioritization never normalizes an address or truncates its characters.
 *
 * @since 2026-10-15
 */
final class IdentifierProtector {
    private static final String BLOCK_START = "<preserved_identifiers>\n";
    private static final String BLOCK_END = "\n</preserved_identifiers>";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern OFFLOAD = Pattern.compile("\\[\\[OFFLOAD:[^\\r\\n\\[\\]]*\\]\\]");
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"'`]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH = Pattern
            .compile("(?<![\\w:/])(?:[A-Za-z]:[\\\\/]|\\.{0,2}/)[^\\s<>\"'`,;{}\\[\\]()]+");
    private static final Pattern PATH_TOKEN = Pattern.compile("[\\p{L}\\p{N}_@./\\\\-]++");
    private static final Pattern RELATIVE_PATH = Pattern.compile(
            "(?:[\\p{L}\\p{N}_@.-]++[/\\\\])++[\\p{L}\\p{N}_@.-]++|[\\p{L}\\p{N}_@-]++\\.[A-Za-z][A-Za-z0-9]{0,15}");
    private static final Pattern ANCHOR = Pattern.compile("\\b(?:doc|page)_[A-Za-z0-9_-]+\\b");
    private static final Pattern UUID = Pattern
            .compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Set<String> ID_KEYS = Set.of("document_id", "doc_id", "page_id");
    private static final Set<String> PATH_KEYS = Set.of("path", "file_path", "filepath", "file");

    Selection select(List<BaseMessage> messages, int limit) {
        Map<String, Integer> values = new HashMap<>();
        for (BaseMessage message : messages) {
            scan(message.getContentAsString(), values);
            if (message instanceof OffloadMessage offload) {
                preserveOffload(offload, message.getContentAsString(), values);
            }
            if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null) {
                assistant.getToolCalls().forEach(call -> scan(call.getArguments(), values));
            }
            scanJson(JSON.valueToTree(message.getMetadata()), values);
        }
        List<String> ordered = values.keySet().stream()
                .sorted(Comparator.comparingInt((String value) -> values.get(value)).thenComparing(value -> value))
                .toList();
        return new Selection(List.copyOf(ordered.subList(0, Math.min(limit, ordered.size()))),
                Math.max(0, ordered.size() - limit));
    }

    private static void preserveOffload(OffloadMessage offload, String content, Map<String, Integer> values) {
        String handle = offload.getOffloadHandle();
        String type = offload.getOffloadType();
        if (handle == null || handle.isBlank() || type == null || type.isBlank()) {
            return;
        }
        // Prefer an existing complete marker; otherwise keep one unambiguous, JSON-encoded lookup tuple.
        String prefix = "[[OFFLOAD: handle=" + handle + ", type=" + type;
        Matcher markers = OFFLOAD.matcher(content);
        while (markers.find()) {
            String marker = markers.group();
            if (marker.equals(prefix + "]]") || marker.startsWith(prefix + ", path=")) {
                return;
            }
        }
        String tuple = JSON.createObjectNode().put("offload_handle", handle).put("offload_type", type).toString();
        values.merge(tuple, 0, Math::min);
    }

    Repaired repair(String body, Selection selection) {
        List<String> missing = selection.selected().stream().filter(value -> !body.contains(value)).toList();
        // Always carry the selected set in a separate, searchable block, even when present in prose.
        String block = selection.selected().isEmpty()
                ? ""
                : "\n<preserved_identifiers>\n" + String.join("\n", selection.selected())
                        + "\n</preserved_identifiers>";
        return new Repaired(body + block, missing.size());
    }

    private void scan(String text, Map<String, Integer> values) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String ordinary = scanPreservedBlocks(text, values);
        while (ordinary.stripLeading().startsWith("{") || ordinary.stripLeading().startsWith("[")) {
            try (JsonParser parser = JSON.createParser(ordinary)) {
                JsonNode node = JSON.readTree(parser);
                int consumed = Math.toIntExact(parser.currentLocation().getCharOffset());
                if (node == null || consumed <= 0) {
                    break;
                }
                scanJson(node, values);
                ordinary = ordinary.substring(consumed);
            } catch (java.io.IOException ignored) {
                // The remaining mixed-format output is ordinary text, not discarded trailing JSON data.
                break;
            }
        }
        scanText(ordinary, values);
    }

    private String scanPreservedBlocks(String text, Map<String, Integer> values) {
        StringBuilder ordinary = new StringBuilder();
        int cursor = 0;
        int start;
        while ((start = text.indexOf(BLOCK_START, cursor)) >= 0) {
            int contentStart = start + BLOCK_START.length();
            int end = text.indexOf(BLOCK_END, contentStart);
            if (end < 0) {
                break;
            }
            ordinary.append(text, cursor, start).append('\n');
            // These are exact previously selected values, including keyed IDs with no recognizable prefix.
            for (String value : text.substring(contentStart, end).split("\n")) {
                if (!value.isBlank()) {
                    values.merge(value, preservedPriority(value), Math::min);
                }
            }
            cursor = end + BLOCK_END.length();
        }
        ordinary.append(text, cursor, text.length());
        return ordinary.toString();
    }

    private static int preservedPriority(String value) {
        if (OFFLOAD.matcher(value).matches()) {
            return 0;
        }
        try {
            JsonNode tuple = JSON.readTree(value);
            if (tuple != null && tuple.path("offload_handle").isTextual() && tuple.path("offload_type").isTextual()) {
                return 0;
            }
        } catch (java.io.IOException ignored) {
            // Most protected values are plain paths/IDs, not JSON lookup tuples.
        }
        if (URL.matcher(value).matches() || UUID.matcher(value).matches()) {
            return 3;
        }
        if (PATH.matcher(value).matches() || RELATIVE_PATH.matcher(value).matches() || value.startsWith("/")
                || value.startsWith("./") || value.startsWith("../") || isWindowsPath(value)) {
            return 1;
        }
        return 2;
    }

    private static boolean isWindowsPath(String value) {
        return value.length() >= 3 && Character.isLetter(value.charAt(0)) && value.charAt(1) == ':'
                && (value.charAt(2) == '\\' || value.charAt(2) == '/');
    }

    private void scanText(String text, Map<String, Integer> values) {
        match(OFFLOAD, text, 0, values);
        match(URL, text, 3, values);
        // Mask URLs and handles to avoid inventing paths from their interior substrings.
        String paths = OFFLOAD.matcher(text).replaceAll(" ");
        paths = URL.matcher(paths).replaceAll(" ");
        match(PATH, paths, 1, values);
        Matcher tokens = PATH_TOKEN.matcher(paths);
        while (tokens.find()) {
            String token = tokens.group();
            if (RELATIVE_PATH.matcher(token).matches()) {
                values.merge(token, 1, Math::min);
            }
        }
        match(ANCHOR, text, 2, values);
        match(UUID, text, 3, values);
    }

    private void scanJson(JsonNode node, Map<String, Integer> values) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                JsonNode value = entry.getValue();
                if (value.isTextual()) {
                    if (ID_KEYS.contains(entry.getKey()) && !value.asText().isBlank()) {
                        values.merge(value.asText(), 2, Math::min);
                    }
                    if (PATH_KEYS.contains(entry.getKey()) && !value.asText().isBlank()) {
                        values.merge(value.asText(), 1, Math::min);
                        return; // A keyed path may contain spaces; do not invent partial text matches within it.
                    }
                }
                scanJson(value, values);
            });
            return;
        }
        if (node.isArray()) {
            node.forEach(value -> scanJson(value, values));
            return;
        }
        if (node.isTextual()) {
            scanText(node.asText(), values);
        }
    }

    private static void match(Pattern pattern, String text, int priority, Map<String, Integer> values) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            values.merge(matcher.group(), priority, Math::min);
        }
    }

    record Selection(List<String> selected, int truncatedCount) {
    }

    record Repaired(String text, int repairedCount) {
    }
}
