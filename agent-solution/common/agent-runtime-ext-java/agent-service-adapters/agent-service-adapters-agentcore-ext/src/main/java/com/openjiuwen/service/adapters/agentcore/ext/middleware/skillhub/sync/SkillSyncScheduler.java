/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubThreadFactory;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Schedules after completion, with one pending trigger and no queued periodic work.
 *
 * @since 2026-10-23
 */
public final class SkillSyncScheduler implements AutoCloseable {
    private final SkillSyncService service;
    private final SkillSyncProperties properties;
    private final HubRequestBackoff backoff;
    private final long recoveryMinimumSeconds;
    private final ScheduledExecutorService timer;
    private ScheduledFuture<?> next;
    private boolean closed;
    private boolean first = true;

    public SkillSyncScheduler(SkillSyncService service, SkillSyncProperties properties, HubRequestBackoff backoff) {
        this(service, properties, backoff, 30);
    }

    /**
     * Creates a scheduler with an injectable recovery floor for deterministic tests.
     *
     * @param service sync service to trigger
     * @param properties poll and jitter settings
     * @param backoff shared hub backoff state
     * @param recoveryMinimumSeconds lower bound for recovery retries, in seconds
     */
    SkillSyncScheduler(
            SkillSyncService service, SkillSyncProperties properties, HubRequestBackoff backoff,
            long recoveryMinimumSeconds) {
        this.service = service;
        this.properties = properties;
        this.backoff = backoff;
        this.recoveryMinimumSeconds = recoveryMinimumSeconds;
        timer = new ScheduledThreadPoolExecutor(1, new SkillHubThreadFactory("skillhub-schedule"));
    }

    /**
     * Arms the next round after one finishes; a conflicting poll trigger is dropped instead of
     * queued.
     *
     * @param report finished round report deciding recovery timing
     */
    public synchronized void completed(SkillSyncReport report) {
        if (closed) {
            return;
        }
        boolean recover = !service.initialTargetSatisfied();
        if (!recover && !properties.isPollEnabled()) {
            if (next != null) {
                next.cancel(false);
            }
            next = null;
            return;
        }
        Duration delay = first ? properties.getPollInitialDelay() : properties.getPollInterval();
        first = false;
        if (recover) {
            delay = recoveryDelay(
                Math.max(recoveryMinimumSeconds, backoff.retryAfterSeconds()), properties.getPollJitter());
        } else {
            delay = pollDelay(delay, properties.getPollJitter());
        }
        schedule(delay, recover ? SkillSyncService.TriggerSource.RECOVERY : SkillSyncService.TriggerSource.POLL);
    }

    /**
     * Applies an upward jitter to one recovery delay so retry-after and the recovery floor are
     * never shortened.
     *
     * @param minimumSeconds lower bound before jitter, in seconds
     * @param jitter configured jitter ratio, between 0 and 1
     * @return recovery delay no shorter than the configured floor
     */
    static Duration recoveryDelay(long minimumSeconds, double jitter) {
        long baseMillis = TimeUnit.SECONDS.toMillis(minimumSeconds);
        if (jitter <= 0) {
            return Duration.ofMillis(Math.max(1, baseMillis));
        }
        long jitterMillis = (long) (baseMillis * ThreadLocalRandom.current().nextDouble(0, jitter));
        return Duration.ofMillis(Math.max(1, baseMillis + jitterMillis));
    }

    /**
     * Applies the configured jitter to one polling delay.
     *
     * @param delay base polling delay
     * @param jitter configured jitter ratio, between 0 and 1
     * @return jittered polling delay
     */
    private static Duration pollDelay(Duration delay, double jitter) {
        return jitteredDelay(delay.toMillis(), jitter);
    }

    /**
     * Multiplies a base delay by a random factor within the configured jitter range.
     *
     * @param baseMillis base delay in milliseconds
     * @param jitter configured jitter ratio, between 0 and 1
     * @return positive jittered delay
     */
    private static Duration jitteredDelay(long baseMillis, double jitter) {
        long result = (long) (baseMillis
                * (1 + ThreadLocalRandom.current().nextDouble(-1, 1) * jitter));
        return Duration.ofMillis(Math.max(1, result));
    }

    private synchronized void schedule(Duration delay, SkillSyncService.TriggerSource source) {
        if (closed) {
            return;
        }
        if (next != null) {
            next.cancel(false);
        }
        next = timer.schedule(() -> trigger(source), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    private synchronized void trigger(SkillSyncService.TriggerSource source) {
        if (closed) {
            return;
        }
        var result = service.requestSync(source);
        if (result.status() == 429) {
            schedule(Duration.ofSeconds(Math.max(1, result.retryAfterSeconds())), source);
        }
        // 409 is coalesced: the running task's completion schedules the next trigger.
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (next != null) {
            next.cancel(false);
        }
        timer.shutdown();
    }
}
