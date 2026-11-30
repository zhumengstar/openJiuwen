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

import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.extensions.checkpointer.redis.RedisCheckpointer;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Redis Checkpointer 注册壳（FEAT-053 §4.2）。
 *
 * <p>存储统一接入后本类缩减为 Checkpointer 注册壳：删除 Lettuce 连接工厂 /
 * StringRedisTemplate Bean / 静态单例（连接创建、池化、路由归 agent-runtime 适配层），
 * 仅保留会话断点恢复的 Checkpointer 注册——conf 改为注入统一接口实例
 * （connection.redis_client），TTL 与读时刷新语义不变
 * （default_ttl = checkpointer-ttl-minutes，refresh_on_read = true）。</p>
 *
 * <p>构造器注入 {@link EdpaRedisAccess} 保证本类（包扫描注册，早实例化）的
 * {@code @PostConstruct} 晚于统一装配（imports 注册的 EdpaRedisAccessConfiguration）执行，
 * 注册期取到的必是已 install 的统一实例。</p>
 *
 * @since 2026-01-01
 */
@Configuration
@EnableConfigurationProperties(TodoRedisProperties.class)
public class RedisConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(RedisConfig.class);

    private final TodoRedisProperties props;

    private final EdpaRedisAccess edpaRedisAccess;

    /**
     * 构造 Checkpointer 注册壳。
     *
     * @param props EDPA Redis 业务配置（本版本仅消费 checkpointer-ttl-minutes）
     * @param edpaRedisAccess 统一装配访问器（构造器注入保证装配先于本类初始化）
     */
    public RedisConfig(TodoRedisProperties props, EdpaRedisAccess edpaRedisAccess) {
        this.props = props;
        this.edpaRedisAccess = edpaRedisAccess;
    }

    /**
     * 注册 Redis Checkpointer（UC-17，FEAT-053 后经统一接口实例构造 conf）。
     *
     * <p>启动时创建 {@link RedisCheckpointer} 并通过
     * {@link CheckpointerFactory#setDefaultCheckpointer} 注册为全局默认，
     * Core SDK 会话状态将持久化到统一装配的 Redis（UC-18~UC-21）。</p>
     *
     */
    @PostConstruct
    public void initRedisCheckpointer() {
        try {
            Checkpointer redisCheckpointer = new RedisCheckpointer.Provider()
                    .create(Map.of("connection", Map.of("redis_client", edpaRedisAccess.redisClient()), "ttl",
                            Map.of("default_ttl", props.getCheckpointerTtlMinutes(), "refresh_on_read", true)));
            CheckpointerFactory.setDefaultCheckpointer(redisCheckpointer);
            LOGGER.info("[EDPA-DIAG] REDIS_CHECKPOINTER registered (client=RuntimeRedisClient, ttl={}min)",
                    props.getCheckpointerTtlMinutes());
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOGGER.error("[EDPA-DIAG] REDIS_CHECKPOINTER register failed", e);
            throw new IllegalStateException("Redis Checkpointer registration failed", e);
        }
    }
}
