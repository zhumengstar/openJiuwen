/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.conversation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Redis-backed {@link ConversationHistoryStore} — host-side equivalent of the Python platform's
 * {@code ConversationManager} ({@code agentBuilder:conversation} key, JSON {@code messageList}).
 *
 * <p>Uses the unified {@link RuntimeRedisClient} installed by the host through
 * {@code StudioDslRedisAccess} — no self-managed Jedis connections. Key layout
 * {@code studio-dsl:conversation:<conversationId>} (configurable prefix) so the Java host store
 * never collides with the Python platform's keys when both share one Redis instance. Failures
 * are soft (warning + empty/no-op), matching Python {@code _load_conversation_data}.</p>
 *
 * @since 0.1.3
 */
public final class RedisConversationHistoryStore implements ConversationHistoryStore {
    /**
     * Default key prefix (distinct from the Python host's {@code agentBuilder:conversation}).
     */
    public static final String DEFAULT_KEY_PREFIX = "studio-dsl:conversation:";

    /**
     * Default TTL in seconds (24h, Python {@code CONVERSATION_TTL_SECONDS} default).
     */
    public static final int DEFAULT_TTL_SECONDS = 24 * 60 * 60;

    private static final Logger LOG = Logger.getLogger(RedisConversationHistoryStore.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> HISTORY_TYPE =
            new TypeReference<>() {};

    private final RuntimeRedisClient redis;
    private final String keyPrefix;
    private final int ttlSeconds;

    /**
     * Store with the default prefix/TTL.
     *
     * @param redis unified Redis client
     * @since 0.1.3
     */
    public RedisConversationHistoryStore(RuntimeRedisClient redis) {
        this(redis, DEFAULT_KEY_PREFIX, DEFAULT_TTL_SECONDS);
    }

    /**
     * Store with an explicit prefix/TTL.
     *
     * @param redis      unified Redis client
     * @param keyPrefix  key prefix (null/blank → {@link #DEFAULT_KEY_PREFIX})
     * @param ttlSeconds TTL seconds (non-positive → {@link #DEFAULT_TTL_SECONDS})
     * @since 0.1.3
     */
    public RedisConversationHistoryStore(RuntimeRedisClient redis, String keyPrefix, int ttlSeconds) {
        if (redis == null) {
            throw new IllegalArgumentException("redis must not be null");
        }
        this.redis = redis;
        this.keyPrefix = keyPrefix == null || keyPrefix.isBlank() ? DEFAULT_KEY_PREFIX : keyPrefix;
        this.ttlSeconds = ttlSeconds > 0 ? ttlSeconds : DEFAULT_TTL_SECONDS;
    }

    @Override
    public List<Map<String, Object>> load(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        try {
            Object raw = redis.get(key(conversationId));
            if (raw == null) {
                return List.of();
            }
            String text = raw instanceof byte[] bytes
                    ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(raw);
            List<Map<String, Object>> history = MAPPER.readValue(text, HISTORY_TYPE);
            return history == null ? List.of() : history;
        } catch (RuntimeException | JsonProcessingException e) {
            LOG.log(Level.WARNING, "Failed to load conversation history for "
                    + conversationId + ": " + e.getMessage(), e);
            return List.of();
        }
    }

    @Override
    public void save(String conversationId, List<Map<String, Object>> messages) {
        if (conversationId == null || conversationId.isBlank() || messages == null || messages.isEmpty()) {
            return;
        }
        try {
            List<Map<String, Object>> trimmed = trim(messages);
            redis.setex(key(conversationId), ttlSeconds, MAPPER.writeValueAsString(trimmed));
        } catch (RuntimeException | JsonProcessingException e) {
            LOG.log(Level.WARNING, "Failed to save conversation history for "
                    + conversationId + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void clear(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            redis.del(key(conversationId));
        } catch (RuntimeException e) { // NOSONAR: java:S2221 - 兜底：Redis 客户端为宿主 SPI（Jedis 等实现），清理失败须软降级
            LOG.log(Level.WARNING, "Failed to clear conversation history for "
                    + conversationId + ": " + e.getMessage(), e);
        }
    }

    private String key(String conversationId) {
        return keyPrefix + conversationId;
    }

    private static List<Map<String, Object>> trim(List<Map<String, Object>> messages) {
        if (messages.size() <= InMemoryConversationHistoryStore.MAX_MESSAGES) {
            return new ArrayList<>(messages);
        }
        return new ArrayList<>(messages.subList(
                messages.size() - InMemoryConversationHistoryStore.MAX_MESSAGES, messages.size()));
    }
}
