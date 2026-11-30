/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic probe counters shared by the FEAT-038/039 SIT fixtures.
 *
 * <p>The counters are read back through the fixture control plane, so the acceptance tests can assert
 * on observable tool-script behavior without mocking the runtime.
 *
 * @since 2026-09-28
 */
public final class ProbeCounters {
    private static final ConcurrentHashMap<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();

    private ProbeCounters() {
    }

    /**
     * Increments the counter of one probe key.
     *
     * @param key probe key
     */
    public static void increment(String key) {
        COUNTS.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
    }

    /**
     * Returns a stable snapshot of all probe counters.
     *
     * @return counter values keyed by probe key
     */
    public static Map<String, Integer> snapshot() {
        Map<String, Integer> snapshot = new LinkedHashMap<>();
        COUNTS.forEach((key, value) -> snapshot.put(key, value.get()));
        return snapshot;
    }

    /**
     * Clears all probe counters.
     */
    public static void clear() {
        COUNTS.clear();
    }
}
