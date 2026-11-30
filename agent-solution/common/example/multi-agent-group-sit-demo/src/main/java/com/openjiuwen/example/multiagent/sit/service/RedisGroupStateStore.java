/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multiagent.sit.service;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.multiagent.bridge.GroupStateStore;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * Redis-backed, conversation-scoped group state store for the MA-031-05-08 fixture.
 *
 * @since 0.1.1
 */
public final class RedisGroupStateStore implements GroupStateStore {
    private static final String KEY_PREFIX = "sit:feat031:group-state:v1:";
    private static final Type STATE_MAP_TYPE = new TypeToken<Map<String, Object>>() { }.getType();
    private static final Gson GSON = new Gson();

    private final RuntimeRedisClient redisClient;
    private final long ttlSeconds;

    /**
     * Creates a store that shares the runtime Redis connection and state-cache TTL.
     *
     * @param redisClient runtime Redis facade
     * @param ttlSeconds state lifetime in seconds
     */
    public RedisGroupStateStore(RuntimeRedisClient redisClient, long ttlSeconds) {
        if (redisClient == null) {
            throw new IllegalArgumentException("redisClient must not be null");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be greater than 0");
        }
        this.redisClient = redisClient;
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public void save(String conversationId, AgentGroupState state) {
        if (conversationId == null || state == null) {
            return;
        }
        redisClient.setex(key(conversationId), ttlSeconds, GSON.toJson(state.toDict()));
    }

    @Override
    public AgentGroupState take(String conversationId) {
        if (conversationId == null) {
            return null;
        }
        String key = key(conversationId);
        Object stored = redisClient.get(key);
        if (stored == null) {
            return null;
        }
        String json = stored instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(stored);
        try {
            Map<String, Object> state = GSON.fromJson(json, STATE_MAP_TYPE);
            AgentGroupState restored = AgentGroupState.fromDict(state);
            redisClient.del(key);
            return restored;
        } catch (JsonParseException | ClassCastException e) {
            throw new IllegalStateException("Invalid persisted multi-agent group state", e);
        }
    }

    @Override
    public void remove(String conversationId) {
        if (conversationId != null) {
            redisClient.del(key(conversationId));
        }
    }

    private static String key(String conversationId) {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(conversationId.getBytes(StandardCharsets.UTF_8));
        return KEY_PREFIX + encoded;
    }
}
