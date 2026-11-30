/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory SSH fingerprint registry with lazy expiry. */
public final class KeyRegistry {
    private final Map<String, KeyRegistryEntry> entries = new ConcurrentHashMap<>();
    private final Clock clock;

    public KeyRegistry() { this(Clock.systemUTC()); }
    public KeyRegistry(Clock clock) { this.clock = clock; }

    public void register(KeyRegistryEntry entry) {
        if (entry == null || entry.fingerprint() == null || entry.fingerprint().isBlank()) {
            throw new IllegalArgumentException("fingerprint cannot be blank");
        }
        entries.put(entry.fingerprint(), entry);
    }

    public Optional<KeyRegistryEntry> lookup(String fingerprint) {
        KeyRegistryEntry entry = entries.get(fingerprint);
        if (entry == null) return Optional.empty();
        if (expired(entry)) {
            entries.remove(fingerprint, entry);
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    public boolean revoke(String fingerprint) {
        return entries.remove(fingerprint) != null;
    }

    public int cleanupExpired() {
        int before = entries.size();
        entries.entrySet().removeIf(item -> expired(item.getValue()));
        return before - entries.size();
    }

    private boolean expired(KeyRegistryEntry entry) {
        return entry.expiresAt() != null && clock.millis() / 1000.0 >= entry.expiresAt();
    }
}
