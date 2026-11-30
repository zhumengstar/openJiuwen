/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.testsupport;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 测试专用 RuntimeRedisClient 装配（FEAT-053 统一接入的测试替身）。
 *
 * <p>供 {@code @SpringBootTest} 完整上下文使用：以 {@link EdpaFakeRedisClient}
 * （内存实现，支持 SessionStateStore 两段冻结 Lua 的 CAS 语义）作为统一 Redis
 * 实例，避免测试环境依赖真实 Redis 服务。经 {@code @Import} 显式引入本类后方可生效。</p>
 *
 * <p>配套要求：测试类以 {@code @TestPropertySource} 覆盖
 * {@code openjiuwen.service.middleware.checkpointer.type=in_memory}，使 A2A
 * TaskStore 走原生内存实现、且默认 Jedis 实现（{@code @ConditionalOnProperty
 * type=redis}）不激活，仅保留 engine 五条存储路径经由本替身供给。</p>
 *
 * @since 2026-10-08
 */
@TestConfiguration(proxyBeanMethods = false)
public class EdpaFakeRedisConfig {
    /**
     * 提供内存版统一 Redis 客户端替身。
     *
     * @return 内存实现的 RuntimeRedisClient（支持 EDPA CAS 脚本语义）
     */
    @Bean
    public RuntimeRedisClient runtimeRedisClient() {
        return new EdpaFakeRedisClient();
    }
}