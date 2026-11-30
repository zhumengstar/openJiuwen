/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unit test for {@link ForwardingCleanupScheduler}: the lifecycle schedules ticks on
 * the injected pool at the fixed delay, stop cancels them, and — load-bearing — the
 * tick wrapper swallows any worker failure so {@code scheduleWithFixedDelay} never
 * cancels its future (a killed schedule is a silent cleanup stall).
 */
class ForwardingCleanupSchedulerTest {
    private ThreadPoolTaskScheduler pool;

    @AfterEach
    void tearDown() {
        if (pool != null) {
            pool.shutdown();
        }
    }

    @Test
    void drive_cleanup_swallows_worker_failures() {
        ForwardingCleanupPort throwing = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                throw new IllegalStateException("unexpected purge failure");
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                throw new IllegalStateException("unexpected purge failure");
            }
        };
        ForwardingCleanupWorker worker = new ForwardingCleanupWorker(throwing,
                policy(), policy(), () -> 0L, "i-test");
        ForwardingCleanupScheduler scheduler = new ForwardingCleanupScheduler(worker,
                Duration.ofMillis(50), newPool());

        // must not throw: scheduleWithFixedDelay cancels its future on a thrown task
        scheduler.driveCleanup();
    }

    @Test
    void start_schedules_ticks_and_stop_cancels_them() throws Exception {
        AtomicInteger purges = new AtomicInteger();
        CountDownLatch firstTick = new CountDownLatch(2); // one tick = outbox + inbox purge
        ForwardingCleanupPort counting = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                purges.incrementAndGet();
                firstTick.countDown();
                return new PurgeResult(0, StopReason.COMPLETED, null);
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                purges.incrementAndGet();
                firstTick.countDown();
                return new PurgeResult(0, StopReason.COMPLETED, null);
            }
        };
        AtomicLong clock = new AtomicLong(1_000L);
        ForwardingCleanupWorker worker = new ForwardingCleanupWorker(counting,
                policy(), policy(), clock::incrementAndGet, "i-test");
        ForwardingCleanupScheduler scheduler = new ForwardingCleanupScheduler(worker,
                Duration.ofMillis(10), newPool());

        assertThat(scheduler.isRunning()).isFalse();
        scheduler.start();
        try {
            assertThat(scheduler.isRunning()).isTrue();
            assertThat(firstTick.await(5, TimeUnit.SECONDS))
                    .as("ticks fire at the fixed delay").isTrue();

            scheduler.stop();
            assertThat(scheduler.isRunning()).isFalse();

            int afterStop = purges.get();
            Thread.sleep(150); // ~15 missed intervals if stop failed to cancel
            assertThat(purges.get()).as("no further ticks after stop").isEqualTo(afterStop);
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void phase_starts_last_and_stops_first() {
        ForwardingCleanupScheduler scheduler = new ForwardingCleanupScheduler(
                noopWorker(), Duration.ofMillis(50), newPool());
        assertThat(scheduler.getPhase()).isEqualTo(Integer.MAX_VALUE - 10);
    }

    @Test
    void constructor_rejects_bad_arguments() {
        assertThatThrownBy(() -> new ForwardingCleanupScheduler(null,
                Duration.ofMillis(50), newPool())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupScheduler(noopWorker(),
                null, newPool())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ForwardingCleanupScheduler(noopWorker(),
                Duration.ZERO, newPool())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForwardingCleanupScheduler(noopWorker(),
                Duration.ofMillis(-1), newPool())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForwardingCleanupScheduler(noopWorker(),
                Duration.ofMillis(50), null)).isInstanceOf(NullPointerException.class);
    }

    private ThreadPoolTaskScheduler newPool() {
        pool = new ThreadPoolTaskScheduler();
        pool.setPoolSize(1);
        pool.setThreadNamePrefix("bus-cleanup-test-");
        pool.initialize();
        return pool;
    }

    private static ForwardingCleanupWorker noopWorker() {
        ForwardingCleanupPort noop = new ForwardingCleanupPort() {
            @Override
            public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
                return new PurgeResult(0, StopReason.COMPLETED, null);
            }

            @Override
            public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
                return new PurgeResult(0, StopReason.COMPLETED, null);
            }
        };
        return new ForwardingCleanupWorker(noop, policy(), policy(), () -> 0L, "i-test");
    }

    private static CleanupPolicy policy() {
        return new CleanupPolicy(Duration.ofDays(7), Duration.ofDays(30), 500, 50_000, 30_000, true);
    }
}
