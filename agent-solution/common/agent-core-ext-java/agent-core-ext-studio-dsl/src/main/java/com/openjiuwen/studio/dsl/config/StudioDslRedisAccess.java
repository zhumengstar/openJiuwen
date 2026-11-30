/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.config;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * studio-dsl 统一 Redis 实例供给（对齐 EDPA {@code EdpaRedisAccess} / Python Redis 必配）。
 *
 * <p>宿主在 bootstrap 安装 agent-runtime 适配层提供的 {@link RuntimeRedisClient}；
 * ConversationVals / Questioner / KB 经 {@link #requireRedisClient()} 取同一实例，
 * 不各自建连、不解析 {@code REDIS_HOST}。未装配即取用时 fail-fast。</p>
 *
 * @since 0.1.2
 */
public final class StudioDslRedisAccess {
    private static final AtomicReference<RuntimeRedisClient> INSTALLED = new AtomicReference<>();

    private StudioDslRedisAccess() {
        throw new AssertionError("no StudioDslRedisAccess instances");
    }

    /**
     * 取已装配的统一实例。
     *
     * @return installed client
     * @throws IllegalStateException when install has not been called
     */
    public static RuntimeRedisClient requireRedisClient() {
        RuntimeRedisClient client = INSTALLED.get();
        if (client == null) {
            throw new IllegalStateException("STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE: 统一 Redis 装配未生效。"
                    + "请在宿主 bootstrap 调用 StudioDslRedisAccess.install(RuntimeRedisClient)，"
                    + "连接参数走 openjiuwen.service.middleware.redis.*（与 EDPA 同源）；"
                    + "禁止依赖空白 REDIS_HOST 自建 Jedis。单测请 install Fake 或 ConversationValsStores.setDefault。");
        }
        return client;
    }

    /**
     * 静态安装统一实例（宿主装配期 / 测试）。
     *
     * @param redisClient non-null client
     */
    public static void install(RuntimeRedisClient redisClient) {
        INSTALLED.set(Objects.requireNonNull(redisClient, "redisClient"));
    }

    /**
     * 静态卸载（应用关闭与测试隔离）。
     */
    public static void uninstall() {
        INSTALLED.set(null);
    }

    /**
     * Whether a client is currently installed (tests / optional probes).
     *
     * @return true when install has been called
     */
    public static boolean isInstalled() {
        return INSTALLED.get() != null;
    }
}
