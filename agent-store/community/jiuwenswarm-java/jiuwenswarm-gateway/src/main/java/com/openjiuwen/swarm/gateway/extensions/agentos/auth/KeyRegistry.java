/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory SSH public-key fingerprint → identity registry.
 *
 * <p>Mirrors Python's {@code KeyRegistry} class in
 * {@code extensions/agentos/auth/ssh_key_registry.py}.
 *
 * @since 0.2.0
 */
public class KeyRegistry {

    private final Map<String, KeyRegistryEntry> entries = new ConcurrentHashMap<>();

    /**
     * Register or overwrite one public-key mapping.
     */
    public void register(KeyRegistryEntry entry) {
        entries.put(entry.getFingerprint(), entry);
    }

    /**
     * Look up by fingerprint; drop and return {@code null} when expired.
     */
    public KeyRegistryEntry lookup(String fingerprint) {
        KeyRegistryEntry entry = entries.get(fingerprint);
        if (entry == null) {
            return null;
        }
        if (entry.isExpired()) {
            entries.remove(fingerprint);
            return null;
        }
        return entry;
    }

    /**
     * Revoke one registration. Return {@code true} when an entry was removed.
     */
    public boolean revoke(String fingerprint) {
        return entries.remove(fingerprint) != null;
    }

    /**
     * Remove expired entries. Return the number removed.
     */
    public int cleanupExpired() {
        int removed = 0;
        for (Map.Entry<String, KeyRegistryEntry> e : entries.entrySet()) {
            if (e.getValue().isExpired()) {
                entries.remove(e.getKey());
                removed++;
            }
        }
        return removed;
    }
}
