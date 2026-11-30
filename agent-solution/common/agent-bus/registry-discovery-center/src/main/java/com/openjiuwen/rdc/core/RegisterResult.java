/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.time.Instant;

/**
 * A1 registration answer (FEAT-048 L2 §2.1): the derived stable instance
 * identity plus the heartbeat contract the agent must obey.
 *
 * @param agentId the registered agent identifier
 * @param serviceId the logical service identifier (default agentId)
 * @param instanceId the derived stable instance identifier
 * @param heartbeat the heartbeat parameters to obey
 * @param registeredAt the server-side registration timestamp (ISO-8601)
 * @since 0.1.0 (2026)
 */
public record RegisterResult(String agentId, String serviceId, String instanceId, HeartbeatPolicy heartbeat,
        Instant registeredAt) {
    // 仅规范构造器，无额外成员。
}
