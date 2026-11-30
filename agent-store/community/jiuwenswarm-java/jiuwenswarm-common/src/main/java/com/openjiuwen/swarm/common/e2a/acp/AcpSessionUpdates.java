/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a.acp;

import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Translates a stream of {@link Message} events into ACP {@code session/update} payloads.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.acp.session_updates}: {@code build_acp_session_update},
 * {@code build_acp_final_text_update}, {@code build_acp_usage_update}. Maintains an
 * {@link AcpSessionUpdateState} tracking assistant/thought message ids and accumulated text; emits incremental or
 * full text chunks, tool_call/tool_call_update, plan, todo_update, session_info_update, usage_update.
 *
 * @since 0.2.0
 */
public final class AcpSessionUpdates {

    private AcpSessionUpdates() {
    }

    /**
     * Build a {@code session/update} for a chat event, or {@code null} when the event carries no update.
     *
     * @param msg the source message
     * @param payload the event payload
     * @param state mutable state
     * @return the update map, or {@code null}
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpSessionUpdate(Message msg, Map<String, Object> payload,
            AcpSessionUpdateState state) {
        EventType eventType = msg.getEventType();
        if (eventType == EventType.CHAT_DELTA || eventType == EventType.CHAT_REASONING) {
            // Python: str(payload.get("content", "") or "") — falsy values (0, False, [], {}) collapse to "".
            String text = strOrFalsy(payload.get("content"), "");
            if (text.isEmpty()) {
                return null;
            }
            if (AcpToolUpdates.isReasoningEvent(eventType, payload)) {
                appendStateText(state, state::getThoughtText, state::setThoughtText, text);
                return textUpdate("agent_thought_chunk", ensureThoughtMessageId(state), text);
            }
            appendStateText(state, state::getAssistantText, state::setAssistantText, text);
            return textUpdate("agent_message_chunk", ensureAssistantMessageId(state), text);
        }
        if (eventType == EventType.CHAT_TOOL_CALL) {
            return AcpToolUpdates.buildAcpToolCallUpdate(payload, ensureToolCallCache(state));
        }
        if (eventType == EventType.CHAT_TOOL_UPDATE || eventType == EventType.CHAT_TOOL_RESULT) {
            return AcpToolUpdates.buildAcpToolResultUpdate(payload, ensureToolCallCache(state));
        }
        if (eventType == EventType.CHAT_SUBTASK_UPDATE) {
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("sessionUpdate", "plan");
            update.put("plan", new LinkedHashMap<>(payload));
            return update;
        }
        if (eventType == EventType.TODO_UPDATED) {
            return AcpToolUpdates.buildAcpTodoUpdate(payload);
        }
        if (eventType == EventType.CHAT_PROCESSING_STATUS) {
            // Python: bool(payload.get("is_processing", True)) — missing key defaults to True.
            Object isProcessing = payload.get("is_processing");
            boolean processing = isProcessing == null ? true : pythonBool(isProcessing);
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("sessionUpdate", "session_info_update");
            update.put("status", processing ? "processing" : "idle");
            return update;
        }
        return null;
    }

    /**
     * Build a {@code session/update} for a final-text chunk, or {@code null} when no text is present.
     *
     * @param payload the event payload
     * @param state mutable state
     * @return the update map, or {@code null}
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpFinalTextUpdate(Map<String, Object> payload,
            AcpSessionUpdateState state) {
        // Python: str(payload.get("content", "") or "") — falsy values (0, False, [], {}) collapse to "".
        String text = strOrFalsy(payload.get("content"), "");
        if (text.isEmpty()) {
            return null;
        }
        if (AcpToolUpdates.isReasoningEvent("chat.final", payload)) {
            return buildIncrementalTextUpdate(text, state, state::getThoughtText, state::setThoughtText,
                    AcpSessionUpdates::ensureThoughtMessageId, AcpSessionUpdates::resetThoughtMessageId,
                    "agent_thought_chunk");
        }
        return buildIncrementalTextUpdate(text, state, state::getAssistantText, state::setAssistantText,
                AcpSessionUpdates::ensureAssistantMessageId, AcpSessionUpdates::resetAssistantMessageId,
                "agent_message_chunk");
    }

    /**
     * Build a {@code usage_update} session update, or {@code null} when no usage dict is present.
     *
     * @param payload the event payload
     * @return the update map, or {@code null}
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpUsageUpdate(Map<String, Object> payload) {
        Object usage = payload == null ? null : payload.get("usage");
        if (!(usage instanceof Map<?, ?> m) || m.isEmpty()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionUpdate", "usage_update");
        Map<String, Object> usageCopy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            usageCopy.put(String.valueOf(e.getKey()), e.getValue());
        }
        result.put("usage", usageCopy);
        return result;
    }

    // ==================== private helpers ====================

    private static Map<String, Map<String, Object>> ensureToolCallCache(AcpSessionUpdateState state) {
        Map<String, Map<String, Object>> cache = state.getToolCallCache();
        if (cache == null) {
            cache = new LinkedHashMap<>();
            state.setToolCallCache(cache);
        }
        return cache;
    }

    private static String ensureAssistantMessageId(AcpSessionUpdateState state) {
        if (state.getAssistantMessageId() == null || state.getAssistantMessageId().isEmpty()) {
            state.setAssistantMessageId(UUID.randomUUID().toString());
        }
        return state.getAssistantMessageId();
    }

    private static String resetAssistantMessageId(AcpSessionUpdateState state) {
        state.setAssistantMessageId(UUID.randomUUID().toString());
        return state.getAssistantMessageId();
    }

    private static String ensureThoughtMessageId(AcpSessionUpdateState state) {
        if (state.getThoughtMessageId() == null || state.getThoughtMessageId().isEmpty()) {
            state.setThoughtMessageId(UUID.randomUUID().toString());
        }
        return state.getThoughtMessageId();
    }

    private static String resetThoughtMessageId(AcpSessionUpdateState state) {
        state.setThoughtMessageId(UUID.randomUUID().toString());
        return state.getThoughtMessageId();
    }

    private static void appendStateText(AcpSessionUpdateState state,
            java.util.function.Supplier<String> getter,
            java.util.function.Consumer<String> setter, String text) {
        String current = getter.get();
        setter.accept((current == null ? "" : current) + text);
    }

    private static Map<String, Object> buildIncrementalTextUpdate(String text, AcpSessionUpdateState state,
            java.util.function.Supplier<String> textGetter, java.util.function.Consumer<String> textSetter,
            java.util.function.Function<AcpSessionUpdateState, String> ensureMessageId,
            java.util.function.Function<AcpSessionUpdateState, String> resetMessageId, String updateKind) {
        String existingText = textGetter.get();
        if (existingText != null && !existingText.isEmpty()) {
            if (text.equals(existingText)) {
                return null;
            }
            if (text.startsWith(existingText)) {
                String deltaText = text.substring(existingText.length());
                if (deltaText.isEmpty()) {
                    return null;
                }
                textSetter.accept(existingText + deltaText);
                return textUpdate(updateKind, ensureMessageId.apply(state), deltaText);
            }
            textSetter.accept(text);
            return textUpdate(updateKind, resetMessageId.apply(state), text);
        }
        textSetter.accept(text);
        return textUpdate(updateKind, ensureMessageId.apply(state), text);
    }

    private static Map<String, Object> textUpdate(String updateKind, String messageId, String text) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("sessionUpdate", updateKind);
        update.put("messageId", messageId);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "text");
        content.put("text", text);
        update.put("content", content);
        return update;
    }

    private static String strOr(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    /**
     * Mirror Python {@code str(x or fallback)}: falsy values (null, 0, 0.0, false, "", empty
     * collection, empty map) collapse to {@code fallback}; otherwise {@code String.valueOf(x)}.
     */
    private static String strOrFalsy(Object value, String fallback) {
        if (!pythonBool(value)) {
            return fallback;
        }
        return String.valueOf(value);
    }

    /**
     * Mirror Python {@code bool()} truthiness for the JSON-derived types that arrive over the wire.
     */
    private static boolean pythonBool(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }
}
