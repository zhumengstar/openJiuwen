/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.time.Instant;

/**
 * A2 heartbeat answer (FEAT-048 L2 §2.1): acknowledges the instance and
 * carries the possibly adjusted heartbeat policy. A 404 answer is the
 * re-registration signal and never reaches this shape.
 *
 * @param instanceId the acknowledged instance identifier
 * @param heartbeat the possibly adjusted heartbeat parameters
 * @param serverTime the server-side answer timestamp (ISO-8601)
 * @since 0.1.0 (2026)
 */
public record HeartbeatResult(String instanceId, HeartbeatPolicy heartbeat, Instant serverTime) {
    // 仅规范构造器，无额外成员。
}
