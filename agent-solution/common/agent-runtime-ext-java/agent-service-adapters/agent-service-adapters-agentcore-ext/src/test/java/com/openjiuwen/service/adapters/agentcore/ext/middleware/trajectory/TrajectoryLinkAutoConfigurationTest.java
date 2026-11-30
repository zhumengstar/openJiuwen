/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.runtree.RunTreeRegistrar;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.AsyncTrajectoryWriter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * TrajectoryLinkAutoConfiguration 的装配条件测试：默认关闭零 Bean；enabled=true 但
 * Redis 缺失时 WARN 保持关闭（V-8）；enabled=true 且 Redis 可用时正常装配。
 */
class TrajectoryLinkAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TrajectoryLinkAutoConfiguration.class));

    @Test
    void noBeansWhenDisabled() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(TraceContextCarrier.class);
            assertThat(context).doesNotHaveBean(RedisTrajectoryStore.class);
            assertThat(context).doesNotHaveBean(AsyncTrajectoryWriter.class);
        });
    }

    @Test
    void carrierOnlyWhenEnabledWithoutRedis() {
        runner.withPropertyValues("openjiuwen.service.trajectory.link.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(TraceContextCarrier.class);
            // V-8：Redis 缺失时 RedisAssembly 整体不装配（@ConditionalOnBean）
            assertThat(context).doesNotHaveBean(RedisTrajectoryStore.class);
            assertThat(context).doesNotHaveBean(AsyncTrajectoryWriter.class);
            assertThat(context).doesNotHaveBean(
                    org.springframework.boot.web.servlet.FilterRegistrationBean.class);
        });
    }

    @Test
    void fullAssemblyWhenEnabledWithRedis() {
        // provider 以 auto-config 形态注册（模拟生产时序：@ConditionalOnBean 求值时
        // provider 的 bean definition 已注册，而非 withBean 的用户定义先行形态）
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TrajectoryLinkAutoConfiguration.class,
                        StubRedisProviderAutoConfiguration.class))
                .withPropertyValues("openjiuwen.service.trajectory.link.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(RunTreeRegistrar.class);
                    assertThat(context).hasSingleBean(TraceContextCarrier.class);
                    assertThat(context).hasSingleBean(RedisTrajectoryStore.class);
                    assertThat(context).hasSingleBean(AsyncTrajectoryWriter.class);
                    assertThat(context.getBeanProvider(
                            org.springframework.boot.web.servlet.FilterRegistrationBean.class).getIfAvailable()
                            instanceof org.springframework.boot.web.servlet.FilterRegistrationBean).isTrue();
                });
    }

    @Test
    void autoConfigureAfterPointsAtRealProviderClass() {
        // FQN 反射钉：runtime-java 侧重命名/搬包 provider 时立刻红（防 G1 静默回归）
        String fqn = "com.openjiuwen.service.adapters.common.middleware.redis.RedisMiddlewareAutoConfiguration";
        org.springframework.boot.autoconfigure.AutoConfigureAfter ordering = TrajectoryLinkAutoConfiguration.class
                .getAnnotation(org.springframework.boot.autoconfigure.AutoConfigureAfter.class);
        assertThat(ordering.name()).contains(fqn);
        assertThat(org.springframework.util.ClassUtils.isPresent(fqn, getClass().getClassLoader())).isTrue();
    }

    /** 以 auto-configuration 形态提供 RuntimeRedisClient 的 stub（模拟生产 provider 时序）。 */
    @AutoConfiguration
    @AutoConfigureBefore(TrajectoryLinkAutoConfiguration.class)
    static class StubRedisProviderAutoConfiguration {
        @Bean
        RuntimeRedisClient stubRedisClient() {
            return new FrozenRedisClientStub();
        }
    }
}
