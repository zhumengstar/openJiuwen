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

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 五条存储路径的统一 Redis 实例供给（FEAT-053 §4.1）。
 *
 * <p>装配期由 {@link EdpaRedisAccessConfiguration} 创建并静态安装统一装配入口生效的
 * {@link RuntimeRedisClient}；五条路径（会话断点恢复 / Todo 持久化 / 会话状态共享 /
 * 工具调用计数 / 工具间数据透传）经 {@link #requireRedisClient()} 取同一实例，
 * 不各自建连、不区分实现。未装配即取用时 fail-fast。</p>
 *
 * @since 2026-09-18
 */
public class EdpaRedisAccess {
    /**
     * 静态持有已装配实例（配置装配与测试共用免反射；对齐 RedisConfig 既有静态持有先例）。
     */
    private static final AtomicReference<RuntimeRedisClient> INSTALLED = new AtomicReference<>();

    private final RuntimeRedisClient redisClient;

    /**
     * 构造统一实例供给点（实例由 {@link EdpaRedisAccessConfiguration} 装配期创建）。
     *
     * @param redisClient 统一装配入口生效的实例，不允许为 null
     */
    public EdpaRedisAccess(RuntimeRedisClient redisClient) {
        this.redisClient = Objects.requireNonNull(redisClient, "redisClient");
    }

    /**
     * Gets the redis client.
     *
     * @return 装配期注入的统一实例
     */
    public RuntimeRedisClient redisClient() {
        return redisClient;
    }

    /**
     * 取统一装配实例（五条存储路径共用）。
     *
     * <p>非 Spring 管理的运行期组件（Rail / Store / Channel）按操作延迟取用，
     * 与旧版延迟获取 StringRedisTemplate 的时机语义一致。</p>
     *
     * @return 已装配的统一实例
     * @throws IllegalStateException 统一装配未生效（Bean 缺失或装配未完成）时抛出，
     *         消息含启用前置条件指引
     */
    public static RuntimeRedisClient requireRedisClient() {
        RuntimeRedisClient client = INSTALLED.get();
        if (client == null) {
            throw new IllegalStateException("EDPA-REDIS-CLIENT-UNAVAILABLE: 统一 Redis 装配未生效。"
                    + "请确认已配置 openjiuwen.service.middleware.checkpointer.type=redis 与 "
                    + "openjiuwen.service.middleware.redis.<ref>.* 连接参数（激活默认原生实现），"
                    + "或企业插件 jar 已在部署 classpath，且 EDPA 装配（EdpaRedisAccessConfiguration）已完成。");
        }
        return client;
    }

    /**
     * 静态安装统一实例（配置装配期调用）。
     *
     * @param redisClient 统一装配入口生效的实例，不允许为 null
     */
    public static void install(RuntimeRedisClient redisClient) {
        INSTALLED.set(Objects.requireNonNull(redisClient, "redisClient"));
    }

    /**
     * 静态卸载统一实例（应用关闭与测试隔离用）。
     */
    public static void uninstall() {
        INSTALLED.set(null);
    }
}
