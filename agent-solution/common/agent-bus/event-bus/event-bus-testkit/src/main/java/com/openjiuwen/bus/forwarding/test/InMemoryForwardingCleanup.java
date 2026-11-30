/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.test;

import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * In-memory test double for {@link ForwardingCleanupPort} — NON-PRODUCTION.
 *
 * <p>Sweeps terminal rows past their retention horizon from the paired
 * {@link InMemoryForwardingOutbox} / {@link InMemoryForwardingInbox} stores via their
 * package-private {@code removeTerminalOlderThan} hooks, mirroring the production
 * {@code JdbcForwardingCleanup} contract so upper-layer components can unit-test
 * against either implementation interchangeably: only terminal rows are deleted
 * (ordinary terminal rows follow {@code retention}, DLQ / REJECTED follow the longer
 * {@code dlqRetention}), batches are bounded by {@code batchSize}, and the run stops
 * at the {@code maxRowsPerRun} / {@code maxRunMs} budgets with the same
 * {@link StopReason} semantics.
 *
 * <p>The cross-process advisory lock is simulated by a {@link ReentrantLock} per
 * table, scoped to this double's instance: a concurrent sweep from another thread
 * on the <em>same instance</em> yields {@link StopReason#NO_LOCK} (skip), as a
 * second replica sees the PG session lock held. Two separate instances do NOT
 * share the simulated lock (the production cross-process mutual exclusion lives
 * in the database, not the cleaner) — the JDBC integration test covers that
 * semantic against real advisory locks. The double's clock is a
 * {@link LongSupplier} (epoch millis) so tests control retention thresholds
 * deterministically.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.9.
 *
 * @since 0.1.0
 */
// non-production — test fixture only; real persistence is JdbcForwardingCleanup
public final class InMemoryForwardingCleanup implements ForwardingCleanupPort {
    private final InMemoryForwardingOutbox outbox;
    private final InMemoryForwardingInbox inbox;
    private final LongSupplier clock;
    private final ReentrantLock outboxLock = new ReentrantLock();
    private final ReentrantLock inboxLock = new ReentrantLock();

    /**
     * Construct the cleanup double on the system clock.
     *
     * @param outbox the outbox double whose terminal rows are swept
     * @param inbox  the inbox double whose terminal rows are swept
     */
    public InMemoryForwardingCleanup(InMemoryForwardingOutbox outbox, InMemoryForwardingInbox inbox) {
        this(outbox, inbox, System::currentTimeMillis);
    }

    /**
     * Construct the cleanup double on a controlled clock.
     *
     * @param outbox the outbox double whose terminal rows are swept
     * @param inbox  the inbox double whose terminal rows are swept
     * @param clock  the epoch-millis source for retention thresholds and the run budget
     */
    public InMemoryForwardingCleanup(InMemoryForwardingOutbox outbox, InMemoryForwardingInbox inbox,
                                     LongSupplier clock) {
        this.outbox = Objects.requireNonNull(outbox, "outbox is required");
        this.inbox = Objects.requireNonNull(inbox, "inbox is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Override
    public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
        return purgeTerminal(policy, outboxLock, outbox::removeTerminalOlderThan, List.of(
                // ordinary terminal rows follow retention; DLQ keeps the longer audit window
                new Bucket<>(List.of(ForwardingStatus.Outbox.ACKED,
                        ForwardingStatus.Outbox.EXPIRED), policy.retention()),
                new Bucket<>(List.of(ForwardingStatus.Outbox.DLQ), policy.dlqRetention())));
    }

    @Override
    public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
        return purgeTerminal(policy, inboxLock, inbox::removeTerminalOlderThan, List.of(
                new Bucket<>(List.of(ForwardingStatus.Inbox.CONSUMED,
                        ForwardingStatus.Inbox.DUPLICATE_SUPPRESSED), policy.retention()),
                new Bucket<>(List.of(ForwardingStatus.Inbox.REJECTED), policy.dlqRetention())));
    }

    /**
     * One retention bucket: the terminal statuses swept together and the horizon they
     * share (DLQ / REJECTED buckets carry the longer audit retention).
     */
    private record Bucket<S extends Enum<S>>(List<S> statuses, Duration retention) {
    }

    /** One bounded batch sweep against a store's removal hook. */
    @FunctionalInterface
    private interface Sweeper<S extends Enum<S>> {
        /**
         * Remove up to {@code limit} terminal rows of the given statuses stamped before
         * {@code threshold}.
         *
         * @param statuses the terminal statuses eligible for removal
         * @param threshold the exclusive updatedAt horizon (epoch millis)
         * @param limit the maximum number of rows to remove
         * @return the number of rows removed
         */
        int sweep(List<S> statuses, long threshold, int limit);
    }

    /**
     * Sweep one table's terminal buckets under the simulated advisory lock, mirroring
     * the production run loop: budget checks between batches, the run stops at
     * {@code maxRowsPerRun} / {@code maxRunMs}, and the lock is released in
     * {@code finally} whatever happens.
     *
     * @param policy the retention horizons and batching budget
     * @param lock the simulated advisory lock for the swept table
     * @param sweeper the store's removal hook
     * @param buckets the status buckets to sweep, in order
     * @return the purge outcome for this run
     */
    private <S extends Enum<S>> PurgeResult purgeTerminal(CleanupPolicy policy, ReentrantLock lock,
                                                          Sweeper<S> sweeper, List<Bucket<S>> buckets) {
        Objects.requireNonNull(policy, "policy is required");
        if (policy.advisoryLockEnabled() && !lock.tryLock()) {
            return new PurgeResult(0, StopReason.NO_LOCK, null);
        }
        try {
            // mirrors production: the run starts once the (simulated) advisory lock is held
            long start = clock.getAsLong();
            long deleted = 0L;
            for (Bucket<S> bucket : buckets) {
                long threshold = start - bucket.retention().toMillis();
                long bucketDeleted;
                do {
                    if (clock.getAsLong() - start > policy.maxRunMs()) {
                        return new PurgeResult(deleted, StopReason.BUDGET_TIME, null);
                    }
                    if (deleted >= policy.maxRowsPerRun()) {
                        return new PurgeResult(deleted, StopReason.BUDGET_ROWS, null);
                    }
                    bucketDeleted = sweeper.sweep(bucket.statuses(), threshold, policy.batchSize());
                    deleted += bucketDeleted;
                } while (bucketDeleted > 0);
            }
            return new PurgeResult(deleted, StopReason.COMPLETED, null);
        } finally {
            if (policy.advisoryLockEnabled()) {
                lock.unlock();
            }
        }
    }
}
