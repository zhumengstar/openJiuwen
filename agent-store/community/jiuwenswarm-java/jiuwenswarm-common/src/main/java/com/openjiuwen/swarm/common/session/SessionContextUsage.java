/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Latest context-window usage snapshot persisted for one session. */
public record SessionContextUsage(int contextMax, int tokensUsed, double rate, boolean estimated,
        String model, String updatedAt) {
    /** Create a normalized usage snapshot. */
    public SessionContextUsage {
        contextMax = Math.max(0, contextMax);
        tokensUsed = Math.max(0, tokensUsed);
        rate = contextMax == 0 ? 0D : Math.min(100D, (double) tokensUsed / contextMax * 100D);
        model = model == null ? "" : model.strip();
        updatedAt = updatedAt == null || updatedAt.isBlank() ? Instant.now().toString() : updatedAt;
    }

    /** Build a snapshot using the current timestamp. */
    public static SessionContextUsage of(int contextMax, int tokensUsed, boolean estimated, String model) {
        return new SessionContextUsage(contextMax, tokensUsed, 0D, estimated, model, Instant.now().toString());
    }

    /** Restore a snapshot from its persisted representation. */
    public static SessionContextUsage fromMap(Map<String, Object> source) {
        return new SessionContextUsage(integer(source.get("context_max")), integer(source.get("tokens_used")),
                number(source.get("rate")), Boolean.TRUE.equals(source.get("estimated")),
                text(source.get("model")), text(source.get("updated_at")));
    }

    /** Return the stable persisted representation. */
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schema_version", 1);
        result.put("context_max", contextMax);
        result.put("tokens_used", tokensUsed);
        result.put("rate", rate);
        result.put("estimated", estimated);
        result.put("model", model);
        result.put("updated_at", updatedAt);
        return result;
    }

    /** Return a WebUI event payload for the requested session. */
    public Map<String, Object> toEventPayload(String sessionId) {
        Map<String, Object> result = new LinkedHashMap<>(toMap());
        result.remove("schema_version");
        result.put("event_type", "context.usage");
        result.put("session_id", sessionId);
        return result;
    }

    private static int integer(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0D;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
