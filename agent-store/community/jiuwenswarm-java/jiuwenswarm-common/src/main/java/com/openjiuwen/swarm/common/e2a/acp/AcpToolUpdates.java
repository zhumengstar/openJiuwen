/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a.acp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ACP tool-call descriptor and session-update builders.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.acp.acp_tool_updates}. Normalizes tool names, infers a tool
 * {@code kind}, builds a human title, extracts path locations, and assembles {@code tool_call} /
 * {@code tool_call_update} / {@code todo_update} session-update payloads.
 *
 * <p>JSON parsing of string-typed tool arguments uses the shared {@link ObjectMapper} from {@link Json};
 * non-dict {@code arguments} inputs are normalized into a {@code {"input": ...}} shape exactly like the Python
 * implementation.
 *
 * @since 0.2.0
 */
public final class AcpToolUpdates {

    private static final ObjectMapper MAPPER = Json.MAPPER;

    private static final Map<String, String> TOOL_NAME_ALIASES = Map.of(
            "free_search", "mcp_free_search",
            "paid_search", "mcp_paid_search",
            "fetch_webpage", "mcp_fetch_webpage",
            "exec_command", "mcp_exec_command");

    private static final Set<String> LIST_TOOL_ALIASES = Set.of(
            "list", "list_dir", "list_directories", "list_directory", "list_files", "list_paths", "ls", "glob");

    private static final Set<String> SEARCH_TOOL_NAMES = Set.of(
            "grep", "glob", "glob_file_search", "mcp_free_search", "mcp_paid_search", "search");

    private static final Set<String> READ_TOOL_NAMES = Set.of(
            "list", "list_dir", "list_directories", "list_directory", "list_files", "list_paths", "ls",
            "memory_get", "read", "read_file", "read_memory", "read_terminal_output", "read_text_file", "view");

    private static final Set<String> EDIT_TOOL_NAMES = Set.of(
            "apply_patch", "edit", "edit_file", "search_replace", "write", "write_file", "write_memory",
            "write_text_file");

    private static final Set<String> DELETE_TOOL_NAMES = Set.of("delete", "remove", "remove_file", "rm");
    private static final Set<String> MOVE_TOOL_NAMES = Set.of("move", "move_file", "rename", "rename_file");
    private static final Set<String> EXECUTE_TOOL_NAMES = Set.of(
            "bash", "create_terminal", "exec", "exec_command", "mcp_exec_command", "release_terminal", "run",
            "shell", "terminal_create", "wait_for_terminal_exit");
    private static final Set<String> FETCH_TOOL_NAMES = Set.of("fetch", "fetch_webpage", "mcp_fetch_webpage");
    private static final Set<String> TERMINAL_CREATE_TOOL_NAMES = Set.of("create_terminal", "terminal_create");
    private static final Set<String> TERMINAL_WAIT_EXIT_TOOL_NAMES = Set.of("wait_for_terminal_exit");

    private static final List<String> PATH_KEYS = List.of(
            "path", "file_path", "file", "dir_path", "target_path", "destination", "source", "cwd", "root");

    private static final com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>> MAP_TYPE =
            Json.MAP_TYPE;

    private AcpToolUpdates() {
    }

    /**
     * Whether the given event/payload represents a reasoning chunk.
     *
     * @param eventType event type (enum or wire string)
     * @param payload payload
     * @return true if reasoning
     * @since 0.2.0
     */
    public static boolean isReasoningEvent(Object eventType, Map<String, Object> payload) {
        String eventName = eventTypeToValue(eventType);
        if ("chat.reasoning".equals(eventName)) {
            return true;
        }
        String sourceChunkType = String.valueOf(payload == null ? "" : payload.getOrDefault("source_chunk_type", ""));
        String payloadEventType = String.valueOf(payload == null ? "" : payload.getOrDefault("event_type", ""));
        return "llm_reasoning".equals(sourceChunkType) || "chat.reasoning".equals(payloadEventType);
    }

    /**
     * Normalize a tool name by applying the alias map.
     *
     * @param toolName tool name
     * @return normalized name (blank-safe)
     * @since 0.2.0
     */
    public static String normalizeToolName(String toolName) {
        String normalized = toolName == null ? "" : toolName.strip();
        return TOOL_NAME_ALIASES.getOrDefault(normalized, normalized);
    }

    /**
     * Build an ACP tool descriptor dict.
     *
     * @param toolName tool name
     * @param arguments raw arguments (dict / JSON string / other)
     * @param toolCallId tool call id
     * @param status optional status
     * @param rawOutput optional raw output
     * @param title optional title override
     * @param kind optional kind override
     * @return descriptor map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpToolDescriptor(String toolName, Object arguments, String toolCallId,
            String status, Object rawOutput, String title, String kind) {
        Map<String, Object> rawInput = normalizeArguments(arguments);
        String normalizedName = normalizeToolName(toolName);
        String resolvedKind = (kind == null || kind.isBlank()) ? inferToolKind(normalizedName) : kind.strip();
        if (resolvedKind.isEmpty()) {
            resolvedKind = "other";
        }
        String resolvedTitle = (title == null || title.isBlank()) ? buildToolTitle(normalizedName, rawInput) : title.strip();
        if (resolvedTitle.isEmpty()) {
            resolvedTitle = buildToolTitle(normalizedName, rawInput);
        }

        Map<String, Object> descriptor = new LinkedHashMap<>();
        descriptor.put("toolCallId", toolCallId == null ? "" : toolCallId.strip());
        descriptor.put("title", resolvedTitle);
        descriptor.put("kind", resolvedKind);
        if (status != null && !status.isBlank()) {
            descriptor.put("status", String.valueOf(status));
        }
        if (!rawInput.isEmpty()) {
            descriptor.put("rawInput", rawInput);
        }
        List<Map<String, Object>> locations = extractLocations(rawInput);
        if (!locations.isEmpty()) {
            descriptor.put("locations", locations);
        }
        if (rawOutput != null && !isListLikeToolName(normalizedName)) {
            descriptor.put("rawOutput", rawOutput);
        }
        return descriptor;
    }

    /**
     * Build a {@code session/update} for a tool_call, optionally caching the descriptor.
     *
     * @param payload payload
     * @param cache optional mutable cache keyed by tool-call id (may be {@code null})
     * @return the update map, or {@code null} if no tool_call dict is present
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpToolCallUpdate(Map<String, Object> payload,
            Map<String, Map<String, Object>> cache) {
        Object toolCallRaw = payload == null ? null : payload.get("tool_call");
        if (!(toolCallRaw instanceof Map<?, ?> tc)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> toolCall = (Map<String, Object>) tc;
        String toolCallId = resolveToolCallId(toolCall);
        if (toolCallId == null || toolCallId.isEmpty()) {
            return null;
        }
        String originalName = String.valueOf(toolCall.getOrDefault("name", ""));
        Object arguments = toolCall.getOrDefault("arguments", Map.of());
        Map<String, Object> descriptor = buildAcpToolDescriptor(
                originalName,
                arguments,
                toolCallId,
                strOr(toolCall.get("status"), strOr(payload.get("status"), "pending")),
                null,
                strOr(toolCall.get("title"), payload.get("title") == null ? null : String.valueOf(payload.get("title"))),
                strOr(toolCall.get("kind"), payload.get("kind") == null ? null : String.valueOf(payload.get("kind"))));

        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call");
        Map<String, Object> toolCallField = new LinkedHashMap<>();
        toolCallField.put("id", toolCallId);
        toolCallField.put("name", originalName);
        toolCallField.put("arguments", legacyArguments(arguments));
        update.put("toolCall", toolCallField);
        update.putAll(descriptor);

        if (cache != null) {
            Map<String, Object> cached = new LinkedHashMap<>(descriptor);
            cached.put("toolName", originalName);
            cache.put(toolCallId, cached);
        }
        return update;
    }

    /**
     * Build a {@code session/update} for a tool_call result.
     *
     * @param payload payload
     * @param cache optional mutable cache (may be {@code null})
     * @return the update map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpToolResultUpdate(Map<String, Object> payload,
            Map<String, Map<String, Object>> cache) {
        Object result = payload == null ? null : payload.get("result");
        if (result == null) {
            result = payload == null ? "" : payload.getOrDefault("content", "");
        }
        String toolCallId = resolveToolCallId(payload == null ? Map.of() : payload);
        Map<String, Object> cached = new LinkedHashMap<>();
        if (cache != null && toolCallId != null && !toolCallId.isEmpty()) {
            cached = cache.getOrDefault(toolCallId, new LinkedHashMap<>());
        }
        String toolName = strOr(payload.get("tool_name"), strOr(payload.get("name"), "")).strip();
        if (toolName.isEmpty()) {
            Object toolCallRaw = payload.get("toolCall");
            if (toolCallRaw instanceof Map<?, ?> tc) {
                Object nameVal = tc.get("name");
                toolName = String.valueOf(nameVal != null ? nameVal : "").strip();
            }
        }
        if (toolName.isEmpty()) {
            toolName = String.valueOf(cached.getOrDefault("toolName", "")).strip();
        }
        Object arguments = payload.get("arguments");
        if (arguments == null || "".equals(arguments) || (arguments instanceof Map<?, ?> m && m.isEmpty())
                || (arguments instanceof List<?> l && l.isEmpty())) {
            arguments = payload.get("rawInput");
        }
        if (arguments == null || "".equals(arguments) || (arguments instanceof Map<?, ?> m && m.isEmpty())
                || (arguments instanceof List<?> l && l.isEmpty())) {
            Object toolCallRaw = payload.get("toolCall");
            if (toolCallRaw instanceof Map<?, ?> tc) {
                arguments = tc.get("arguments");
            }
        }
        Object rawOutput = payload.get("rawOutput");
        if (rawOutput == null) {
            rawOutput = payload.get("raw_output");
        }
        String terminalId = extractTerminalId(rawOutput);

        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", "tool_call_update");
        update.put("toolCallId", toolCallId);
        if (result != null && !"".equals(result) && (terminalId == null || terminalId.isEmpty())) {
            update.put("result", result);
        }
        if (!toolName.isEmpty()) {
            update.put("toolName", toolName);
        }
        for (String key : Arrays.asList("title", "kind", "rawInput", "locations")) {
            Object value = cached.get(key);
            if (!isEmptyValue(value)) {
                update.put(key, value);
            }
        }
        Map<String, Object> descriptor = buildAcpToolDescriptor(
                toolName,
                arguments != null ? arguments : update.getOrDefault("rawInput", Map.of()),
                toolCallId,
                resolveToolResultStatus(payload, result, toolName, rawOutput),
                rawOutput,
                payload.get("title") == null ? null : String.valueOf(payload.get("title")),
                payload.get("kind") == null ? null : String.valueOf(payload.get("kind")));
        for (String key : Arrays.asList("title", "kind", "status", "rawOutput")) {
            Object value = descriptor.get(key);
            if (value != null && !"".equals(value)) {
                update.put(key, value);
            }
        }
        List<Map<String, Object>> content = buildTerminalContentBlocks(terminalId);
        if (content.isEmpty()) {
            content = buildContentBlocks(result);
        }
        if (!content.isEmpty()) {
            update.put("content", content);
        }
        if (cache != null && toolCallId != null && !toolCallId.isEmpty()) {
            Map<String, Object> newCached = new LinkedHashMap<>(cached);
            for (String key : Arrays.asList("title", "kind", "rawInput", "locations", "rawOutput")) {
                Object value = descriptor.get(key);
                if (value != null) {
                    newCached.put(key, value);
                }
            }
            newCached.put("toolName", toolName.isEmpty() ? String.valueOf(cached.getOrDefault("toolName", "")) : toolName);
            cache.put(toolCallId, newCached);
        }
        return update;
    }

    /**
     * Build a {@code session/update} for a todo list, or {@code null} if the payload carries no iterable todos.
     *
     * @param payload payload
     * @return the update map, or {@code null}
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpTodoUpdate(Map<String, Object> payload) {
        Object todos = payload == null ? null : payload.get("todos");
        if (!(todos instanceof Iterable<?> iter) || todos instanceof Map || todos instanceof String) {
            return null;
        }
        List<Object> normalized = new ArrayList<>();
        for (Object item : iter) {
            if (item instanceof Map<?, ?> m) {
                normalized.add(new LinkedHashMap<>(m));
            } else {
                normalized.add(item);
            }
        }
        return Map.of("sessionUpdate", "todo_update", "todos", normalized);
    }

    // ==================== private helpers ====================

    private static String resolveToolCallId(Map<String, Object> payload) {
        Object raw = payload.get("tool_call_id");
        if (raw == null || "".equals(raw)) {
            raw = payload.get("toolCallId");
        }
        if (raw == null || "".equals(raw)) {
            raw = payload.get("id");
        }
        return raw == null ? "" : String.valueOf(raw).strip();
    }

    private static Object legacyArguments(Object arguments) {
        if (arguments instanceof Map<?, ?>) {
            return arguments;
        }
        Map<String, Object> parsed = normalizeArguments(arguments);
        return parsed.isEmpty() ? (arguments != null ? arguments : Map.of()) : parsed;
    }

    private static Map<String, Object> normalizeArguments(Object arguments) {
        if (arguments instanceof Map<?, ?> m) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }
        if (arguments instanceof String s) {
            if (s.strip().isEmpty()) {
                return new LinkedHashMap<>();
            }
            try {
                Map<String, Object> parsed = MAPPER.readValue(s, MAP_TYPE);
                return new LinkedHashMap<>(parsed);
            } catch (JsonProcessingException e) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("input", s);
                return result;
            }
        }
        return new LinkedHashMap<>();
    }

    private static String inferToolKind(String toolName) {
        String normalized = normalizeToolName(toolName).toLowerCase(Locale.ROOT);
        if (DELETE_TOOL_NAMES.contains(normalized)) {
            return "delete";
        }
        if (MOVE_TOOL_NAMES.contains(normalized)) {
            return "move";
        }
        if (EDIT_TOOL_NAMES.contains(normalized)) {
            return "edit";
        }
        if (EXECUTE_TOOL_NAMES.contains(normalized)) {
            return "execute";
        }
        if (FETCH_TOOL_NAMES.contains(normalized)) {
            return "fetch";
        }
        if (SEARCH_TOOL_NAMES.contains(normalized)) {
            return "search";
        }
        if (READ_TOOL_NAMES.contains(normalized) || isListLikeToolName(normalized)) {
            return "read";
        }
        return "other";
    }

    private static String buildToolTitle(String toolName, Map<String, Object> arguments) {
        String normalized = normalizeToolName(toolName).toLowerCase(Locale.ROOT);
        String path = summarizePath(firstStringValue(arguments, "path", "file_path", "file", "dir_path",
                "target_path", "source", "cwd", "root"));
        String query = firstStringValue(arguments, "pattern", "query", "term", "text");
        String url = firstStringValue(arguments, "url");
        String command = firstStringValue(arguments, "command", "cmd");
        String terminalId = firstStringValue(arguments, "terminalId", "terminal_id");

        if (EXECUTE_TOOL_NAMES.contains(normalized)) {
            if ((READ_TOOL_NAMES.contains(normalized)
                    || "wait_for_terminal_exit".equals(normalized)
                    || "release_terminal".equals(normalized)) && terminalId != null) {
                String verb = switch (normalized) {
                    case "read_terminal_output" -> "Reading terminal output";
                    case "wait_for_terminal_exit" -> "Waiting for terminal exit";
                    case "release_terminal" -> "Releasing terminal";
                    default -> "Running command";
                };
                return verb + " " + terminalId;
            }
            if (command != null) {
                return "Running " + command;
            }
            if (path != null) {
                return "Running in " + path;
            }
            return "Running command";
        }
        if (FETCH_TOOL_NAMES.contains(normalized) && url != null) {
            return "Fetching " + url;
        }
        if (SEARCH_TOOL_NAMES.contains(normalized)) {
            if (query != null && path != null) {
                return "Searching " + query + " in " + path;
            }
            if (query != null) {
                return "Searching " + query;
            }
            if (path != null) {
                return "Searching in " + path;
            }
            return "Searching";
        }
        if (EDIT_TOOL_NAMES.contains(normalized)) {
            return path != null ? "Editing " + path : "Editing files";
        }
        if (DELETE_TOOL_NAMES.contains(normalized)) {
            return path != null ? "Deleting " + path : "Deleting files";
        }
        if (MOVE_TOOL_NAMES.contains(normalized)) {
            String destination = summarizePath(firstStringValue(arguments, "destination", "dest", "target_path"));
            if (path != null && destination != null) {
                return "Moving " + path + " to " + destination;
            }
            return path != null ? "Moving " + path : "Moving files";
        }
        if (isListLikeToolName(normalized)) {
            return path != null ? "Listing " + path : "Listing files";
        }
        if (READ_TOOL_NAMES.contains(normalized)) {
            return path != null ? "Reading " + path : "Reading data";
        }
        return humanizeToolName(toolName);
    }

    private static List<Map<String, Object>> buildContentBlocks(Object result) {
        String text = result == null ? "" : String.valueOf(result).strip();
        if (text.isEmpty()) {
            return List.of();
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "content");
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "text");
        content.put("text", text);
        block.put("content", content);
        return List.of(block);
    }

    private static List<Map<String, Object>> buildTerminalContentBlocks(String terminalId) {
        if (terminalId == null || terminalId.isEmpty()) {
            return List.of();
        }
        return List.of(Map.of("type", "terminal", "terminalId", terminalId));
    }

    private static List<Map<String, Object>> extractLocations(Map<String, Object> arguments) {
        List<Map<String, Object>> locations = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Integer line = resolveLine(arguments);
        for (String key : PATH_KEYS) {
            Map<String, Object> location = locationFromValue(arguments.get(key), line);
            if (location == null) {
                continue;
            }
            String marker = (String) location.get("path") + ":" + location.getOrDefault("line", "");
            if (seen.add(marker)) {
                locations.add(location);
            }
        }
        Object pathsValue = arguments.get("paths");
        if (pathsValue instanceof List<?> list) {
            int limit = Math.min(list.size(), 5);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> location = locationFromValue(list.get(i), line);
                if (location == null) {
                    continue;
                }
                String marker = (String) location.get("path") + ":" + location.getOrDefault("line", "");
                if (seen.add(marker)) {
                    locations.add(location);
                }
            }
        }
        return locations;
    }

    private static Map<String, Object> locationFromValue(Object value, Integer line) {
        if (!(value instanceof String s) || s.strip().isEmpty()) {
            return null;
        }
        Map<String, Object> location = new LinkedHashMap<>();
        location.put("path", s.strip());
        if (line != null && line > 0) {
            location.put("line", line);
        }
        return location;
    }

    private static Integer resolveLine(Map<String, Object> arguments) {
        for (String key : Arrays.asList("line", "lineno", "line_number")) {
            Object value = arguments.get(key);
            if (value instanceof Number n && n.intValue() > 0) {
                return n.intValue();
            }
        }
        return null;
    }

    private static String firstStringValue(Map<String, Object> arguments, String... keys) {
        for (String key : keys) {
            Object value = arguments.get(key);
            if (value instanceof String s && !s.strip().isEmpty()) {
                return s.strip();
            }
        }
        return null;
    }

    private static String summarizePath(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        String[] parts = path.replace("\\", "/").split("/");
        List<String> kept = new ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                kept.add(p);
            }
        }
        if (kept.isEmpty()) {
            return path;
        }
        int start = Math.max(0, kept.size() - 3);
        return String.join("/", kept.subList(start, kept.size()));
    }

    private static String humanizeToolName(String toolName) {
        String replaced = toolName == null ? "" : toolName.replace(".", "_");
        String[] parts = replaced.split("_");
        List<String> result = new ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                result.add(p.substring(0, 1).toUpperCase(Locale.ROOT) + p.substring(1));
            }
        }
        if (result.isEmpty()) {
            return "Using tool";
        }
        return String.join(" ", result);
    }

    private static String extractTerminalId(Object rawOutput) {
        if (!(rawOutput instanceof Map<?, ?> m)) {
            return null;
        }
        Object value = m.get("terminalId");
        if (value == null || !(value instanceof String s) || s.strip().isEmpty()) {
            value = m.get("terminal_id");
        }
        if (value instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        return null;
    }

    private static String resolveToolResultStatus(Map<String, Object> payload, Object result, String toolName,
            Object rawOutput) {
        String status = strOr(payload.get("status"), "").strip();
        if (!status.isEmpty()) {
            return status;
        }
        String terminalId = extractTerminalId(rawOutput);
        String normalizedToolName = normalizeToolName(toolName).strip().toLowerCase(Locale.ROOT);
        if (terminalId != null && !terminalId.isEmpty() && TERMINAL_CREATE_TOOL_NAMES.contains(normalizedToolName)) {
            return "in_progress";
        }
        if (rawOutput instanceof Map<?, ?> m
                && Boolean.TRUE.equals(m.get("timedOut"))
                && TERMINAL_WAIT_EXIT_TOOL_NAMES.contains(normalizedToolName)) {
            return "in_progress";
        }
        Object error = payload.get("error");
        if (error != null && !"".equals(error)) {
            return "failed";
        }
        if (result != null && !"".equals(result)) {
            return "completed";
        }
        return "in_progress";
    }

    private static boolean isListLikeToolName(String toolName) {
        String normalized = normalizeToolName(toolName).strip().toLowerCase(Locale.ROOT);
        return LIST_TOOL_ALIASES.contains(normalized);
    }

    private static String strOr(Object a, Object b) {
        if (a != null && !"".equals(a)) {
            return String.valueOf(a);
        }
        return b == null ? "" : String.valueOf(b);
    }

    private static String strOr(Object a, String b) {
        if (a != null && !"".equals(a)) {
            return String.valueOf(a);
        }
        return b == null ? "" : b;
    }

    private static boolean isEmptyValue(Object value) {
        if (value == null) {
            return true;
        }
        if ("".equals(value)) {
            return true;
        }
        if (value instanceof Map<?, ?> m && m.isEmpty()) {
            return true;
        }
        if (value instanceof List<?> l && l.isEmpty()) {
            return true;
        }
        return false;
    }

    private static String eventTypeToValue(Object eventType) {
        if (eventType == null) {
            return "";
        }
        try {
            return (String) eventType.getClass().getMethod("value").invoke(eventType);
        } catch (ReflectiveOperationException e) {
            return String.valueOf(eventType);
        }
    }
}
