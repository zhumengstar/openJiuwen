/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

/** Maps an SSH public-key fingerprint to a business identity. */
public record KeyRegistryEntry(String fingerprint, String userId, String username, String source,
        String sessionId, Double expiresAt, double createdAt) {
}
