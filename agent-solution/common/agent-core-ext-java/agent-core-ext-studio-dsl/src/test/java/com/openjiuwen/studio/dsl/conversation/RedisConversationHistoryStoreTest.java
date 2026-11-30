/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.config.StudioFakeRedisClient;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis 会话历史存储：Python {@code agentBuilder:conversation} 的 Java 宿主等价物
 * （key 前缀隔离、JSON messageList、soft-fail、尾部裁剪）。
 *
 * @since 0.1.3
 */
class RedisConversationHistoryStoreTest {
    private static Map<String, Object> entry(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    @Test
    void saveAndLoadRoundTripUsesPrefixedKey() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);
        List<Map<String, Object>> history = List.of(
                entry("user", "上一轮提问"), entry("assistant", "上一轮回答"));

        store.save("conv-r1", history);

        assertThat(redis.exists("studio-dsl:conversation:conv-r1")).isTrue();
        assertThat(store.load("conv-r1")).containsExactlyElementsOf(history);
    }

    @Test
    void loadMissingOrMalformedValueReturnsEmpty() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);

        assertThat(store.load("conv-missing")).isEmpty();

        redis.set("studio-dsl:conversation:conv-bad", "not-json");
        assertThat(store.load("conv-bad")).isEmpty();
    }

    @Test
    void loadReadsByteArrayValues() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);
        redis.setex("studio-dsl:conversation:conv-bytes", 60L,
                "[{\"role\":\"user\",\"content\":\"历史\"}]");

        assertThat(store.load("conv-bytes")).containsExactly(entry("user", "历史"));
    }

    @Test
    void saveTrimsToMaxMessagesFromTail() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);
        List<Map<String, Object>> history = new ArrayList<>();
        for (int i = 0; i < InMemoryConversationHistoryStore.MAX_MESSAGES + 5; i++) {
            history.add(entry("user", "m" + i));
        }

        store.save("conv-trim", history);

        List<Map<String, Object>> loaded = store.load("conv-trim");
        assertThat(loaded).hasSize(InMemoryConversationHistoryStore.MAX_MESSAGES);
        assertThat(loaded.get(0).get("content")).isEqualTo("m5");
        assertThat(loaded.get(loaded.size() - 1).get("content"))
                .isEqualTo("m" + (InMemoryConversationHistoryStore.MAX_MESSAGES + 4));
    }

    @Test
    void clearRemovesConversationKey() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);
        store.save("conv-clear", List.of(entry("user", "历史")));

        store.clear("conv-clear");

        assertThat(store.load("conv-clear")).isEmpty();
    }

    @Test
    void blankConversationIdIsIgnored() {
        StudioFakeRedisClient redis = new StudioFakeRedisClient();
        RedisConversationHistoryStore store = new RedisConversationHistoryStore(redis);

        store.save("", List.of(entry("user", "历史")));

        assertThat(store.load("")).isEmpty();
    }
}
