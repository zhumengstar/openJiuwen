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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;

/**
 * Redis 会话状态存取封装类（多实例会话状态共享支持，FEAT-053 后经统一接口访问）。
 *
 * <p>Key 格式：{@code edpa:session:{sessionId}:state}，使用 Redis Hash 结构存储所有会话级状态。
 * 存储操作经统一装配的 {@link RuntimeRedisClient} 执行（hset/hget/hdel/sadd/sismember/srem + expire），
 * 读时刷新 TTL 语义保留；存储故障直接抛出，不再降级本地内存（FEAT-053 §3.4）。</p>
 *
 * <p>支持的类型：</p>
 * <ul>
 *   <li>Boolean — putBoolean / getBoolean</li>
 *   <li>String — putString / getString</li>
 *   <li>Set&lt;String&gt; — addToSet / removeFromSet / setContains</li>
 *   <li>JSON序列化对象 — putJson / getJson</li>
 * </ul>
 *
 * @since 2026-01-01
 */
public class SessionStateStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(SessionStateStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REDIS_KEY_PREFIX = "edpa:session:";
    private static final String REDIS_KEY_SUFFIX = ":state";
    private static final long TTL_SECONDS = 3600L;

    /**
     * 单字段 CAS Lua 脚本（服务工具调用状态机多实例原子迁移，脚本文本冻结）。
     *
     * <p>返回值：1=APPLIED（写入并续期）、2=DUPLICATE（已是目标值）、0=CONFLICT（不匹配）。
     * ARGV 布局：[1]=field、[2]=期望形态（absent/present）、[3]=期望值、[4]=目标值、[5]=TTL 秒。</p>
     */
    private static final String FIELD_CAS_SCRIPT = """
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if current == ARGV[4] then return 2 end
            if (ARGV[2] == 'absent' and current) or
               (ARGV[2] == 'present' and current ~= ARGV[3]) then return 0 end
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[4])
            redis.call('EXPIRE', KEYS[1], ARGV[5])
            return 1
            """;

    /**
     * 条件删除 Lua 脚本（终态工具调用状态清理，脚本文本冻结）。
     *
     * <p>返回值：1=APPLIED（已删除）、2=DUPLICATE（本就不存在）、0=CONFLICT（值已变化）。
     * ARGV 布局：[1]=field、[2]=期望值。</p>
     */
    private static final String FIELD_DELETE_IF_EQUALS_SCRIPT = """
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if not current then return 2 end
            if current ~= ARGV[2] then return 0 end
            redis.call('HDEL', KEYS[1], ARGV[1])
            return 1
            """;

    /**
     * 实例名（FEAT-042 多实例隔离用，单实例为 null）。
     * Redis key 格式在 instanceName 非空时插入实例段，单实例维持原 key 逐字节不变。
     */
    private final String instanceName;

    /**
     * 构造会话状态存储（单实例兼容，instanceName=null）。
     */
    public SessionStateStore() {
        this(null);
    }

    /**
     * 构造会话状态存储（多实例隔离）。
     *
     * @param instanceName 实例名（多实例非 null，单实例 null）
     */
    public SessionStateStore(String instanceName) {
        this.instanceName = instanceName;
    }

    /**
     * State backend selected for a complete logical request.
     *
     * @since 2026-09-08
     */
    public enum BackendBinding {
        LOCAL, REDIS
    }

    /**
     * Atomic compare-and-set result.
     *
     * <p>FEAT-053 后存储故障直接抛出，STORE_ERROR 不再产生（保留枚举值兼容既有调用方）。</p>
     *
     * @since 2026-09-08
     */
    public enum CasOutcome {
        APPLIED, DUPLICATE, CONFLICT, STORE_ERROR, OUTCOME_UNKNOWN
    }

    /**
     * Result of a pinned backend read.
     *
     * @since 2026-09-08
     */
    public record PinnedRead(String value, boolean available) {
    }

    /**
     * 取统一装配的 Redis 客户端（对齐旧版延迟获取 Template 的时机语义）。
     *
     * @return 统一装配的 RuntimeRedisClient 实例
     */
    private static RuntimeRedisClient redisClient() {
        return EdpaRedisAccess.requireRedisClient();
    }

    /**
     * Binds one complete logical request, including delegate continuation.
     *
     * <p>FEAT-053 后本地后端已移除，确定性返回 REDIS；保留枚举与参数链兼容既有调用方。</p>
     *
     * @return selected state backend
     */
    public BackendBinding bindBackend() {
        return BackendBinding.REDIS;
    }

    /**
     * Reads a pinned field without automatic fallback.
     *
     * @param sid session id
     * @param field field name
     * @param binding pinned backend（FEAT-053 后忽略，恒走统一 Redis 路径）
     * @return pinned read result；字段不存在时 value 为 null、available 恒 true（存储故障直接抛出）
     */
    public PinnedRead readPinned(String sid, String field, BackendBinding binding) {
        String value = redisClient().hget(redisKey(sid), field);
        return new PinnedRead(value, true);
    }

    /**
     * Applies an atomic field transition against the pinned backend.
     *
     * @param sid session id
     * @param field field name
     * @param binding pinned backend（FEAT-053 后忽略，恒走统一 Redis 路径）
     * @param expected expected stored value
     * @param next next stored value
     * @return compare-and-set outcome
     */
    public CasOutcome compareAndSetPinned(String sid, String field, BackendBinding binding,
            String expected, String next) {
        Object result = redisClient().eval(FIELD_CAS_SCRIPT, List.of(redisKey(sid)), field,
                expected == null ? "absent" : "present", expected == null ? "" : expected,
                next, String.valueOf(TTL_SECONDS));
        return mapCasOutcome(result);
    }

    /**
     * Deletes a pinned field only if its complete serialized value is unchanged.
     *
     * <p>This is used for terminal tool-call state cleanup. It must not fall back to
     * another backend because the logical request owns the backend selected at entry.</p>
     *
     * @param sid session id
     * @param field field name
     * @param binding pinned backend（FEAT-053 后忽略，恒走统一 Redis 路径）
     * @param expectedValue serialized value that may be deleted
     * @return APPLIED when deleted, DUPLICATE when already absent, CONFLICT when changed
     */
    public CasOutcome removePinnedIfEquals(String sid, String field, BackendBinding binding,
            String expectedValue) {
        if (expectedValue == null) {
            throw new IllegalArgumentException("EDPA-STATE-DELETE-EXPECTED-MISSING");
        }
        Object result = redisClient().eval(FIELD_DELETE_IF_EQUALS_SCRIPT, List.of(redisKey(sid)),
                field, expectedValue);
        return mapCasOutcome(result);
    }

    /**
     * CAS 脚本返回值映射（三态契约）。
     *
     * @param result eval 返回值
     * @return 1=APPLIED、2=DUPLICATE、0=CONFLICT；null=OUTCOME_UNKNOWN
     * @throws IllegalStateException 返回值非数字或非 0/1/2 时抛出（EDPA-STORE-OUTCOME-INVALID）
     */
    private static CasOutcome mapCasOutcome(Object result) {
        if (result == null) {
            return CasOutcome.OUTCOME_UNKNOWN;
        }
        if (!(result instanceof Number number)) {
            throw new IllegalStateException("EDPA-STORE-OUTCOME-INVALID");
        }
        long outcome = number.longValue();
        if (outcome == 1L) {
            return CasOutcome.APPLIED;
        } else if (outcome == 2L) {
            return CasOutcome.DUPLICATE;
        } else if (outcome == 0L) {
            return CasOutcome.CONFLICT;
        } else {
            throw new IllegalStateException("EDPA-STORE-OUTCOME-INVALID");
        }
    }

    // ═══════════════════════════════════════════════════
    // Boolean 操作
    // ═══════════════════════════════════════════════════

    /**
     * 存储布尔值到会话状态。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param value 布尔值
     */
    public void putBoolean(String sid, String field, boolean value) {
        putString(sid, field, String.valueOf(value));
    }

    /**
     * 获取布尔值，字段不存在时返回默认值。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param defaultValue 默认值
     * @return 存储的布尔值，不存在时返回 defaultValue
     */
    public boolean getBoolean(String sid, String field, boolean defaultValue) {
        String val = getString(sid, field, null);
        return val != null ? Boolean.parseBoolean(val) : defaultValue;
    }

    /**
     * 获取布尔值（可为空）。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @return {@code Optional<Boolean>}，值不存在时返回 {@code Optional.empty()}
     */
    public Optional<Boolean> getBooleanNullable(String sid, String field) {
        String val = getString(sid, field, null);
        return val != null ? Optional.of(Boolean.parseBoolean(val)) : Optional.empty();
    }

    /**
     * 删除布尔字段。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @return true 表示字段存在且已删除
     */
    public boolean removeBoolean(String sid, String field) {
        return removeField(sid, field);
    }

    // ═══════════════════════════════════════════════════
    // String 操作
    // ═══════════════════════════════════════════════════

    /**
     * 存储字符串值到会话状态（写入 Redis Hash 并设置 TTL）。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param value 字符串值，为 null 时删除该字段
     */
    public void putString(String sid, String field, String value) {
        if (value == null) {
            removeField(sid, field);
            return;
        }
        RuntimeRedisClient client = redisClient();
        String key = redisKey(sid);
        client.hset(key, field, value);
        client.expire(key, TTL_SECONDS);
    }

    /**
     * 获取字符串值，字段不存在时返回默认值。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param defaultValue 默认值
     * @return 存储的字符串，不存在时返回 defaultValue
     */
    public String getString(String sid, String field, String defaultValue) {
        String key = redisKey(sid);
        String val = redisClient().hget(key, field);
        if (val != null) {
            // P2-6: 读时刷新 TTL，避免长会话期间 key 过期
            redisClient().expire(key, TTL_SECONDS);
            return val;
        }
        return defaultValue;
    }

    /**
     * 删除指定字段。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @return true 表示字段存在且已删除
     */
    public boolean removeField(String sid, String field) {
        return redisClient().hdel(redisKey(sid), field) > 0;
    }

    // ═══════════════════════════════════════════════════
    // Set 操作（用于 skippedToolCallIds）
    // ═══════════════════════════════════════════════════

    /**
     * 向会话级 Set 中添加元素。
     * 使用独立的 Redis Set key：edpa:session:{sid}:set:{setName}
     *
     * @param sid 会话 ID
     * @param setName Set 名称
     * @param value 要添加的元素，为 null 时忽略
     */
    public void addToSet(String sid, String setName, String value) {
        if (value == null) {
            return;
        }
        RuntimeRedisClient client = redisClient();
        String setKey = redisSetKey(sid, setName);
        client.sadd(setKey, value);
        client.expire(setKey, TTL_SECONDS);
    }

    /**
     * 判断元素是否存在于会话级 Set 中。
     *
     * @param sid 会话 ID
     * @param setName Set 名称
     * @param value 要检查的元素
     * @return true 表示 Set 中包含该元素
     */
    public boolean setContains(String sid, String setName, String value) {
        if (value == null) {
            return false;
        }
        String setKey = redisSetKey(sid, setName);
        RuntimeRedisClient client = redisClient();
        boolean isMember = client.sismember(setKey, value);
        if (isMember) {
            // P2-6: 读时刷新 TTL，避免长会话期间 Set key 过期
            client.expire(setKey, TTL_SECONDS);
        }
        return isMember;
    }

    /**
     * 从会话级 Set 中移除元素。
     *
     * @param sid 会话 ID
     * @param setName Set 名称
     * @param value 要移除的元素
     * @return true 表示元素存在且已移除，false 表示不存在
     */
    public boolean removeFromSet(String sid, String setName, String value) {
        if (value == null) {
            return false;
        }
        return redisClient().srem(redisSetKey(sid, setName), value) > 0;
    }

    // ═══════════════════════════════════════════════════
    // JSON 序列化操作（用于 prevTodoStatus 等复杂对象）
    // ═══════════════════════════════════════════════════

    /**
     * 存储 JSON 序列化对象到会话状态。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param value 要序列化的对象，为 null 时删除该字段
     */
    public void putJson(String sid, String field, Object value) {
        if (value == null) {
            removeField(sid, field);
            return;
        }
        try {
            putString(sid, field, MAPPER.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            LOGGER.error("[EDPA-DIAG] SessionStateStore putJson failed for field={}: {}", field, e.getMessage());
        }
    }

    /**
     * 获取 JSON 序列化对象并反序列化为指定类型。
     *
     * @param sid 会话 ID
     * @param field 字段名
     * @param typeRef 目标类型的 TypeReference
     * @param <T> 目标类型
     * @return Optional 包装的反序列化对象，字段不存在或反序列化失败时返回 Optional.empty()
     */
    public <T> Optional<T> getJson(String sid, String field, TypeReference<T> typeRef) {
        String json = getString(sid, field, null);
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(MAPPER.readValue(json, typeRef));
        } catch (JsonProcessingException e) {
            LOGGER.error("[EDPA-DIAG] SessionStateStore getJson failed for field={}: {}", field, e.getMessage());
            return Optional.empty();
        }
    }

    // ═══════════════════════════════════════════════════
    // 批量清理
    // ═══════════════════════════════════════════════════

    /**
     * 清理会话的所有状态数据。
     * 删除 Redis Hash key 和所有关联的 Set key。
     *
     * @param sid 会话 ID
     */
    public void clearSession(String sid) {
        RuntimeRedisClient client = redisClient();
        client.del(redisKey(sid));
        // 清理可能存在的 Set keys（遍历已知 set 名）
        for (String setName : new String[]{"skippedToolCallIds"}) {
            client.del(redisSetKey(sid, setName));
        }
    }

    /**
     * 清理指定字段列表（会话结束时选择性清理）。
     *
     * @param sid 会话 ID
     * @param fields 要清理的字段名列表
     */
    public void clearFields(String sid, List<String> fields) {
        for (String field : fields) {
            removeField(sid, field);
        }
    }

    private String redisKey(String sid) {
        // FEAT-042：多实例 instanceName 非空时插入实例段，单实例维持 "edpa:session:{sid}:state" 逐字节不变
        String instanceSegment = instanceName != null ? instanceName + ":" : "";
        return REDIS_KEY_PREFIX + instanceSegment + sid + REDIS_KEY_SUFFIX;
    }

    private String redisSetKey(String sid, String setName) {
        // FEAT-042：多实例 instanceName 非空时插入实例段，单实例维持 "edpa:session:{sid}:set:{setName}" 逐字节不变
        String instanceSegment = instanceName != null ? instanceName + ":" : "";
        return REDIS_KEY_PREFIX + instanceSegment + sid + ":set:" + setName;
    }
}
