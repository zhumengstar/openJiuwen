/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Target channel + session for a cron job.
 *
 * <p>Mirrors Python's {@code CronTarget} ({@code @dataclass(frozen=True)}) from {@code jiuwenclaw.gateway.cron.models}.
 * Immutable (the Python dataclass is frozen); Java mirrors this with final fields and no setters.
 *
 * @since 0.2.0
 */
public final class CronTarget {

    private final String channelId;
    private final String sessionId;

    public CronTarget(String channelId, String sessionId) {
        this.channelId = Objects.requireNonNull(channelId, "channel_id is required").strip();
        this.sessionId = sessionId != null ? sessionId.strip() : null;
    }

    /**
     * Serialize to a {@code {channel_id, session_id}} map.
     *
     * @since 0.2.0
     */
    public Map<String, Object> toDict() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channel_id", channelId);
        m.put("session_id", sessionId);
        return m;
    }

    /**
     * Deserialize from a map (requires {@code channel_id}).
     *
     * @param data source map
     * @return a new {@link CronTarget}
     * @since 0.2.0
     */
    public static CronTarget fromDict(Map<String, Object> data) {
        Object raw = data.get("channel_id");
        if (raw == null || String.valueOf(raw).isBlank()) {
            throw new IllegalArgumentException("target.channel_id is required");
        }
        String channelId = String.valueOf(raw).strip();
        Object sidRaw = data.get("session_id");
        String sessionId = sidRaw instanceof String s ? s.strip() : null;
        return new CronTarget(channelId, sessionId);
    }

    public String getChannelId() {
        return channelId;
    }

    public String getSessionId() {
        return sessionId;
    }
}
