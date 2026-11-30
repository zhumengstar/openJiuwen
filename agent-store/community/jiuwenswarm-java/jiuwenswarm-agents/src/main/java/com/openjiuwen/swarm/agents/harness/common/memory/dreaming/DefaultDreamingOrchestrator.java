/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory.dreaming;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Default {@link DreamingOrchestrator} backed by a {@link ScheduledExecutorService}.
 *
 * <p>NOTE (Risk 9): this is the fallback implementation used while
 * agent-core-java does not ship {@code DreamingOrchestrator}. It mirrors the
 * Python contract — {@code start} schedules the sweep on an interval,
 * {@code busy_checker} short-circuits a sweep when the system is busy, and
 * {@code stop} is idempotent. When the upstream class lands, swap
 * {@link Dreaming.DreamingOrchestratorHolder#FACTORY} to delegate to it.
 *
 * @since 0.2.5
 */
public final class DefaultDreamingOrchestrator implements DreamingOrchestrator {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultDreamingOrchestrator.class);

    private final Supplier<CompletableFuture<Void>> sweepFn;
    private final double intervalSeconds;
    private final Supplier<Boolean> busyChecker;
    private final String name;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public DefaultDreamingOrchestrator(
            Supplier<CompletableFuture<Void>> sweepFn,
            double intervalSeconds,
            Supplier<Boolean> busyChecker,
            String name) {
        this.sweepFn = sweepFn;
        this.intervalSeconds = Math.max(intervalSeconds, 1.0);
        this.busyChecker = busyChecker != null ? busyChecker : () -> false;
        this.name = name != null ? name : "dreaming";
    }

    @Override
    public CompletableFuture<Void> start() {
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name + "-scheduler");
            t.setDaemon(true);
            return t;
        });
        long delayMs = (long) (intervalSeconds * 1000.0);
        scheduler.scheduleWithFixedDelay(this::tick, delayMs, delayMs, TimeUnit.MILLISECONDS);
        LOG.info("[{}] started (interval={}s)", name, intervalSeconds);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stop() {
        if (!running.compareAndSet(true, false)) {
            return CompletableFuture.completedFuture(null);
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        LOG.info("[{}] stopped", name);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void tick() {
        try {
            if (busyChecker.get()) {
                LOG.debug("[{}] busy, skipping sweep", name);
                return;
            }
            sweepFn.get().join();
        } catch (Throwable t) {
            LOG.warn("[{}] sweep tick failed: {}", name, t.toString());
        }
    }
}
