/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.father;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link RuntimeRedisClient} for standalone father-subworkflow demo bootstrap.
 *
 * <p>Aligns with multiagent-demo test {@code MemoryRedisClient}: TTL is existence-only;
 * {@code scanIter} supports trailing {@code *} prefix match. Studio-dsl ConversationVals /
 * Questioner / KB require {@code StudioDslRedisAccess.install} before invoke.
 *
 * @since 0.1.2
 */
final class DemoMemoryRedisClient implements RuntimeRedisClient {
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
        String[] textKeys = Arrays.stream(keys).map(DemoMemoryRedisClient::decode).toArray(String[]::new);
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

    /**
     * Decode redis key bytes as UTF-8 text.
     *
     * @param key binary key
     * @return UTF-8 string
     */
    private static String decode(byte[] key) {
        return new String(key, StandardCharsets.UTF_8);
    }
}
