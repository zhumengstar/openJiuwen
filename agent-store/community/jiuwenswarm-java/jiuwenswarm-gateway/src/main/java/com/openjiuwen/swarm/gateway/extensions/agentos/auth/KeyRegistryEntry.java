/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

/**
 * Map an SSH public-key fingerprint to a business identity.
 *
 * <p>Mirrors Python's {@code KeyRegistryEntry} dataclass in
 * {@code extensions/agentos/auth/ssh_key_registry.py}.
 *
 * @since 0.2.0
 */
public class KeyRegistryEntry {

    private final String fingerprint;
    private final String userId;
    private final String username;
    private final String source;
    private final String sessionId;
    private final Double expiresAt;
    private final double createdAt;

    public KeyRegistryEntry(String fingerprint, String userId, String username,
                            String source, String sessionId, Double expiresAt, double createdAt) {
        this.fingerprint = fingerprint;
        this.userId = userId;
        this.username = username;
        this.source = source;
        this.sessionId = sessionId;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
    }

    public String getFingerprint() { return fingerprint; }
    public String getUserId() { return userId; }
    public String getUsername() { return username; }
    public String getSource() { return source; }
    public String getSessionId() { return sessionId; }
    public Double getExpiresAt() { return expiresAt; }
    public double getCreatedAt() { return createdAt; }

    public boolean isExpired() {
        if (expiresAt == null) {
            return false;
        }
        return System.currentTimeMillis() / 1000.0 >= expiresAt;
    }
}
