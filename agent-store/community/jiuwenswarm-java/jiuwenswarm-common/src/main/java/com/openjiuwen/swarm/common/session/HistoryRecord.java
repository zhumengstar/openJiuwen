/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** One Python-compatible JSONL conversation history record. */
public record HistoryRecord(
        String id,
        String role,
        String requestId,
        String channelId,
        double timestamp,
        String content,
        String eventType,
        String terminalStatus,
        String reasoningContent,
        double reasoningUpdatedAt,
        Map<String, Object> eventPayload) {

    private static final int SCHEMA_VERSION = 1;

    private static final Set<String> STANDARD_KEYS = Set.of(
            "id", "role", "request_id", "channel_id", "timestamp", "content", "event_type",
            "terminal_status", "reasoning_content", "reasoning_updated_at", "event_payload", "schema_version");

    public HistoryRecord {
        id = text(id);
        role = Set.of("user", "assistant", "teammate", "system", "tool").contains(role) ? role : "user";
        requestId = text(requestId);
        channelId = text(channelId);
        content = content == null ? "" : content;
        eventType = text(eventType);
        terminalStatus = text(terminalStatus);
        reasoningContent = reasoningContent == null ? "" : reasoningContent;
        eventPayload = immutableMap(eventPayload);
    }

    public static HistoryRecord user(String requestId, String channelId, String content, double timestamp) {
        return user(requestId, channelId, content, timestamp, Map.of());
    }

    /**
     * Create a user history record with additional event payload keys, e.g. the
     * path-based {@code media_items} metadata that lets the WebUI re-render
     * uploaded images after a restart without persisting any base64 payloads.
     *
     * @param requestId             originating request id
     * @param channelId             channel that produced the message
     * @param content               user-visible text content
     * @param timestamp             record timestamp (epoch seconds)
     * @param additionalEventPayload extra event-payload entries merged over the
     *                              default {@code stream_id}/{@code sequence} keys;
     *                              {@code null} or empty adds nothing
     * @return the user history record
     */
    public static HistoryRecord user(String requestId, String channelId, String content, double timestamp,
            Map<String, Object> additionalEventPayload) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stream_id", requestId);
        payload.put("sequence", 0);
        if (additionalEventPayload != null) {
            payload.putAll(additionalEventPayload);
        }
        return new HistoryRecord(requestId + ":user", "user", requestId, channelId,
                timestamp, content, "", "", "", 0.0D, payload);
    }

    public static HistoryRecord assistant(String requestId, String channelId, String content, double timestamp,
            String terminalStatus) {
        return new HistoryRecord(requestId + ":assistant", "assistant", requestId, channelId,
                timestamp, content, "chat.final", terminalStatus, "", 0.0D, Map.of());
    }

    /** Create an assistant history record carrying the reasoning buffer used by WebUI history restore. */
    public static HistoryRecord assistant(String requestId, String channelId, String content, double timestamp,
            String terminalStatus, String reasoningContent, double reasoningUpdatedAt) {
        return assistant(requestId, channelId, content, timestamp, terminalStatus,
                reasoningContent, reasoningUpdatedAt, Map.of());
    }

    /** Create a terminal assistant record with redacted stream diagnostics. */
    public static HistoryRecord assistant(String requestId, String channelId, String content, double timestamp,
            String terminalStatus, String reasoningContent, double reasoningUpdatedAt,
            Map<String, Object> terminalDetails) {
        return new HistoryRecord(requestId + ":assistant", "assistant", requestId, channelId,
                timestamp, content, "chat.final", terminalStatus, reasoningContent, reasoningUpdatedAt,
                terminalDetails);
    }

    /** Persist one structured tool event without losing the Python-compatible flattened fields. */
    public static HistoryRecord toolEvent(String requestId, String channelId, Map<String, Object> event,
            int ordinal) {
        Map<String, Object> payload = new LinkedHashMap<>(event == null ? Map.of() : event);
        String eventType = text(payload.remove("event_type"));
        double timestamp = number(payload.remove("timestamp"));
        String reasoning = text(payload.get("reasoning_content"));
        double reasoningAt = number(payload.get("reasoning_updated_at"));
        String content = "chat.tool_result".equals(eventType) ? text(payload.get("result")) : "";
        return new HistoryRecord(requestId + ":" + eventType + ":" + Math.max(0, ordinal), "assistant",
                requestId, channelId, timestamp, content, eventType, "", reasoning, reasoningAt, payload);
    }

    /** Create one identity-rich Team event for history and WebUI replay. */
    public static HistoryRecord teamEvent(String requestId, String channelId, String eventType,
            Map<String, Object> event, int ordinal, double timestamp) {
        Map<String, Object> payload = new LinkedHashMap<>(event == null ? Map.of() : event);
        payload.putIfAbsent("event_type", eventType);
        payload.putIfAbsent("timestamp", timestamp);
        String content = text(payload.get("content"));
        return new HistoryRecord(requestId + ":" + eventType + ":" + Math.max(0, ordinal), "teammate",
                requestId, channelId, timestamp, content, eventType, "", "", 0.0D, payload);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", SCHEMA_VERSION);
        out.put("id", id);
        out.put("role", role);
        out.put("request_id", requestId);
        out.put("channel_id", channelId);
        out.put("timestamp", timestamp);
        out.put("content", content);
        if (!eventType.isEmpty()) {
            out.put("event_type", eventType);
        }
        if (!terminalStatus.isEmpty()) {
            out.put("terminal_status", terminalStatus);
        }
        if (!reasoningContent.isEmpty()) {
            out.put("reasoning_content", reasoningContent);
            if (reasoningUpdatedAt > 0.0D) {
                out.put("reasoning_updated_at", reasoningUpdatedAt);
            }
        }
        if (!eventPayload.isEmpty()) {
            out.put("event_payload", eventPayload);
            // Python 0.2.5 flattens event extras at the record top level. Keep that shape as well so older
            // consumers and exported history files remain usable.
            eventPayload.forEach(out::putIfAbsent);
        }
        return out;
    }

    public static HistoryRecord fromMap(Map<String, Object> value) {
        Map<String, Object> payload = map(value.get("event_payload"));
        if (payload.isEmpty() && !text(value.get("event_type")).isEmpty()) {
            payload = new LinkedHashMap<>();
            Set<String> keys = new HashSet<>(value.keySet());
            keys.removeAll(STANDARD_KEYS);
            for (String key : keys) {
                payload.put(key, value.get(key));
            }
        }
        return new HistoryRecord(text(value.get("id")), text(value.get("role")),
                text(value.get("request_id")), text(value.get("channel_id")),
                number(value.get("timestamp")), value.get("content") == null ? "" : String.valueOf(value.get("content")),
                text(value.get("event_type")), text(value.get("terminal_status")),
                value.get("reasoning_content") == null ? "" : String.valueOf(value.get("reasoning_content")),
                number(value.get("reasoning_updated_at")), payload);
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, item) -> copy.put(String.valueOf(key), item));
        return copy;
    }

    private static Map<String, Object> immutableMap(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(value));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static double number(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(text(value));
        } catch (NumberFormatException ignored) {
            return 0.0D;
        }
    }
}
