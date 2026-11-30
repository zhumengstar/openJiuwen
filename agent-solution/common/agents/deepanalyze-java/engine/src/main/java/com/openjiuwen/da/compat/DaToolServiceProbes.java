/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 服务化工具服务探活结果的缓存。
 *
 * <p>{@code /ready} 不鉴权、可能被频繁调用，不能在请求线程里同步串行探活（服务没起时每次请求要等探活超时，
 * 并发调用会占住 Web 线程）。这里 {@link #current()} 只读快照；快照过期时交给探活线程刷新，同一时刻只有
 * 一次刷新在跑，调用方不等它。引擎启动后还没探完时，配了地址的服务记为 {@link DaDeploymentCheck#PROBING}。
 * 探活线程被中断（引擎关停）时本轮刷新就此结束，快照保持上一次的。</p>
 *
 * @since 0.1.3
 */
final class DaToolServiceProbes {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaToolServiceProbes.class);

    private final Supplier<Map<String, String>> prober;
    private final Map<String, String> pending;
    private final long ttlMillis;
    private final LongSupplier clock;
    private final Executor executor;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
    private final AtomicBoolean isRefreshing = new AtomicBoolean();

    /**
     * 构造探活缓存。
     *
     * @param prober 探一轮全部服务（阻塞，只在 executor 里调用）
     * @param pending 还没探过时的状态
     * @param ttlMillis 快照有效期（毫秒）
     * @param clock 时钟（毫秒）
     * @param executor 探活线程
     */
    DaToolServiceProbes(Supplier<Map<String, String>> prober, Map<String, String> pending, long ttlMillis,
            LongSupplier clock, Executor executor) {
        this.prober = prober;
        this.pending = Collections.unmodifiableMap(new LinkedHashMap<>(pending));
        this.ttlMillis = ttlMillis;
        this.clock = clock;
        this.executor = executor;
    }

    /**
     * 当前快照（不阻塞）；快照不存在或已过期时顺带发起一次刷新。
     *
     * @return 服务名 → 状态
     */
    Map<String, String> current() {
        Snapshot last = snapshot.get();
        if (last == null || clock.getAsLong() - last.takenAt() >= ttlMillis) {
            refresh(states -> LOGGER.debug("tool services probed: {}", states));
        }
        return last == null ? pending : last.states();
    }

    /**
     * 发起一次刷新（已有刷新在跑时不重复发起）；探完后把结果交给 onProbed。
     *
     * @param onProbed 探完后的回调（在探活线程里执行）
     */
    void refresh(Consumer<Map<String, String>> onProbed) {
        if (!isRefreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> runRefresh(onProbed));
        } catch (RejectedExecutionException rejected) {
            // 探活线程已关停（引擎在关停）：不再刷新
            isRefreshing.set(false);
        }
    }

    private void runRefresh(Consumer<Map<String, String>> onProbed) {
        try {
            Map<String, String> states = Collections.unmodifiableMap(new LinkedHashMap<>(prober.get()));
            snapshot.set(new Snapshot(states, clock.getAsLong()));
            onProbed.accept(states);
        } catch (CancellationException cancelled) {
            LOGGER.debug("tool service probe stopped: {}", cancelled.getMessage());
        } finally {
            isRefreshing.set(false);
        }
    }

    private record Snapshot(Map<String, String> states, long takenAt) {
    }
}
