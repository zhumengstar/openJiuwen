/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * chat.final landing protocol fields, mirroring
 * {@code jiuwenswarm/common/chat_final.py}.
 *
 * <p>The frontend reads {@code final_mode} first, avoiding string-include
 * heuristics for folding a whole turn:
 * <ul>
 *   <li>{@code patch_segment}: overwrite the current/matching segment (default
 *       after a tool interruption)</li>
 *   <li>{@code replace_turn}: replace the entire assistant bubble for this turn
 *       (requires explicit declaration)</li>
 *   <li>{@code append}: append a new bubble</li>
 * </ul>
 *
 * @since 0.3.0
 */
public final class ChatFinal {
    private ChatFinal() {
    }

    public static final String FINAL_MODE_PATCH_SEGMENT = "patch_segment";
    public static final String FINAL_MODE_REPLACE_TURN = "replace_turn";
    public static final String FINAL_MODE_APPEND = "append";

    /**
     * Ensure a chat.final payload carries {@code final_mode}; do not overwrite
     * an existing explicit value.
     *
     * @param payload    the event payload (may be {@code null})
     * @param finalMode  the final mode to set if missing
     * @return a new map with {@code final_mode} and {@code event_type} ensured
     */
    public static Map<String, Object> annotateChatFinal(
            Map<String, Object> payload, String finalMode) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (payload != null) {
            out.putAll(payload);
        }
        String eventType = stringOrNull(out.get("event_type"));
        if (eventType != null && !eventType.trim().isEmpty()
                && !"chat.final".equals(eventType.trim())) {
            return out;
        }
        String existing = stringOrNull(out.get("final_mode"));
        if (existing != null && !existing.trim().isEmpty()) {
            return out;
        }
        out.put("final_mode", finalMode);
        out.putIfAbsent("event_type", "chat.final");
        return out;
    }

    /** Convenience overload with the default {@code patch_segment} mode. */
    public static Map<String, Object> annotateChatFinal(Map<String, Object> payload) {
        return annotateChatFinal(payload, FINAL_MODE_PATCH_SEGMENT);
    }

    /**
     * Write {@code final_mode} in place when missing.
     *
     * @param payload    the mutable payload map
     * @param finalMode  the final mode to set if missing
     */
    public static void ensureFinalModeInPlace(Map<String, Object> payload, String finalMode) {
        String et = stringOrEmpty(payload.get("event_type")).trim();
        if (!et.isEmpty() && !"chat.final".equals(et)) {
            return;
        }
        String existing = stringOrNull(payload.get("final_mode"));
        if (existing != null && !existing.trim().isEmpty()) {
            return;
        }
        payload.put("final_mode", finalMode);
    }

    /** Convenience overload with the default {@code patch_segment} mode. */
    public static void ensureFinalModeInPlace(Map<String, Object> payload) {
        ensureFinalModeInPlace(payload, FINAL_MODE_PATCH_SEGMENT);
    }

    private static String stringOrNull(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o);
        return s.isEmpty() ? null : s;
    }

    private static String stringOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
