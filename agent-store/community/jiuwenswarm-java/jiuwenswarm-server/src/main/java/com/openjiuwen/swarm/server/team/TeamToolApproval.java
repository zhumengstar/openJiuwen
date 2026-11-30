/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.swarm.common.SensitiveDataFilter;
import com.openjiuwen.swarm.server.e2a.QueryChunkEventMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** One single-use permission card bound to a session, member, and exact Core calls. */
final class TeamToolApproval {
    private final String cardId = UUID.randomUUID().toString();
    private final String sessionId;
    private final List<String> callIds;
    private final String toolName;
    private final String message;
    private final CompletableFuture<Map<String, Object>> answer = new CompletableFuture<>();

    private TeamToolApproval(String sessionId, List<String> callIds, String toolName, String message) {
        this.sessionId = sessionId;
        this.callIds = List.copyOf(callIds);
        this.toolName = toolName;
        this.message = message;
    }

    static TeamToolApproval from(String sessionId, Object interrupt, QueryChunkEventMapper mapper) {
        if (!contains(interrupt, "source", "permission_interrupt")) {
            throw new IllegalArgumentException("Unsupported team interaction");
        }
        List<String> ids = new ArrayList<>();
        collect(interrupt, ids, "toolCallId", "tool_call_id");
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("Permission interruption has no tool call identity");
        }
        List<String> names = new ArrayList<>();
        collect(interrupt, names, "toolName", "tool_name");
        String name = names.isEmpty() ? "tool" : String.join(", ", names.stream().distinct().toList());
        String arguments = mapper.toolEvents().stream()
                .filter(event -> ids.contains(String.valueOf(event.get("tool_call_id"))))
                .map(event -> event.get("tool_call") instanceof Map<?, ?> call
                        && call.get("arguments") != null ? String.valueOf(call.get("arguments")) : "")
                .filter(value -> !value.isBlank()).distinct().collect(java.util.stream.Collectors.joining("\n"));
        return new TeamToolApproval(sessionId, ids.stream().distinct().toList(), name,
                SensitiveDataFilter.sanitize("Approve this tool call: " + name + "\n" + arguments));
    }

    String cardId() {
        return cardId;
    }

    String sessionId() {
        return sessionId;
    }

    CompletableFuture<Map<String, Object>> answer() {
        return answer;
    }

    boolean respond(String session, Object rawAnswers) {
        if (!sessionId.equals(session) || !(rawAnswers instanceof List<?> answers) || answers.size() != 1
                || !(answers.get(0) instanceof Map<?, ?> value) || !cardId.equals(value.get("card_id"))
                || !(value.get("selected_options") instanceof List<?> selected) || selected.size() != 1
                || !(selected.get(0) instanceof String decision)
                || !List.of("approve", "allow_once", "reject").contains(decision)) {
            return false;
        }
        Map<String, Object> results = new LinkedHashMap<>();
        callIds.forEach(id -> results.put(id, "reject".equals(decision) ? "reject" : "approve"));
        return answer.complete(Map.copyOf(results));
    }

    Map<String, Object> event(String memberId) {
        return Map.of("source", "permission_interrupt", "tool_name", toolName, "tool_call_ids", callIds,
                "questions", List.of(Map.of("card_id", cardId, "header", "工具权限 · " + memberId,
                        "question", message, "multi_select", false,
                        "options", List.of(Map.of("label", "本次允许", "value", "allow_once"),
                                Map.of("label", "拒绝", "value", "reject")))));
    }

    private static boolean contains(Object value, String key, String expected) {
        if (value instanceof Map<?, ?> map) {
            return expected.equals(map.get(key))
                    || map.values().stream().anyMatch(child -> contains(child, key, expected));
        }
        if (value instanceof Iterable<?> values) {
            for (Object child : values) {
                if (contains(child, key, expected)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void collect(Object value, List<String> result, String... keys) {
        if (value instanceof Map<?, ?> map) {
            for (String key : keys) {
                if (map.get(key) instanceof String text && !text.isBlank()) {
                    result.add(text);
                }
            }
            map.values().forEach(child -> collect(child, result, keys));
        } else if (value instanceof Iterable<?> values) {
            values.forEach(child -> collect(child, result, keys));
        }
    }
}
