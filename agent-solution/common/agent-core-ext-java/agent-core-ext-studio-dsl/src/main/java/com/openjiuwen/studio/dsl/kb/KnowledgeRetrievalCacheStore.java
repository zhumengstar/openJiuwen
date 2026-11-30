/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.Map;

/**
 * Redis / in-memory cache for knowledge retrieval image &amp; file virtual IDs
 * (Python {@code KNOWLEDGE_IMAGE_CACHE_PREFIX} / {@code KNOWLEDGE_FILE_CACHE_PREFIX}).
 *
 * <p>Uses {@link StudioDslRedisAccess#requireRedisClient()}. Soft-fails common unchecked
 * Redis client errors to process memory.
 *
 * @since 2026-08-26
 */
public final class KnowledgeRetrievalCacheStore {
    /**
     * IMAGE_PREFIX.
     *
     * @since 0.1.0
     */
    public static final String IMAGE_PREFIX = "knowledge:image:";

    /**
     * FILE_PREFIX.
     *
     * @since 0.1.0
     */
    public static final String FILE_PREFIX = "knowledge:file:";

    private static final Logger LOG = Logger.getLogger(KnowledgeRetrievalCacheStore.class.getName());
    private static final ConcurrentHashMap<String, String> MEMORY = new ConcurrentHashMap<>();

    private KnowledgeRetrievalCacheStore() {
        throw new AssertionError("no KnowledgeRetrievalCacheStore instances");
    }

    /**
     * Clear in-memory cache (tests).
     *
     * @since 0.1.0
     */
    public static void clearMemory() {
        MEMORY.clear();
    }

    /**
     * defaultTtlSeconds.
     *
     * @return TTL seconds from env {@code KNOWLEDGE_RETRIEVAL_IMAGE_VALIDITY_DAYS} (default 7).
     */
    public static int defaultTtlSeconds() {
        int days = 7;
        String env = System.getenv("KNOWLEDGE_RETRIEVAL_IMAGE_VALIDITY_DAYS");
        if (env == null || env.isBlank()) {
            env = System.getProperty("knowledge.retrieval.image.validity.days");
        }
        if (env != null && !env.isBlank()) {
            try {
                days = Integer.parseInt(env.trim());
            } catch (NumberFormatException ignored) {
                days = 7;
            }
        }
        return Math.max(days, 1) * 24 * 60 * 60;
    }

    /**
     * set.
     *
     * @param key full redis key
     * @param value cache payload
     * @param ttlSeconds TTL
     */
    public static void set(String key, String value, int ttlSeconds) {
        if (key == null || key.isBlank() || value == null) {
            return;
        }
        RuntimeRedisClient redis = StudioDslRedisAccess.requireRedisClient();
        try {
            redis.setex(key, Math.max(1, ttlSeconds), value);
            return;
        } catch (IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            LOG.log(Level.WARNING, "Failed to cache knowledge key=" + key + ": " + e.getMessage(), e);
        }
        MEMORY.put(key, value);
    }

    /**
     * get.
     *
     * @param key key
     * @return cached value when present
     */
    public static Optional<String> get(String key) {
        RuntimeRedisClient redis = StudioDslRedisAccess.requireRedisClient();
        try {
            Object raw = redis.get(key);
            if (raw == null) {
                return Optional.empty();
            }
            return Optional.of(String.valueOf(raw));
        } catch (IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            LOG.log(Level.WARNING, "Failed to read knowledge cache key=" + key + ": " + e.getMessage(), e);
        }
        return Optional.ofNullable(MEMORY.get(key));
    }

    /**
     * Expose memory map for tests.
     *
     * @return result
     * @since 0.1.0
     */
    static Map<String, String> memorySnapshot() {
        return Map.copyOf(MEMORY);
    }
}
