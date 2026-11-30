/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

/**
 * EdpaLegacyRedisConfigGuard 单元测试（FEAT-053 §5.4，DEC-02：只报错，不映射）。
 *
 * <p>覆盖：残留键 fail-fast（错误码 + 全部键名 + 迁移指引）、业务键
 * checkpointer-ttl-minutes 不触发、键值绝不泄漏、环境变量 relaxed binding 形态可检出。</p>
 *
 * @since 2026-09-18
 */
class EdpaLegacyRedisConfigGuardTest {
    /**
     * 无任何 deep-agent.redis.* 键时放行。
     */
    @Test
    void cleanEnvironmentPasses() {
        MockEnvironment environment = new MockEnvironment();
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        assertDoesNotThrow(guard::assertNoLegacyRedisConfig);
    }

    /**
     * 单个残留键触发 fail-fast，错误码与键名均在消息中。
     */
    @Test
    void singleLegacyKeyFailsWithCodeAndKeyName() {
        MockEnvironment environment = new MockEnvironment().withProperty("deep-agent.redis.host", "legacy-host");
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, guard::assertNoLegacyRedisConfig);
        assertTrue(thrown.getMessage().contains("EDPA-LEGACY-REDIS-CONFIG-PRESENT"));
        assertTrue(thrown.getMessage().contains("deep-agent.redis.host"));
    }

    /**
     * 多个残留键时消息列出全部命中键名。
     */
    @Test
    void allPresentKeysListedInMessage() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("deep-agent.redis.mode", "single")
                .withProperty("deep-agent.redis.host", "legacy-host")
                .withProperty("deep-agent.redis.cluster.nodes", "node1:6379");
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, guard::assertNoLegacyRedisConfig);
        assertTrue(thrown.getMessage().contains("deep-agent.redis.mode"));
        assertTrue(thrown.getMessage().contains("deep-agent.redis.host"));
        assertTrue(thrown.getMessage().contains("deep-agent.redis.cluster.nodes"));
    }

    /**
     * 业务键 checkpointer-ttl-minutes 单独存在不触发；与残留键并存时亦不出现在键列表。
     */
    @Test
    void checkpointerTtlMinutesDoesNotTrigger() {
        MockEnvironment ttlOnly = new MockEnvironment()
                .withProperty("deep-agent.redis.checkpointer-ttl-minutes", "90");
        assertDoesNotThrow(() -> new EdpaLegacyRedisConfigGuard(ttlOnly).assertNoLegacyRedisConfig());

        MockEnvironment mixed = new MockEnvironment()
                .withProperty("deep-agent.redis.checkpointer-ttl-minutes", "90")
                .withProperty("deep-agent.redis.port", "6379");
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> new EdpaLegacyRedisConfigGuard(mixed).assertNoLegacyRedisConfig());
        assertTrue(thrown.getMessage().contains("deep-agent.redis.port"));
        // ttl 业务键不在残留键列表（迁移指引对其「保留有效」的说明不属于键列表，故断言键列表段精确到唯一键）
        assertTrue(thrown.getMessage().contains("连接配置残留：deep-agent.redis.port。"));
    }

    /**
     * 键值绝不泄漏：消息只含键名，不含 host/password 的值。
     */
    @Test
    void legacyValuesNeverLeakIntoMessage() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("deep-agent.redis.host", "legacy-host-value")
                .withProperty("deep-agent.redis.password", "legacy-secret-value");
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, guard::assertNoLegacyRedisConfig);
        assertTrue(thrown.getMessage().contains("deep-agent.redis.host"));
        assertTrue(thrown.getMessage().contains("deep-agent.redis.password"));
        assertFalse(thrown.getMessage().contains("legacy-host-value"));
        assertFalse(thrown.getMessage().contains("legacy-secret-value"));
    }

    /**
     * 环境变量 relaxed binding 形态（DEEP_AGENT_REDIS_HOST）同样可检出。
     */
    @Test
    void environmentVariableRelaxedFormDetected() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("testSystemEnvironment",
                Map.of("DEEP_AGENT_REDIS_HOST", "legacy-host")));
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, guard::assertNoLegacyRedisConfig);
        assertTrue(thrown.getMessage().contains("deep-agent.redis.host"));
    }

    /**
     * 迁移指引随错误消息输出（mode 映射与 sentinel 不支持提示）。
     */
    @Test
    void migrationGuidanceIncludedInMessage() {
        MockEnvironment environment = new MockEnvironment().withProperty("deep-agent.redis.mode", "single");
        EdpaLegacyRedisConfigGuard guard = new EdpaLegacyRedisConfigGuard(environment);
        IllegalStateException thrown = assertThrows(IllegalStateException.class, guard::assertNoLegacyRedisConfig);
        assertTrue(thrown.getMessage().contains("type=standalone"));
        assertTrue(thrown.getMessage().contains("sentinel"));
    }
}
