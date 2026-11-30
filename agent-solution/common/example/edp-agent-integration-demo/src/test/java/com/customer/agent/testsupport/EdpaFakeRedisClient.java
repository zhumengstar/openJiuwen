/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.testsupport;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版统一 Redis 客户端测试替身（FEAT-053 测试改造）。
 *
 * <p>经 {@link EdpaRedisAccess#install} 注入后驱动五条存储路径的单元测试：
 * 以 {@link ConcurrentHashMap} 模拟 String / Hash / Set 三类结构；
 * {@link #eval} 按脚本文本区分 SessionStateStore 两段冻结 Lua
 * （FIELD_CAS / FIELD_DELETE_IF_EQUALS）并以等价 Java 语义在单一监视器上原子执行，
 * 使 CAS 三态（1=APPLIED、2=DUPLICATE、0=CONFLICT）与并发竞争语义可测。</p>
 *
 * <p>限制与契约说明：TTL 仅按键存在性返回（不做真实过期）；{@link #scanIter}
 * 仅支持尾部 {@code *} 前缀通配；未知脚本 fail-fast；键不存在时遵循
 * {@link RuntimeRedisClient} SPI 契约返回 null（接口返回类型固定，无法以
 * Optional 表达，属 G.MET.06 的契约例外）。</p>
 *
 * @since 2026-09-18
 */
public class EdpaFakeRedisClient implements RuntimeRedisClient {
    private final Map<String, String> strings = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> sets = new ConcurrentHashMap<>();

    /**
     * Gets the string value（键不存在返回 null，SPI 契约）。
     *
     * @param key 键
     * @return 值或 null
     */
    @Override
    public Object get(String key) {
        return strings.get(key);
    }

    /**
     * Gets the binary value（键不存在返回 null，SPI 契约）。
     *
     * @param key 二进制键
     * @return 值或 null
     */
    @Override
    public byte[] get(byte[] key) {
        String value = strings.get(decode(key));
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Sets the string value.
     *
     * @param key 键
     * @param value 值
     * @return 固定返回 "OK"
     */
    @Override
    public String set(String key, String value) {
        strings.put(key, value);
        return "OK";
    }

    /**
     * Sets the binary value（字符串键）。
     *
     * @param key 键
     * @param value 二进制值
     * @return 固定返回 "OK"
     */
    @Override
    public String set(String key, byte[] value) {
        strings.put(key, new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    /**
     * Sets the binary value（二进制键）。
     *
     * @param key 二进制键
     * @param value 二进制值
     * @return 固定返回 "OK"
     */
    @Override
    public String set(byte[] key, byte[] value) {
        strings.put(decode(key), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    /**
     * Sets with expiry（TTL 仅记录语义，不做真实过期）。
     *
     * @param key 键
     * @param seconds 过期秒数（忽略）
     * @param value 值
     * @return 固定返回 "OK"
     */
    @Override
    public String setex(String key, long seconds, String value) {
        strings.put(key, value);
        return "OK";
    }

    /**
     * Sets with expiry（二进制形态；TTL 仅记录语义，不做真实过期）。
     *
     * @param key 二进制键
     * @param seconds 过期秒数（忽略）
     * @param value 二进制值
     * @return 固定返回 "OK"
     */
    @Override
    public String setex(byte[] key, long seconds, byte[] value) {
        strings.put(decode(key), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    /**
     * Sets if not exists。
     *
     * @param key 键
     * @param value 值
     * @return 写入返回 1，已存在返回 0
     */
    @Override
    public long setnx(String key, String value) {
        return strings.putIfAbsent(key, value) == null ? 1L : 0L;
    }

    /**
     * Sets if not exists（二进制形态）。
     *
     * @param key 二进制键
     * @param value 二进制值
     * @return 写入返回 1，已存在返回 0
     */
    @Override
    public long setnx(byte[] key, byte[] value) {
        return strings.putIfAbsent(decode(key), new String(value, StandardCharsets.UTF_8)) == null ? 1L : 0L;
    }

    /**
     * Deletes keys（跨 String/Hash/Set 三类结构）。
     *
     * @param keys 待删除键
     * @return 实际删除的键数
     */
    @Override
    public long del(String... keys) {
        long removed = 0L;
        for (String key : keys) {
            boolean hit = strings.remove(key) != null;
            hit |= hashes.remove(key) != null;
            hit |= sets.remove(key) != null;
            removed += hit ? 1L : 0L;
        }
        return removed;
    }

    /**
     * Deletes keys（二进制形态）。
     *
     * @param keys 待删除二进制键
     * @return 实际删除的键数
     */
    @Override
    public long del(byte[]... keys) {
        String[] decoded = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            decoded[i] = decode(keys[i]);
        }
        return del(decoded);
    }

    /**
     * Checks key existence（跨三类结构）。
     *
     * @param key 键
     * @return 存在返回 true
     */
    @Override
    public boolean exists(String key) {
        return strings.containsKey(key) || hashes.containsKey(key) || sets.containsKey(key);
    }

    /**
     * Checks key existence（二进制形态）。
     *
     * @param key 二进制键
     * @return 存在返回 true
     */
    @Override
    public boolean exists(byte[] key) {
        return exists(decode(key));
    }

    /**
     * Refreshes expiry（仅按键存在性返回，不做真实过期）。
     *
     * @param key 键
     * @param seconds 过期秒数（忽略）
     * @return 键存在返回 1，不存在返回 0
     */
    @Override
    public long expire(String key, long seconds) {
        return exists(key) ? 1L : 0L;
    }

    /**
     * Refreshes expiry（二进制形态）。
     *
     * @param key 二进制键
     * @param seconds 过期秒数（忽略）
     * @return 键存在返回 1，不存在返回 0
     */
    @Override
    public long expire(byte[] key, long seconds) {
        return expire(decode(key), seconds);
    }

    /**
     * Gets multiple string values（缺失项为 null，SPI 契约）。
     *
     * @param keys 键列表
     * @return 与键顺序一致的值列表
     */
    @Override
    public List<Object> mget(String... keys) {
        List<Object> values = new ArrayList<>(keys.length);
        for (String key : keys) {
            values.add(strings.get(key));
        }
        return values;
    }

    /**
     * Iterates keys by prefix pattern（仅支持尾部 {@code *} 前缀通配，跨三类结构）。
     *
     * @param pattern 键模式
     * @return 匹配的键列表
     */
    @Override
    public List<String> scanIter(String pattern) {
        String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
        List<String> matched = new ArrayList<>();
        matchPrefix(strings.keySet(), prefix, matched);
        matchPrefix(hashes.keySet(), prefix, matched);
        matchPrefix(sets.keySet(), prefix, matched);
        return matched;
    }

    /**
     * Sets the hash field value。
     *
     * @param key 键
     * @param field 字段
     * @param value 值
     * @return 新建字段返回 1，覆盖返回 0
     */
    @Override
    public long hset(String key, String field, String value) {
        return hash(key).put(field, value) == null ? 1L : 0L;
    }

    /**
     * Gets the hash field value（缺失返回 null，SPI 契约）。
     *
     * @param key 键
     * @param field 字段
     * @return 值或 null
     */
    @Override
    public String hget(String key, String field) {
        Map<String, String> hash = hashes.get(key);
        return hash == null ? null : hash.get(field);
    }

    /**
     * Deletes hash fields。删除最后一个字段后整个键自动消失（对齐 Redis HDEL 语义）。
     *
     * @param key 键
     * @param fields 字段列表
     * @return 实际删除的字段数
     */
    @Override
    public long hdel(String key, String... fields) {
        Map<String, String> hash = hashes.get(key);
        if (hash == null) {
            return 0L;
        }
        long removed = 0L;
        for (String field : fields) {
            removed += hash.remove(field) != null ? 1L : 0L;
        }
        if (hash.isEmpty()) {
            hashes.remove(key);
        }
        return removed;
    }

    /**
     * Gets all hash fields（键不存在返回空 Map）。
     *
     * @param key 键
     * @return 字段到值的映射副本
     */
    @Override
    public Map<String, String> hgetAll(String key) {
        Map<String, String> hash = hashes.get(key);
        return hash == null ? new LinkedHashMap<>() : new LinkedHashMap<>(hash);
    }

    /**
     * Adds set members。
     *
     * @param key 键
     * @param members 成员列表
     * @return 新增的成员数
     */
    @Override
    public long sadd(String key, String... members) {
        Set<String> set = sets.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
        long added = 0L;
        for (String member : members) {
            added += set.add(member) ? 1L : 0L;
        }
        return added;
    }

    /**
     * Checks set membership。
     *
     * @param key 键
     * @param member 成员
     * @return 存在返回 true
     */
    @Override
    public boolean sismember(String key, String member) {
        Set<String> set = sets.get(key);
        return set != null && set.contains(member);
    }

    /**
     * Removes set members。
     *
     * @param key 键
     * @param members 成员列表
     * @return 实际删除的成员数
     */
    @Override
    public long srem(String key, String... members) {
        Set<String> set = sets.get(key);
        if (set == null) {
            return 0L;
        }
        long removed = 0L;
        for (String member : members) {
            removed += set.remove(member) ? 1L : 0L;
        }
        return removed;
    }

    /**
     * Atomically increments the hash field（经 {@code compute} 保证原子）。
     *
     * @param key 键
     * @param field 字段
     * @param delta 增量
     * @return 递增后的值
     */
    @Override
    public long hincrBy(String key, String field, long delta) {
        Map<String, String> hash = hash(key);
        String updated = hash.compute(field,
                (ignored, raw) -> Long.toString((raw == null ? 0L : Long.parseLong(raw)) + delta));
        return Long.parseLong(updated);
    }

    /**
     * Executes one of the two frozen EDPA Lua scripts with equivalent Java semantics.
     *
     * <p>按脚本文本分派：含 {@code HDEL} 走 FIELD_DELETE_IF_EQUALS（1=已删除、
     * 2=本就不存在、0=值已变化），否则走 FIELD_CAS（1=写入、2=已是目标值、
     * 0=期望不匹配）；读改写整体持有本对象监视器，保证原子性。未知脚本 fail-fast。</p>
     *
     * @param script 脚本文本
     * @param keys 键列表（取首个）
     * @param args ARGV 参数
     * @return 三态结果（Long）
     * @throws UnsupportedOperationException 脚本不是两段冻结脚本之一时抛出
     */
    @Override
    public synchronized Object eval(String script, List<String> keys, String... args) {
        if (script.contains("HDEL")) {
            return evalDeleteIfEquals(keys.get(0), args[0], args[1]);
        }
        if (script.contains("HSET")) {
            return evalCompareAndSet(keys.get(0), args[0], args[1], args[2], args[3]);
        }
        throw new UnsupportedOperationException(
                "EDPA-FAKE-SCRIPT-UNSUPPORTED: test fake only supports the frozen EDPA scripts");
    }

    /**
     * FIELD_DELETE_IF_EQUALS 等价语义：仅当字段值与期望一致时删除。
     *
     * @param key 键
     * @param field 字段
     * @param expected 期望值
     * @return 1=已删除、2=本就不存在、0=值已变化
     */
    private Long evalDeleteIfEquals(String key, String field, String expected) {
        String current = hget(key, field);
        if (current == null) {
            return 2L;
        }
        if (!current.equals(expected)) {
            return 0L;
        }
        hdel(key, field);
        return 1L;
    }

    /**
     * FIELD_CAS 等价语义：按期望形态条件写入目标值。
     *
     * @param key 键
     * @param field 字段
     * @param mode 期望形态（absent/present）
     * @param expected 期望值（absent 形态传空串）
     * @param next 目标值
     * @return 1=写入、2=已是目标值、0=期望不匹配
     */
    private Long evalCompareAndSet(String key, String field, String mode, String expected, String next) {
        String current = hget(key, field);
        if (current != null && current.equals(next)) {
            return 2L;
        }
        boolean conflict = "absent".equals(mode) && current != null
                || "present".equals(mode) && !Objects.equals(current, expected);
        if (conflict) {
            return 0L;
        }
        hash(key).put(field, next);
        return 1L;
    }

    /**
     * 取或创建键对应的 Hash 结构。
     *
     * @param key 键
     * @return 键对应的 Hash 结构
     */
    private Map<String, String> hash(String key) {
        return hashes.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
    }

    /**
     * 收集命中前缀的键。
     *
     * @param candidates 候选键集合
     * @param prefix 命中前缀
     * @param matched 收集目标列表
     */
    private static void matchPrefix(Set<String> candidates, String prefix, List<String> matched) {
        for (String key : candidates) {
            if (key.startsWith(prefix)) {
                matched.add(key);
            }
        }
    }

    /**
     * 二进制键转字符串键。
     *
     * @param key 二进制键
     * @return UTF-8 解码后的字符串键
     */
    private static String decode(byte[] key) {
        return new String(key, StandardCharsets.UTF_8);
    }

    /**
     * 返回三类结构（String/Hash/Set）的键总数，供端到端断言替身确实被引擎
     * 存储路径调用（非假绿）。
     *
     * @return 键总数
     */
    public int totalKeyCount() {
        return strings.size() + hashes.size() + sets.size();
    }
}
