/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;

/**
 * Production driver that periodically fires the terminal-row TTL cleanup tick
 * ({@link ForwardingCleanupWorker#runOnce}) on a dedicated
 * {@link ThreadPoolTaskScheduler}, mirroring the isolation rationale of
 * {@code RelayScheduler}: a hung cleanup batch blocks only its own single thread,
 * never the relay ticks, the gateway dispatcher, or registry probes on the global
 * {@code @Scheduled} pool. The pool is NOT owned here — the autoconfiguration
 * exposes it as a {@code @Bean(destroyMethod = "shutdown")} (the
 * {@code EventBusRelaySchedulingConfig} pattern), so this lifecycle only cancels
 * its scheduled future on stop.
 *
 * <p><b>Fault isolation is load-bearing:</b> {@code scheduleWithFixedDelay} cancels
 * its future if the task throws, so the tick is wrapped in try/catch
 * (RuntimeException) — a thrown tick is logged + swallowed and the schedule keeps
 * firing. {@code ForwardingCleanupWorker.runOnce} already never throws for purge
 * errors; this wrapper is the second layer for anything unexpected, so cleanup
 * can never silently stop after one bad tick. (Note the Framework 7 signature:
 * {@code scheduleWithFixedDelay(Runnable, Duration)} — the {@code long}-delay
 * overloads were removed.)
 *
 * <p><b>Phase:</b> {@code Integer.MAX_VALUE - 10} — cleanup starts last and stops
 * first among the bus lifecycles (relay scheduler is {@code Integer.MIN_VALUE + 101},
 * gateway dispatcher {@code Integer.MIN_VALUE + 200}), so forwarding drains before
 * the sweep is shut down and the sweep only begins once everything else is up.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.4;
 * {@code docs/superpowers/specs/2026-07-15-relay-scheduler-design.md} §4.4 (pattern).
 *
 * @since 0.1.0
 */
public final class ForwardingCleanupScheduler implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ForwardingCleanupScheduler.class);

    private final ForwardingCleanupWorker worker;
    private final Duration interval;
    private final ThreadPoolTaskScheduler scheduler;

    private volatile boolean running;
    private volatile ScheduledFuture<?> task;

    /**
     * Construct the cleanup scheduler.
     *
     * @param worker    the cleanup tick to fire periodically
     * @param interval  the fixed delay between ticks (must be positive)
     * @param scheduler the dedicated pool driving the ticks (owned by the
     *                  autoconfiguration bean, not by this lifecycle)
     */
    public ForwardingCleanupScheduler(ForwardingCleanupWorker worker, Duration interval,
                                      ThreadPoolTaskScheduler scheduler) {
        this.worker = Objects.requireNonNull(worker, "worker is required");
        this.interval = Objects.requireNonNull(interval, "interval is required");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("interval must be positive");
        }
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler is required");
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        task = scheduler.scheduleWithFixedDelay(this::driveCleanup, interval);
        running = true;
    }

    @Override
    public synchronized void stop() {
        running = false;
        ScheduledFuture<?> snapshot = task;
        task = null;
        if (snapshot != null) {
            snapshot.cancel(false);
        }
        // The pool's lifecycle belongs to the autoconfiguration bean (destroyMethod =
        // "shutdown"); this lifecycle only cancels its future.
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Start last, stop first: forwarding must be fully up before the first sweep,
        // and fully drained before the sweep is shut down.
        return Integer.MAX_VALUE - 10;
    }

    /**
     * One cleanup tick, fault-isolated: {@code scheduleWithFixedDelay} cancels its
     * future if the task throws, so the failure types a tick can realistically raise
     * (mirroring {@code RelayScheduler}'s isolation set) are logged and swallowed and
     * the schedule keeps firing. Package-private for tests.
     */
    void driveCleanup() {
        try {
            worker.runOnce();
        } catch (IllegalStateException | NullPointerException e) {
            log.warn("bus cleanup tick failed; will retry next fire", e);
        }
    }
}
