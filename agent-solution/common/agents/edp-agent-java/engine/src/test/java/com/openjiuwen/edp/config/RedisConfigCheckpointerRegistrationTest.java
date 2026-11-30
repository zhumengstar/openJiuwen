/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.extensions.checkpointer.redis.RedisCheckpointer;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * RedisConfig 壳化后的 Checkpointer 注册测试（FEAT-053 §4.2）。
 *
 * <p>验证壳化 {@link RedisConfig} 经统一装配实例创建 {@link RedisCheckpointer}
 * 并注册为全局默认 Checkpointer（TTL 取 checkpointer-ttl-minutes、读时刷新语义
 * 由 conf 传递），不再自建 Lettuce/Jedis 连接；统一装配缺失时构造器注入失败。</p>
 *
 * @since 2026-09-18
 */
class RedisConfigCheckpointerRegistrationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EdpaRedisAccessConfiguration.class))
            .withConfiguration(AutoConfigurations.of(RedisConfig.class));

    /**
     * 复位全局静态（CheckpointerFactory 默认实例与统一装配安装点），避免测试间污染。
     */
    @AfterEach
    void resetGlobals() {
        CheckpointerFactory.setDefaultCheckpointer(null);
        EdpaRedisAccess.uninstall();
    }

    // 统一实例在场 → @PostConstruct 注册 RedisCheckpointer 为全局默认
    @Test
    void registersRedisCheckpointerFromUnifiedClient() {
        EdpaFakeRedisClient fakeClient = new EdpaFakeRedisClient();
        contextRunner
                .withPropertyValues("deep-agent.redis.checkpointer-ttl-minutes=45")
                .withBean(RuntimeRedisClient.class, () -> fakeClient)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RedisConfig.class);
                    Checkpointer registered = CheckpointerFactory.getCheckpointer();
                    assertInstanceOf(RedisCheckpointer.class, registered);
                    assertSame(fakeClient, EdpaRedisAccess.requireRedisClient());
                });
    }

    // 统一装配缺失 → 构造器注入失败，上下文启动失败
    @Test
    void missingUnifiedAccessFailsStartup() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RedisConfig.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("EdpaRedisAccess");
                });
    }
}
