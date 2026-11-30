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

import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * 旧私有 Redis 配置残留检测（FEAT-053 §5.4，DEC-02：只报错，不映射）。
 *
 * <p>存储统一接入后，连接参数唯一来源为 {@code openjiuwen.service.middleware.*}，
 * 旧 {@code deep-agent.redis.*} 连接类键一律废止。本类在装配期逐键检测环境，
 * 任一残留即抛出 {@link IllegalStateException} 使启动失败：错误信息列出全部残留键名
 * （绝不包含键值）与迁移指引。业务键 {@code deep-agent.redis.checkpointer-ttl-minutes}
 * 不在检测范围（保留有效）。</p>
 *
 * @since 2026-09-18
 */
public class EdpaLegacyRedisConfigGuard {
    /**
     * 已废止的连接类配置键（FEAT-053 §5.4 迁移矩阵的检测面，共 12 个；
     * checkpointer-ttl-minutes 为业务键，不在列）。
     */
    private static final List<String> LEGACY_CONNECTION_KEYS = List.of(
            "deep-agent.redis.mode",
            "deep-agent.redis.host",
            "deep-agent.redis.port",
            "deep-agent.redis.password",
            "deep-agent.redis.database",
            "deep-agent.redis.connect-timeout-ms",
            "deep-agent.redis.socket-timeout-ms",
            "deep-agent.redis.sentinel.master",
            "deep-agent.redis.sentinel.nodes",
            "deep-agent.redis.sentinel.password",
            "deep-agent.redis.cluster.nodes",
            "deep-agent.redis.cluster.max-redirects");

    /**
     * 迁移指引（写入启动报错信息，供手工迁移对照，不做代码映射）。
     */
    private static final String MIGRATION_GUIDANCE = "deep-agent.redis.* 连接类键已废止（FEAT-053 不做兼容读取），"
            + "请按下述映射迁移到 openjiuwen.service.middleware.* 后删除残留键："
            + "mode=single -> redis.<ref>.type=standalone；"
            + "mode=cluster -> redis.<ref>.type=cluster + redis.<ref>.nodes（cluster.max-redirects 无对应键，"
            + "由适配层承接路由）；mode=sentinel 本版本不支持，请停留旧版本部署或改用集群/单节点拓扑；"
            + "host/port/database -> redis.<ref>.host/port/database；"
            + "connect-timeout-ms 与 socket-timeout-ms 合并为 redis.<ref>.timeout-ms（取较大值）；"
            + "password -> redis.<ref>.encrypted-password（推荐改用加密配置 + 解密体系）。"
            + "业务键 deep-agent.redis.checkpointer-ttl-minutes 保留有效，无需迁移。";

    private final Environment environment;

    /**
     * 构造残留检测器。
     *
     * @param environment Spring 环境（relaxed binding 下可命中环境变量残留形态）
     */
    public EdpaLegacyRedisConfigGuard(Environment environment) {
        this.environment = environment;
    }

    /**
     * 检测旧私有 Redis 连接配置残留，存在即启动失败（只报键名，不读值、不映射、不放行）。
     *
     * @throws IllegalStateException 任一 {@code deep-agent.redis.*} 连接类键存在时抛出，
     *         消息列出全部残留键与迁移指引
     */
    public void assertNoLegacyRedisConfig() {
        List<String> presentKeys = new ArrayList<>();
        for (String key : LEGACY_CONNECTION_KEYS) {
            if (environment.containsProperty(key)) {
                presentKeys.add(key);
            }
        }
        if (!presentKeys.isEmpty()) {
            throw new IllegalStateException("EDPA-LEGACY-REDIS-CONFIG-PRESENT: 检测到已废止的旧私有 Redis "
                    + "连接配置残留：" + String.join(", ", presentKeys) + "。" + MIGRATION_GUIDANCE);
        }
    }
}
