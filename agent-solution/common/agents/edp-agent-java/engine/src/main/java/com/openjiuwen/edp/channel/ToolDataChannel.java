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

package com.openjiuwen.edp.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 跨工具数据通道（FEAT-053 后经统一接口访问）。
 *
 * <p>对齐 Python 解耦版 rail/tool_data_channel.py 的单字段设计（ADR-006）。
 * 外层用 ToolDataKey 四元组隔离（多租户支持），
 * 内层存储改为单字段 dict 结构。
 * 禁止单独维护 key 索引列表。</p>
 *
 * <p>数据流：VersatileDelegateRail → ToolDataChannel.store(result_key) →
 * McpInterruptRail → ToolDataChannel.hit(input_key)。
 * 对齐 Python tool_data_channel.py: 工具间数据透传通道。</p>
 *
 * <p><b>多实例支持</b>：底层使用 Redis Hash 存储数据，key 格式为
 * {@code edpa:channel:{tenantId}:{agentId}:{contextId}:{taskId}}，
 * Hash field 为 resultKey，Hash value 为 JSON 序列化后的对象。
 * 存储操作经统一装配的 {@link RuntimeRedisClient} 执行；TTL 仅在写入时设置
 * （3600s，读不刷新）；存储故障直接抛出，不再降级本地内存（FEAT-053 §3.4）。</p>
 *
 * @since 2024-01-01
 */

public class ToolDataChannel {
    // 对齐 Python tool_data_channel.py: store/remove/clear 确认日志
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolDataChannel.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REDIS_KEY_PREFIX = "edpa:channel:";
    private static final long TTL_SECONDS = 3600L;

    /**
     * 取统一装配的 Redis 客户端（对齐旧版延迟获取 Template 的时机语义）。
     *
     * @return 统一装配的 RuntimeRedisClient 实例
     */
    private static RuntimeRedisClient redisClient() {
        return EdpaRedisAccess.requireRedisClient();
    }

    /**
     * 存储 Map 数据。
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @param data 数据值
     */
    public void store(ToolDataKey key, String resultKey, Map<String, Object> data) {
        store(key, resultKey, (Object) data);
    }

    /**
     * 存储任意类型数据。
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @param data 数据值
     */
    public void store(ToolDataKey key, String resultKey, Object data) {
        if (key == null || resultKey == null || resultKey.isBlank()) {
            LOGGER.debug("[ToolDataChannel] store: rejected null/blank key or resultKey");
            return;
        }
        Optional<String> jsonOpt = serializeToJson(data);
        if (jsonOpt.isEmpty()) {
            // P3-1: 序列化失败或 data 为 null 时不写入（FEAT-053 移除本地降级）
            LOGGER.warn("[ToolDataChannel] store: serialize returned empty, skip write, key={} resultKey={}",
                    key, resultKey);
            return;
        }
        RuntimeRedisClient client = redisClient();
        String redisKey = redisKey(key);
        client.hset(redisKey, resultKey, jsonOpt.get());
        client.expire(redisKey, TTL_SECONDS);
        LOGGER.info("[ToolDataChannel] store(redis): key={} resultKey={}", key, resultKey);
    }

    /**
     * 获取 Map 数据。
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @return 数据值，null 表示不存在或不是 Map
     */
    public Object get(ToolDataKey key, String resultKey) {
        Object value = getObject(key, resultKey).orElse(null);
        return value instanceof Map<?, ?> map ? toStringKeyMap(map) : Collections.emptyMap();
    }

    /**
     * 获取任意类型数据。
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @return Optional 包装的数据值，不存在时返回 Optional.empty()
     */
    public Optional<Object> getObject(ToolDataKey key, String resultKey) {
        if (key == null || resultKey == null || resultKey.isBlank()) {
            return Optional.empty();
        }
        String raw = redisClient().hget(redisKey(key), resultKey);
        if (raw == null) {
            return Optional.empty();
        }
        return deserializeFromJson(raw);
    }

    /**
     * 判断数据是否存在。
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @return true 表示数据存在，false 表示不存在
     */
    public boolean contains(ToolDataKey key, String resultKey) {
        if (key == null || resultKey == null || resultKey.isBlank()) {
            return false;
        }
        return redisClient().hget(redisKey(key), resultKey) != null;
    }

    /**
     * 获取指定 key 的全量数据快照。
     *
     * @param key 四元组隔离键
     * @return key 下所有 resultKey -> value 的映射，无数据时返回空 Map
     */
    public Map<String, Object> snapshot(ToolDataKey key) {
        if (key == null) {
            return Map.of();
        }
        Map<String, String> entries = redisClient().hgetAll(redisKey(key));
        if (entries.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        entries.forEach((field, value) ->
                result.put(field, deserializeFromJson(value).orElse(null)));
        return result;
    }

    /**
     * 原子自增透传 Hash 内的整数字段并返回自增后的值。
     *
     * <p>D5：guard 计数由 GET+SET 改为 HINCRBY 原子自增，消除多实例并发竞态；
     * 写入时刷新 TTL（与 store 语义一致）。历史 JSON 整数序列化值与 HINCRBY
     * 的纯数字字符串表示兼容。</p>
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     * @return 自增后的计数值
     */
    public long increment(ToolDataKey key, String resultKey) {
        RuntimeRedisClient client = redisClient();
        String redisKey = redisKey(key);
        long count = client.hincrBy(redisKey, resultKey, 1L);
        client.expire(redisKey, TTL_SECONDS);
        return count;
    }

    /**
     * 移除数据。
     *
     * <p>整键清理由 Redis Hash 自动删除语义承接（HDEL 删掉最后一个字段后键自动
     * 消失），此处不得判空补删——"hgetAll 判空 + del" 两步非原子，多实例并发
     * store 的数据会被误删（draft-channel-remove-race 整改）。禁止在 hdel 之后
     * 追加任何删除类命令。</p>
     *
     * @param key 四元组隔离键
     * @param resultKey 单字段结果键
     */
    public void remove(ToolDataKey key, String resultKey) {
        LOGGER.info("[ToolDataChannel] remove: resultKey={}", resultKey);
        if (key == null || resultKey == null) {
            return;
        }
        redisClient().hdel(redisKey(key), resultKey);
    }

    /**
     * 清理指定 key 的所有数据。
     *
     * @param key 四元组隔离键
     */
    public void clear(ToolDataKey key) {
        LOGGER.info("[ToolDataChannel] clear: key={}", key);
        if (key == null) {
            return;
        }
        redisClient().del(redisKey(key));
    }

    // ═══════════════════════════════════════════════════
    // 内部工具方法
    // ═══════════════════════════════════════════════════

    private Map<String, Object> toStringKeyMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((k, v) -> result.put(String.valueOf(k), v));
        return result;
    }

    private static String redisKey(ToolDataKey key) {
        return REDIS_KEY_PREFIX
                + nullSafe(key.getTenantId()) + ":"
                + nullSafe(key.getAgentId()) + ":"
                + nullSafe(key.getContextId()) + ":"
                + nullSafe(key.getTaskId());
    }

    private static String nullSafe(String value) {
        return value != null ? value : "_";
    }

    private static Optional<String> serializeToJson(Object data) {
        if (data == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.writeValueAsString(data));
        } catch (JsonProcessingException e) {
            LOGGER.error("[ToolDataChannel] serializeToJson failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<Object> deserializeFromJson(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(MAPPER.readValue(json, Object.class));
        } catch (JsonProcessingException e) {
            LOGGER.error("[ToolDataChannel] deserializeFromJson failed: {}", e.getMessage());
            return Optional.of(json);
        }
    }
}
