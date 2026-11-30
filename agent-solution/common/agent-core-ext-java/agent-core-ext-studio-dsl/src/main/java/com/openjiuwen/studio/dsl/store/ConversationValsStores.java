/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.store;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;

/**
 * Process-wide store accessor (Python {@code get_redis_client()} analogue).
 *
 * <p>Resolution order: explicit {@link #setDefault}, else
 * {@link RuntimeRedisConversationValsStore} over {@link StudioDslRedisAccess#requireRedisClient()}.
 * No env/{@code REDIS_HOST} self-connect; uninstalled client fail-fast.
 * {@link #memoryStore()} is for explicit test injection only.
 *
 * @since 2026-08-25
 */
public final class ConversationValsStores {
    private static final InMemoryConversationValsStore MEMORY = new InMemoryConversationValsStore();
    private static volatile ConversationValsStore override;
    private static volatile ConversationValsStore redisStore;
    private static volatile RuntimeRedisClient redisStoreClient;

    private ConversationValsStores() {
        throw new AssertionError("no ConversationValsStores instances");
    }

    /**
     * setDefault.
     *
     * @param store store (null clears override)
     */
    public static void setDefault(ConversationValsStore store) {
        override = store;
    }

    /**
     * get — same role as Python workflow {@code get_redis_client()}.
     *
     * @return result
     * @throws IllegalStateException when no override and Redis client not installed
     */
    public static ConversationValsStore get() {
        ConversationValsStore o = override;
        if (o != null) {
            return o;
        }
        RuntimeRedisClient client = StudioDslRedisAccess.requireRedisClient();
        ConversationValsStore cached = redisStore;
        if (cached != null && client == redisStoreClient) {
            return cached;
        }
        synchronized (ConversationValsStores.class) {
            if (redisStore != null && client == redisStoreClient) {
                return redisStore;
            }
            redisStore = new RuntimeRedisConversationValsStore(client);
            redisStoreClient = client;
            return redisStore;
        }
    }

    /**
     * memoryStore — shared in-memory instance for explicit test injection via {@link #setDefault}.
     *
     * @return result
     */
    public static InMemoryConversationValsStore memoryStore() {
        return MEMORY;
    }
}
