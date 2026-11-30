/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.spi;

import java.time.Duration;

/**
 * Terminal-row TTL cleanup port for the C3 outbox / inbox substrates (v830 P1 gap:
 * terminal rows were only ever transitioned, never deleted, so long-running
 * deployments grow the tables unboundedly).
 *
 * <p>Implementations MUST: <b>① only delete terminal rows</b> (outbox
 * {@code ACKED/DLQ/EXPIRED}; inbox {@code CONSUMED/REJECTED/DUPLICATE_SUPPRESSED}) —
 * in-flight rows are never touched, so the claim hot path and lease guards are
 * unaffected; <b>② mutually exclude concurrent cleaners on the same database</b>
 * (PG session-level advisory lock on a fixed lock key) so multi-replica / shared-DB
 * deployments (gateway + relay) do not race; <b>③ delete in bounded batches</b> so
 * no long transaction holds locks or bloats WAL.
 *
 * <p>Unlike {@link ForwardingOutboxPort} / {@link ForwardingInboxPort}, cleanup is a
 * <em>maintenance</em> operation: it runs as the table owner (bypassing RLS) and
 * deletes terminal rows across all tenants in one sweep, rather than scoping every
 * operation by {@code tenantId}. The per-tenant delivery paths stay RLS-bound.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.1;
 * {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-persistence.md} §7.
 *
 * @since 0.1.0
 */
public interface ForwardingCleanupPort {
    /**
     * Delete outbox terminal rows past their retention horizon: {@code ACKED} /
     * {@code EXPIRED} follow {@code policy.retention()}; {@code DLQ} follows
     * {@code policy.dlqRetention()} (longer, for post-mortem audit).
     *
     * @param policy the retention horizons and batching budget for this run
     * @return the purge outcome (deleted row count + stop reason)
     */
    PurgeResult purgeOutboxTerminal(CleanupPolicy policy);

    /**
     * Delete inbox terminal rows past their retention horizon: {@code CONSUMED} /
     * {@code DUPLICATE_SUPPRESSED} follow {@code policy.retention()}; {@code REJECTED}
     * follows {@code policy.dlqRetention()} (longer, for post-mortem audit).
     *
     * @param policy the retention horizons and batching budget for this run
     * @return the purge outcome (deleted row count + stop reason)
     */
    PurgeResult purgeInboxTerminal(CleanupPolicy policy);

    /**
     * Retention horizons and batching budget for one cleanup run.
     *
     * @param retention the retention horizon for ordinary terminal rows
     * @param dlqRetention the (longer) retention horizon for DLQ / REJECTED rows
     * @param batchSize rows deleted per batch statement (bounded transactions)
     * @param maxRowsPerRun row budget for one run; the run stops early once reached
     * @param maxRunMs wall-clock budget for one run; the run stops early once exceeded
     * @param advisoryLockEnabled whether the cross-process advisory lock is taken
     */
    record CleanupPolicy(Duration retention, Duration dlqRetention,
            int batchSize, int maxRowsPerRun, long maxRunMs,
            boolean advisoryLockEnabled) {
    }

    /**
     * Outcome of one cleanup run.
     *
     * @param deletedRows rows actually deleted by this run (already-committed batches
     *                    count even when a later batch fails)
     * @param stoppedReason why the run ended
     * @param error the failure that aborted the run ({@code null} unless ERROR)
     */
    record PurgeResult(long deletedRows, StopReason stoppedReason, Throwable error) {
        /** Why a cleanup run ended. */
        public enum StopReason {
            /** Every bucket was drained to zero eligible rows. */
            COMPLETED,
            /** The run stopped at the {@code maxRowsPerRun} budget. */
            BUDGET_ROWS,
            /** The run stopped at the {@code maxRunMs} budget. */
            BUDGET_TIME,
            /** The advisory lock was held by another cleaner; this run skipped. */
            NO_LOCK,
            /** A batch failed; already-committed batches stand, the rest is deferred. */
            ERROR
        }
    }
}
