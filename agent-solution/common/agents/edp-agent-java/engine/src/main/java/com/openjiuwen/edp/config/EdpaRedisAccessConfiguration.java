/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.config;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 统一访问配置与实例供给（FEAT-053 §4.1）。
 *
 * <p>EDPA 装配期 fail-fast 三件套的装配入口：先经 {@link EdpaLegacyRedisConfigGuard}
 * 拦截旧 {@code deep-agent.redis.*} 连接类键残留（DEC-02），再经
 * {@code ObjectProvider} 判定统一接口 Bean 存在性（缺失即启动失败并提示装配前置条件），
 * 最后静态安装 {@link EdpaRedisAccess} 供五条存储路径取用。
 * 本类不创建任何 Redis 客户端（连接创建、池化、实现选型归 agent-runtime 适配层）。</p>
 *
 * <p>装配时机保证：{@code EdpEngineConfiguration} 以字段注入依赖 {@link EdpaRedisAccess}，
 * 确保 {@code edpaAssemblyResult} 的 performInit（单实例/多实例）晚于本类的静态安装；
 * {@code RedisConfig} 以构造器注入依赖 {@link EdpaRedisAccess}，确保 Checkpointer 注册
 * 亦晚于统一装配。</p>
 *
 * @since 2026-09-18
 */
@Configuration(proxyBeanMethods = false)
public class EdpaRedisAccessConfiguration {
    /**
     * 旧私有 Redis 配置残留检测器（只报错，不映射）。
     *
     * @param environment Spring 环境
     * @return 残留检测器实例
     */
    @Bean
    public EdpaLegacyRedisConfigGuard edpaLegacyRedisConfigGuard(Environment environment) {
        return new EdpaLegacyRedisConfigGuard(environment);
    }

    /**
     * 五条存储路径的统一实例供给：先拦截旧配置残留，再判定统一接口 Bean 存在性，
     * 任一不满足即启动失败；满足则静态安装供运行期取用。
     *
     * @param legacyGuard 旧配置残留检测器
     * @param redisClientProvider 统一接口 Bean 的 ObjectProvider（默认原生实现或企业插件实现）
     * @return 统一实例供给点（已静态安装）
     * @throws IllegalStateException 旧配置残留（EDPA-LEGACY-REDIS-CONFIG-PRESENT）或
     *         统一接口 Bean 缺失（EDPA-REDIS-CLIENT-MISSING）时抛出
     */
    @Bean
    public EdpaRedisAccess edpaRedisAccess(EdpaLegacyRedisConfigGuard legacyGuard,
            ObjectProvider<RuntimeRedisClient> redisClientProvider) {
        legacyGuard.assertNoLegacyRedisConfig();
        RuntimeRedisClient redisClient = redisClientProvider.getIfAvailable();
        if (redisClient == null) {
            throw new IllegalStateException("EDPA-REDIS-CLIENT-MISSING: 统一 Redis 实例缺失。"
                    + "EDPA 统一接入必须配置 openjiuwen.service.middleware.checkpointer.type=redis"
                    + "（激活默认原生实现）并配置 openjiuwen.service.middleware.redis.<ref>.* 连接参数；"
                    + "企业插件模式请确认插件 jar 已在部署 classpath。");
        }
        EdpaRedisAccess.install(redisClient);
        return new EdpaRedisAccess(redisClient);
    }
}
