/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * DaToolServiceProbes 单元测试：/ready 只读快照不阻塞，过期才刷新，同一时刻只刷新一次，中断与关停时不留脏状态。
 *
 * @since 0.1.3
 */
class DaToolServiceProbesTest {
    private static final Map<String, String> PENDING = Map.of("tool-platform", DaDeploymentCheck.PROBING);
    private static final Map<String, String> UP = Map.of("tool-platform", "up");

    private final AtomicLong now = new AtomicLong(1_000L);
    private final AtomicInteger probes = new AtomicInteger();

    @Test
    void current_returnsPendingFirst_thenSnapshot_reprobesOnlyAfterTtl() {
        DaToolServiceProbes cache = cache(() -> {
            probes.incrementAndGet();
            return UP;
        }, Runnable::run);

        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(cache.current()).isEqualTo(UP);
        now.addAndGet(29_999L);
        assertThat(cache.current()).isEqualTo(UP);
        assertThat(probes).hasValue(1);

        now.addAndGet(1L);
        assertThat(cache.current()).isEqualTo(UP);
        assertThat(probes).hasValue(2);
    }

    @Test
    void refresh_whileRunning_notStartedTwice_andCallbackGetsStates() {
        List<Runnable> queued = new ArrayList<>();
        DaToolServiceProbes cache = cache(() -> UP, queued::add);
        AtomicReference<Map<String, String>> probed = new AtomicReference<>();

        cache.refresh(probed::set);
        cache.refresh(probed::set);
        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(queued).hasSize(1);

        queued.get(0).run();
        assertThat(probed.get()).isEqualTo(UP);
        assertThat(cache.current()).isEqualTo(UP);
    }

    @Test
    void probeInterrupted_keepsLastSnapshot_andAllowsNextRefresh() {
        AtomicInteger calls = new AtomicInteger();
        DaToolServiceProbes cache = cache(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new CancellationException("tool service probe interrupted");
            }
            return UP;
        }, Runnable::run);

        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(cache.current()).isEqualTo(UP);
        assertThat(calls).hasValue(2);
    }

    @Test
    void executorShutDown_refreshDropped_withoutStuckFlag() {
        AtomicInteger submits = new AtomicInteger();
        Executor rejecting = task -> {
            submits.incrementAndGet();
            throw new RejectedExecutionException("shut down");
        };
        DaToolServiceProbes cache = cache(() -> UP, rejecting);

        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(cache.current()).isEqualTo(PENDING);
        assertThat(submits).hasValue(2);
    }

    private DaToolServiceProbes cache(Supplier<Map<String, String>> prober, Executor executor) {
        return new DaToolServiceProbes(prober, PENDING, 30_000L, now::get, executor);
    }
}
