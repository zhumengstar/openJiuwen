/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link RuntimeRedisClient} for demo unit tests（对齐 studio-dsl 测试侧
 * {@code StudioFakeRedisClient} 语义：TTL 仅存在性记录；{@code scanIter} 仅支持尾缀 {@code *} 前缀匹配）。
 *
 * <p>common FEAT-003 后会话变量 / Questioner trace 统一经 {@code StudioDslRedisAccess}，
 * 测试须 install 本 Fake，否则控制器流式执行报 STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE。
 */
final class MemoryRedisClient implements RuntimeRedisClient {
    private final Map<String, String> strings = new ConcurrentHashMap<>();

    @Override
    public Object get(String key) {
        return strings.get(key);
    }

    @Override
    public byte[] get(byte[] key) {
        String value = strings.get(decode(key));
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String set(String key, String value) {
        strings.put(key, value);
        return "OK";
    }

    @Override
    public String set(String key, byte[] value) {
        strings.put(key, new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public String set(byte[] key, byte[] value) {
        strings.put(decode(key), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public String setex(String key, long seconds, String value) {
        strings.put(key, value);
        return "OK";
    }

    @Override
    public String setex(byte[] key, long seconds, byte[] value) {
        strings.put(decode(key), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public long setnx(String key, String value) {
        return strings.putIfAbsent(key, value) == null ? 1L : 0L;
    }

    @Override
    public long setnx(byte[] key, byte[] value) {
        return setnx(decode(key), new String(value, StandardCharsets.UTF_8));
    }

    @Override
    public long del(String... keys) {
        long removed = 0L;
        for (String key : keys) {
            if (strings.remove(key) != null) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public long del(byte[]... keys) {
        String[] textKeys = Arrays.stream(keys).map(this::decode).toArray(String[]::new);
        return del(textKeys);
    }

    @Override
    public boolean exists(String key) {
        return strings.containsKey(key);
    }

    @Override
    public boolean exists(byte[] key) {
        return exists(decode(key));
    }

    @Override
    public long expire(String key, long seconds) {
        return strings.containsKey(key) ? 1L : 0L;
    }

    @Override
    public long expire(byte[] key, long seconds) {
        return expire(decode(key), seconds);
    }

    @Override
    public List<Object> mget(String... keys) {
        List<Object> values = new ArrayList<>(keys.length);
        for (String key : keys) {
            values.add(strings.get(key));
        }
        return values;
    }

    @Override
    public List<String> scanIter(String pattern) {
        String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
        return strings.keySet().stream().filter(k -> k.startsWith(prefix)).sorted().toList();
    }

    private String decode(byte[] key) {
        return new String(key, StandardCharsets.UTF_8);
    }
}
