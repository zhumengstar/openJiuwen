/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * EdpaRedisAccessConfiguration 装配测试（FEAT-053 §4.1 fail-fast 三件套）。
 *
 * <p>覆盖：统一接口 Bean 缺失 → 启动失败（EDPA-REDIS-CLIENT-MISSING）；
 * 旧配置残留 → 守卫优先拦截（EDPA-LEGACY-REDIS-CONFIG-PRESENT，即使统一实例在场）；
 * 统一接口 Bean 在场 → 装配成功并静态安装同一实例。</p>
 *
 * @since 2026-09-18
 */
class EdpaRedisAccessConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EdpaRedisAccessConfiguration.class));

    @AfterEach
    void uninstallFakeClient() {
        EdpaRedisAccess.uninstall();
    }

    // 统一接口 Bean 缺失 → 启动失败并提示装配前置条件
    @Test
    void missingRedisClientBeanFailsStartup() {
        contextRunner.run(context -> assertThat(context.getStartupFailure())
                .hasStackTraceContaining("EDPA-REDIS-CLIENT-MISSING"));
    }

    // 旧配置残留优先拦截（即使统一接口 Bean 在场）
    @Test
    void legacyRedisConfigFailsStartupBeforeClientCheck() {
        EdpaFakeRedisClient fakeClient = new EdpaFakeRedisClient();
        contextRunner
                .withBean(RuntimeRedisClient.class, () -> fakeClient)
                .withPropertyValues("deep-agent.redis.host=old-private-host")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasStackTraceContaining("EDPA-LEGACY-REDIS-CONFIG-PRESENT"));
    }

    // 统一接口 Bean 在场 → 装配成功并静态安装同一实例
    @Test
    void redisClientBeanInstallsUnifiedAccess() {
        EdpaFakeRedisClient fakeClient = new EdpaFakeRedisClient();
        contextRunner
                .withBean(RuntimeRedisClient.class, () -> fakeClient)
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNull();
                    assertThat(context).hasSingleBean(EdpaLegacyRedisConfigGuard.class);
                    assertThat(context).hasSingleBean(EdpaRedisAccess.class);
                    assertSame(fakeClient, context.getBean(EdpaRedisAccess.class).redisClient());
                    assertSame(fakeClient, EdpaRedisAccess.requireRedisClient());
                });
    }
}
