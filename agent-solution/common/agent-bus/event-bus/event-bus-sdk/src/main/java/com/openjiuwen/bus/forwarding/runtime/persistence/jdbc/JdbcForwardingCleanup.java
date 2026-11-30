/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.persistence.jdbc;

import com.openjiuwen.bus.forwarding.runtime.EpochClock;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import javax.sql.DataSource;

/**
 * Postgres JDBC adapter for the terminal-row TTL cleanup (v830 P1 gap: outbox /
 * inbox terminal rows were only ever transitioned, never deleted).
 *
 * <p>Implements {@link ForwardingCleanupPort} against
 * {@code agent_bus_forwarding_outbox} / {@code agent_bus_forwarding_inbox}: deletes
 * terminal rows (outbox {@code ACKED/DLQ/EXPIRED}; inbox
 * {@code CONSUMED/REJECTED/DUPLICATE_SUPPRESSED}) whose {@code updated_at} is older
 * than the policy's retention horizon, in bounded batches. In-flight rows are never
 * touched — the claim paths only admit {@code PENDING} / {@code RETRY_SCHEDULED} /
 * expired-lease {@code DISPATCHING}, so cleanup cannot race an in-flight delivery.
 *
 * <h2>Single-connection advisory lock (load-bearing)</h2>
 * <p>The cross-process mutex is a PG <em>session</em>-level advisory lock
 * ({@code pg_try_advisory_lock(classid, objid)}), and session-level locks bind to the
 * <em>physical connection</em>. This adapter therefore pins ONE connection for the
 * entire purge run: {@code getConnection()} once → lock → batched DELETEs →
 * {@code finally} unlock → try-with-resources returns the connection. A
 * per-statement template over a pool (Hikari is the production DataSource) would
 * borrow a different connection for the unlock, which returns {@code false} and
 * strands the lock on a pooled connection — every subsequent tick, from this process
 * or any replica sharing the database, would then see {@code NO_LOCK} forever
 * (silent cleanup stall). The V5 partial cleanup indexes back the batched DELETE's
 * {@code ctid} subquery, and each batch is a single auto-commit statement, so the
 * pinned connection still commits per batch: short transactions, no long lock
 * holds, bounded WAL per batch. If the connection dies mid-run, PG releases the
 * session lock automatically (defence in depth beyond the explicit unlock).
 *
 * <h2>Deliberate divergence from the delivery adapters: no {@code withTenant}</h2>
 * <p>{@link JdbcForwardingOutbox} / {@link JdbcForwardingInbox} wrap every statement
 * in a tenant-bound transaction ({@code set_config('app.tenant_id')} + RLS
 * defence-in-depth). Cleanup is a <em>maintenance</em> operation: it runs as the
 * table owner (the deployment's app user is the Flyway owner, which bypasses RLS)
 * and sweeps terminal rows across all tenants in one pass. The per-tenant delivery
 * paths are unaffected. If FORCE RLS is ever enabled (gap analysis §2.3), this class
 * needs a dedicated {@code BYPASSRLS} service role or explicit per-tenant sweeps —
 * flagged in the design document §5.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.2/§5;
 * {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-persistence.md} §7.
 *
 * @since 0.1.0
 */
public final class JdbcForwardingCleanup implements ForwardingCleanupPort {
    /**
     * Advisory-lock class id shared by both table locks. {@code int} (not long): the
     * two-key advisory-lock form is {@code pg_try_advisory_lock(int4, int4)} — a bigint
     * parameter would fail function resolution.
     */
    private static final int LOCK_CLASSID = 20260825;

    /** Advisory-lock obj id for the outbox sweep (paired with {@link #LOCK_CLASSID}). */
    private static final int LOCK_OUTBOX_OBJID = 1;

    /** Advisory-lock obj id for the inbox sweep (paired with {@link #LOCK_CLASSID}). */
    private static final int LOCK_INBOX_OBJID = 2;

    private static final String OUTBOX_TABLE = "agent_bus_forwarding_outbox";
    private static final String INBOX_TABLE = "agent_bus_forwarding_inbox";

    private final DataSource dataSource;
    private final EpochClock clock;

    /**
     * Construct the cleanup adapter.
     *
     * @param dataSource the backing Postgres datasource (the outbox/inbox tables)
     * @param clock      the epoch-millis source for retention thresholds and the
     *                   run budget (injected so tests control time)
     */
    public JdbcForwardingCleanup(DataSource dataSource, EpochClock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Override
    public PurgeResult purgeOutboxTerminal(CleanupPolicy policy) {
        return purgeTerminal(policy, OUTBOX_TABLE, LOCK_OUTBOX_OBJID, List.of(
                // ordinary terminal rows follow retention; DLQ keeps the longer audit window
                new Bucket(List.of("ACKED", "EXPIRED"), policy.retention()),
                new Bucket(List.of("DLQ"), policy.dlqRetention())));
    }

    @Override
    public PurgeResult purgeInboxTerminal(CleanupPolicy policy) {
        return purgeTerminal(policy, INBOX_TABLE, LOCK_INBOX_OBJID, List.of(
                new Bucket(List.of("CONSUMED", "DUPLICATE_SUPPRESSED"), policy.retention()),
                new Bucket(List.of("REJECTED"), policy.dlqRetention())));
    }

    /**
     * One retention bucket: the terminal statuses swept together and the horizon they
     * share (DLQ / REJECTED buckets carry the longer audit retention).
     */
    private record Bucket(List<String> statuses, Duration retention) {
    }

    /**
     * Sweep one table's terminal buckets on a single pinned connection (see the class
     * javadoc for why the connection pinning is load-bearing). Budget checks run
     * between batches: the run stops at {@code maxRunMs} / {@code maxRowsPerRun}
     * whatever remains is deferred to the next tick. Committed batches stand even
     * when a later batch fails (each batch is its own auto-commit transaction).
     *
     * @param policy  the retention horizons and batching budget
     * @param table   the table being swept
     * @param lockObj the advisory-lock obj id for this table
     * @param buckets the status buckets to sweep, in order
     * @return the purge outcome for this run
     */
    private PurgeResult purgeTerminal(CleanupPolicy policy, String table, int lockObj,
                                      List<Bucket> buckets) {
        Objects.requireNonNull(policy, "policy is required");
        long deleted = 0L;
        try (Connection conn = dataSource.getConnection()) {
            // Auto-commit keeps every batch its own short transaction (also the pool's
            // default; explicit so a non-default borrower cannot widen the tx).
            conn.setAutoCommit(true);
            if (policy.advisoryLockEnabled() && !tryAcquireLock(conn, LOCK_CLASSID, lockObj)) {
                return new PurgeResult(0, StopReason.NO_LOCK, null);
            }
            try {
                // Budget and retention are measured from the sweep start — AFTER the
                // connection borrow and lock acquisition, so the run budget covers the
                // purge work itself, not pool/connection latency.
                long start = clock.epochMillis();
                for (Bucket bucket : buckets) {
                    long threshold = start - bucket.retention().toMillis();
                    long bucketDeleted;
                    do {
                        if (clock.epochMillis() - start > policy.maxRunMs()) {
                            return new PurgeResult(deleted, StopReason.BUDGET_TIME, null);
                        }
                        if (deleted >= policy.maxRowsPerRun()) {
                            return new PurgeResult(deleted, StopReason.BUDGET_ROWS, null);
                        }
                        bucketDeleted = deleteBatch(conn, table, bucket.statuses(),
                                threshold, policy.batchSize());
                        deleted += bucketDeleted;
                    } while (bucketDeleted > 0);
                }
                return new PurgeResult(deleted, StopReason.COMPLETED, null);
            } finally {
                if (policy.advisoryLockEnabled()) {
                    releaseLock(conn, LOCK_CLASSID, lockObj);
                }
            }
        } catch (SQLException | RuntimeException e) {
            // Committed batches stand; the run aborts and the next tick continues.
            return new PurgeResult(deleted, StopReason.ERROR, e);
        }
    }

    /**
     * Delete one bounded batch of terminal rows. PG has no {@code DELETE ... LIMIT},
     * so the batch is a {@code ctid} subquery — {@code ORDER BY updated_at LIMIT n
     * FOR UPDATE SKIP LOCKED} — which walks the V5 partial cleanup index and skips
     * rows another transaction already holds. Runs as a single auto-commit statement
     * on the pinned connection.
     *
     * @param conn the pinned connection the whole purge run holds
     * @param table the table being swept
     * @param statuses the terminal statuses eligible for this batch
     * @param threshold the exclusive updated_at horizon (epoch millis)
     * @param batchSize the maximum number of rows this batch deletes
     * @return the number of rows this batch deleted
     * @throws SQLException when the batch statement fails
     */
    private long deleteBatch(Connection conn, String table, List<String> statuses,
                             long threshold, int batchSize) throws SQLException {
        String placeholders = String.join(",", Collections.nCopies(statuses.size(), "?"));
        String sql = "DELETE FROM " + table
                + " WHERE ctid IN ("
                + "   SELECT ctid FROM " + table
                + "   WHERE status IN (" + placeholders + ") AND updated_at < ?"
                + "   ORDER BY updated_at"
                + "   LIMIT ?"
                + "   FOR UPDATE SKIP LOCKED"
                + ")";
        try (PreparedStatement ps = conn.prepareStatement(sql)) { // NOSONAR: java:S2077 - 数据全参数化，仅常量表名与 ? 占位符动态拼接
            int i = 1;
            for (String status : statuses) {
                ps.setString(i++, status);
            }
            ps.setLong(i++, threshold);
            ps.setInt(i++, batchSize);
            return ps.executeUpdate();
        }
    }

    /**
     * Try to take the session-level advisory lock on the pinned connection. Returns
     * {@code false} when another cleaner (another replica, or the gateway process on
     * a shared database) holds it — the caller skips this run.
     *
     * @param conn the pinned connection the whole purge run holds
     * @param classId the advisory-lock class id (fixed constant)
     * @param objId the advisory-lock obj id selecting the swept table
     * @return whether this run holds the lock
     * @throws SQLException when the lock statement fails
     */
    private boolean tryAcquireLock(Connection conn, int classId, int objId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
            ps.setInt(1, classId);
            ps.setInt(2, objId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /**
     * Release the advisory lock on the pinned connection. The boolean result is
     * consumed but not asserted: on abnormal paths the lock may already be gone, and
     * the connection close that follows releases any session lock regardless — the
     * explicit unlock plus the close form the documented double safeguard.
     *
     * @param conn the pinned connection the whole purge run holds
     * @param classId the advisory-lock class id (fixed constant)
     * @param objId the advisory-lock obj id selecting the swept table
     * @throws SQLException when the unlock statement fails
     */
    private void releaseLock(Connection conn, int classId, int objId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?, ?)")) {
            ps.setInt(1, classId);
            ps.setInt(2, objId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        }
    }
}
