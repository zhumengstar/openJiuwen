/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory;

import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试用内存 {@link RuntimeRedisClient} 桩：仅实现冻结 17 方法（agent-core 反射面契约），
 * 不实现 9 条扩展命令（hash/set/eval）——它们继承 SPI default 实现，一旦被触达即大声抛出
 * {@link UnsupportedOperationException}。HashMap 承载 string 键空间，TTL 仅记录不生效。
 *
 * <p>刻意不新增 redis 方法：本类同时是「只实现冻结 17 方法的存量实现与 SPI 演进保持
 * 源码/二进制兼容」的活证据，SPI 后续追加命令时本类无需改动。
 *
 * @since 0.1.2
 */
public class FrozenRedisClientStub implements RuntimeRedisClient {
    /** string 键空间（文本键视图），测试断言直接读取。 */
    public final Map<String, String> stringValues = new HashMap<>();

    /** expire 调用记录：key → 最近一次秒数，测试断言直接读取。 */
    public final Map<String, Long> expireCalls = new HashMap<>();

    /** 最近一次 setex 的 TTL 秒数。 */
    private long lastTtl;

    @Override
    public Object get(String key) {
        return stringValues.get(key);
    }

    @Override
    public byte[] get(byte[] key) {
        String value = stringValues.get(new String(key, StandardCharsets.UTF_8));
        return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String set(String key, String value) {
        stringValues.put(key, value);
        return "OK";
    }

    @Override
    public String set(String key, byte[] value) {
        stringValues.put(key, new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public String set(byte[] key, byte[] value) {
        stringValues.put(new String(key, StandardCharsets.UTF_8), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public String setex(String key, long seconds, String value) {
        lastTtl = seconds;
        stringValues.put(key, value);
        return "OK";
    }

    @Override
    public String setex(byte[] key, long seconds, byte[] value) {
        lastTtl = seconds;
        stringValues.put(new String(key, StandardCharsets.UTF_8), new String(value, StandardCharsets.UTF_8));
        return "OK";
    }

    @Override
    public long setnx(String key, String value) {
        return stringValues.putIfAbsent(key, value) == null ? 1L : 0L;
    }

    @Override
    public long setnx(byte[] key, byte[] value) {
        return setnx(new String(key, StandardCharsets.UTF_8), new String(value, StandardCharsets.UTF_8));
    }

    @Override
    public long del(String... keys) {
        long removed = 0L;
        for (String key : keys) {
            if (stringValues.remove(key) != null) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public long del(byte[]... keys) {
        long removed = 0L;
        for (byte[] key : keys) {
            if (stringValues.remove(new String(key, StandardCharsets.UTF_8)) != null) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public boolean exists(String key) {
        return stringValues.containsKey(key);
    }

    @Override
    public boolean exists(byte[] key) {
        return stringValues.containsKey(new String(key, StandardCharsets.UTF_8));
    }

    @Override
    public long expire(String key, long seconds) {
        expireCalls.put(key, seconds);
        return stringValues.containsKey(key) ? 1L : 0L;
    }

    @Override
    public long expire(byte[] key, long seconds) {
        return expire(new String(key, StandardCharsets.UTF_8), seconds);
    }

    @Override
    public List<Object> mget(String... keys) {
        List<Object> values = new ArrayList<>();
        for (String key : keys) {
            values.add(stringValues.get(key));
        }
        return values;
    }

    @Override
    public List<String> scanIter(String pattern) {
        String prefix = pattern.replace("*", "");
        List<String> keys = new ArrayList<>();
        for (String key : stringValues.keySet()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        return keys;
    }

    /**
     * 最近一次 setex 的 TTL 秒数（测试断言读取）。
     *
     * @return 最近一次 setex 的 TTL 秒数
     */
    public long lastTtl() {
        return lastTtl;
    }
}
