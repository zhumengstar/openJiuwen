/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.config;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link RuntimeRedisClient} for studio-dsl unit tests.
 *
 * <p>TTL is recorded only as existence semantics (no real expiry). {@link #scanIter}
 * supports trailing {@code *} prefix match only.
 *
 * @since 0.1.2
 */
public final class StudioFakeRedisClient implements RuntimeRedisClient {
    private final Map<String, String> strings = new ConcurrentHashMap<>();
    private final Map<String, Boolean> wrongTypeKeys = new ConcurrentHashMap<>();

    /**
     * Simulate Redis LIST key so next {@link #get(String)} throws WRONGTYPE (tests).
     *
     * @param key redis key
     */
    public void markWrongType(String key) {
        wrongTypeKeys.put(key, Boolean.TRUE);
        strings.remove(key);
    }

    @Override
    public Object get(String key) {
        if (wrongTypeKeys.containsKey(key)) {
            throw new IllegalStateException(
                    "WRONGTYPE Operation against a key holding the wrong kind of value");
        }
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
        return strings.putIfAbsent(decode(key), new String(value, StandardCharsets.UTF_8)) == null ? 1L : 0L;
    }

    @Override
    public long del(String... keys) {
        long removed = 0L;
        for (String key : keys) {
            boolean hadString = strings.remove(key) != null;
            boolean hadWrongType = wrongTypeKeys.remove(key) != null;
            if (hadString || hadWrongType) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public long del(byte[]... keys) {
        String[] decoded = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            decoded[i] = decode(keys[i]);
        }
        return del(decoded);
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
        return exists(key) ? 1L : 0L;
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
        List<String> matched = new ArrayList<>();
        for (String key : strings.keySet()) {
            if (key.startsWith(prefix)) {
                matched.add(key);
            }
        }
        return matched;
    }

    /**
     * Clears all keys (tests).
     */
    public void clear() {
        strings.clear();
        wrongTypeKeys.clear();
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
