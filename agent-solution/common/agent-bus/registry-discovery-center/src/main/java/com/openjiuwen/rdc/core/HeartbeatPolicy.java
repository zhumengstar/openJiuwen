/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Heartbeat contract issued by the server on A1/A2 answers (FEAT-048 L2
 * §3.1): the agent obeys the issued interval and the removal window.
 * Server-configurable and dynamically adjustable via the A2 answer.
 *
 * @param intervalSeconds desired seconds between heartbeats
 * @param ttlSeconds server-side removal window in seconds
 * @since 0.1.0 (2026)
 */
public record HeartbeatPolicy(int intervalSeconds, int ttlSeconds) {

    /**
     * L2 default policy: heartbeat every 10s, removal window 30s.
     */
    public static final HeartbeatPolicy DEFAULT = new HeartbeatPolicy(10, 30);

    /**
     * Validates the policy bounds at configuration time.
     *
     * @throws IllegalArgumentException when either value is not positive
     */
    public HeartbeatPolicy {
        if (intervalSeconds <= 0 || ttlSeconds <= 0) {
            throw new IllegalArgumentException(
                    "heartbeat intervalSeconds and ttlSeconds must be positive");
        }
    }
}
