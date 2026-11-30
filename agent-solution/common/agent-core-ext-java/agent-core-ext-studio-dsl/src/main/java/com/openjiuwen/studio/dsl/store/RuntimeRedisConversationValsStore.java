/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * {@link RuntimeRedisClient}-backed store matching Python workflow Start Redis keys
 * ({@code global.vals.*}). Soft-fails JSON parse and common unchecked client errors
 * (Python Start soft-fail); other failures propagate.
 *
 * @since 0.1.2
 */
public final class RuntimeRedisConversationValsStore implements ConversationValsStore {
    private static final Logger LOG = Logger.getLogger(RuntimeRedisConversationValsStore.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RuntimeRedisClient redis;

    /**
     * RuntimeRedisConversationValsStore.
     *
     * @param redis installed RuntimeRedisClient
     */
    public RuntimeRedisConversationValsStore(RuntimeRedisClient redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    @Override
    public Map<String, Object> getMap(String key) {
        try {
            Object rawObj = redis.get(key);
            String raw = rawObj == null ? "" : String.valueOf(rawObj);
            if (raw.isBlank()) {
                return Map.of();
            }
            Map<String, Object> parsed = MAPPER.readValue(raw, MAP_TYPE);
            return parsed == null ? Map.of() : new LinkedHashMap<>(parsed);
        } catch (JsonProcessingException
                | IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            LOG.log(Level.WARNING, "Failed to get session vals from redis: " + e.getMessage(), e);
            return Map.of();
        }
    }

    @Override
    public void setMap(String key, Map<String, Object> values, long ttlSeconds) {
        try {
            String json = MAPPER.writeValueAsString(values == null ? Map.of() : values);
            long ttl = Math.max(1L, ttlSeconds);
            redis.setex(key, ttl, json);
        } catch (JsonProcessingException
                | IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            LOG.log(Level.WARNING, "Failed to save session vals to redis: " + e.getMessage(), e);
        }
    }
}
