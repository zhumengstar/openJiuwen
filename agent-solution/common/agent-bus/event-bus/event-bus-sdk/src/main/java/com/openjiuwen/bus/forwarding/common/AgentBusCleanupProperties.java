/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Terminal-row TTL cleanup knobs (v830 P1 gap), bound from {@code agent-bus.cleanup.*}.
 *
 * <p>Consumed by {@code AgentBusCleanupAutoConfiguration} to assemble the cleanup
 * worker/scheduler: retention horizons select which terminal rows the sweep deletes
 * (ordinary terminal rows vs the longer DLQ / REJECTED audit window), the budget knobs
 * bound one run (batch size, row budget, wall-clock budget), and
 * {@code advisory-lock-enabled} toggles the cross-process mutex for replicas sharing
 * one database (off = rely on idempotent deletes alone; testing convenience).
 *
 * <p>Record style with defaults in the compact constructor (the
 * {@code AgentBusBrokerProperties} convention for this prefix family): Spring Boot
 * constructor binding passes {@code null} for absent YAML keys, which the compact
 * constructor replaces with the defaults below. {@code enabled} is intentionally
 * <em>not</em> a component — it is only the autoconfiguration's
 * {@code @ConditionalOnProperty} condition key, exactly like
 * {@code agent-bus.reliability.enabled}, and is never bound to a properties object.
 *
 * <p>Lives in {@code forwarding.common} — the Spring-licensed shared-config plane
 * (ADR-0163); no RocketMQ types.
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "agent-bus.cleanup")
public record AgentBusCleanupProperties(
        Long intervalMs,
        Integer batchSize,
        Integer maxRowsPerRun,
        Long maxRunMs,
        Boolean advisoryLockEnabled,
        Outbox outbox,
        Inbox inbox
) {
    /** Default sweep cadence: one cleanup tick every 5 minutes. */
    static final long DEFAULT_INTERVAL_MS = 300_000L;

    /** Default batch size for the bounded DELETE statements. */
    static final int DEFAULT_BATCH_SIZE = 500;

    /** Default row budget for one run (the rest defers to the next tick). */
    static final int DEFAULT_MAX_ROWS_PER_RUN = 50_000;

    /** Default wall-clock budget for one run. */
    static final long DEFAULT_MAX_RUN_MS = 30_000L;

    public AgentBusCleanupProperties {
        if (intervalMs == null || intervalMs <= 0) {
            intervalMs = DEFAULT_INTERVAL_MS;
        }
        if (batchSize == null || batchSize <= 0) {
            batchSize = DEFAULT_BATCH_SIZE;
        }
        if (maxRowsPerRun == null || maxRowsPerRun <= 0) {
            maxRowsPerRun = DEFAULT_MAX_ROWS_PER_RUN;
        }
        if (maxRunMs == null || maxRunMs <= 0) {
            maxRunMs = DEFAULT_MAX_RUN_MS;
        }
        if (advisoryLockEnabled == null) {
            advisoryLockEnabled = true;
        }
        if (outbox == null) {
            outbox = new Outbox(null, null);
        }
        if (inbox == null) {
            inbox = new Inbox(null, null);
        }
    }

    /**
     * Outbox retention horizons.
     *
     * @param retention horizon for ordinary terminal rows (ACKED / EXPIRED)
     * @param dlqRetention horizon for DLQ rows (longer, for post-mortem audit)
     */
    public record Outbox(Duration retention, Duration dlqRetention) {
        /** Default ordinary-terminal retention: 7 days. */
        static final Duration DEFAULT_RETENTION = Duration.ofDays(7);

        /** Default DLQ retention: 30 days. */
        static final Duration DEFAULT_DLQ_RETENTION = Duration.ofDays(30);

        public Outbox {
            if (retention == null) {
                retention = DEFAULT_RETENTION;
            }
            if (dlqRetention == null) {
                dlqRetention = DEFAULT_DLQ_RETENTION;
            }
        }
    }

    /**
     * Inbox retention horizons.
     *
     * @param retention horizon for ordinary terminal rows (CONSUMED / DUPLICATE_SUPPRESSED)
     * @param dlqRetention horizon for REJECTED rows (longer, for post-mortem audit)
     */
    public record Inbox(Duration retention, Duration dlqRetention) {
        /** Default ordinary-terminal retention: 7 days. */
        static final Duration DEFAULT_RETENTION = Duration.ofDays(7);

        /** Default REJECTED retention: 30 days. */
        static final Duration DEFAULT_DLQ_RETENTION = Duration.ofDays(30);

        public Inbox {
            if (retention == null) {
                retention = DEFAULT_RETENTION;
            }
            if (dlqRetention == null) {
                dlqRetention = DEFAULT_DLQ_RETENTION;
            }
        }
    }
}
