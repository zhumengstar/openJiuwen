/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.controllerir;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * studio-dsl 统一 Redis 装配（与 EDPA {@code EdpaRedisAccessConfiguration} 同源约定）。
 *
 * <p>IR 工作流运行期（ConversationVals / Questioner trace / KB 缓存）经
 * {@code StudioDslRedisAccess.requireRedisClient()} 取统一实例——本类在启动期从
 * agent-runtime 适配层的自动装配（{@code openjiuwen.service.middleware.checkpointer.type=redis}
 * 激活，连接参数 {@code middleware.redis.default.*}）取 {@link RuntimeRedisClient}
 * 并静态安装，上下文关闭期卸载。本类不创建任何 Redis 连接（连接创建、池化归适配层）。</p>
 *
 * @since 0.1.2
 */
@Configuration(proxyBeanMethods = false)
public class ControllerIrRedisConfiguration {
    /**
     * 统一实例安装点：bean 创建即 install，上下文关闭（{@link DisposableBean}）即 uninstall。
     * 统一实例缺失（middleware 配置未生效 / classpath 缺 Jedis）时启动失败并给出装配指引。
     *
     * @param redisClientProvider 统一接口 Bean 的 ObjectProvider（默认原生实现或企业插件实现）
     * @return 安装生命周期标记（handler 装配经参数依赖它保证 install 先行）
     */
    @Bean
    public ControllerIrRedisInstaller controllerIrRedisInstaller(
            ObjectProvider<RuntimeRedisClient> redisClientProvider) {
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient == null) {
            throw new IllegalStateException("CONTROLLER-IR-REDIS-CLIENT-MISSING: 统一 Redis 实例缺失。"
                    + "controller-ir demo 运行期（IR 工作流 ConversationVals/Questioner/KB）经 "
                    + "StudioDslRedisAccess 取统一实例，必须配置 "
                    + "openjiuwen.service.middleware.checkpointer.type=redis（激活默认原生实现）"
                    + "并配置 openjiuwen.service.middleware.redis.default.* 连接参数（与 EDPA 同源）。");
        }
        StudioDslRedisAccess.install(redisClient);
        return new ControllerIrRedisInstaller();
    }

    /**
     * install/uninstall 生命周期标记（无状态，仅承载 {@link DisposableBean}）。
     */
    static final class ControllerIrRedisInstaller implements DisposableBean {
        @Override
        public void destroy() {
            StudioDslRedisAccess.uninstall();
        }
    }
}
