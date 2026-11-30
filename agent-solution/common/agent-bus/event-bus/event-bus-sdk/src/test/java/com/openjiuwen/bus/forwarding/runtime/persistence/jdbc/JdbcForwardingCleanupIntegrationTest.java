/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.persistence.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.runtime.EpochClock;
import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingOutboxRecord;
import com.openjiuwen.bus.forwarding.spi.ForwardingRouteHandle;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

/**
 * Real-SQL integration test for the v830 terminal-row TTL cleanup
 * ({@link JdbcForwardingCleanup} + the V5 migration), on the same Zonky
 * embedded-postgres harness as {@code ForwardingJdbcIntegrationTest}: Flyway applies
 * V1–V5, the delivery adapters seed rows through their real write paths, and the
 * cleanup runs against real SQL.
 *
 * <p>Row ageing is simulated by back-dating {@code updated_at} with raw SQL after the
 * adapters perform the transitions (the adapters stamp "now"; retention is measured
 * from the stamp).
 *
 * <p><b>The load-bearing regression test</b> is
 * {@link #lock_released_between_runs_on_pooled_datasource()}: the advisory lock must
 * be released on the SAME physical connection it was taken on, so a second run over a
 * POOLED datasource (Hikari) must not see {@code NO_LOCK}. The v1 design sketched a
 * per-statement template, which would strand the session lock on a pooled connection
 * and stall every cleaner on the database forever.
 */
class JdbcForwardingCleanupIntegrationTest {
    /** The advisory-lock key {@link JdbcForwardingCleanup} uses for the outbox sweep (int4 pair). */
    private static final int LOCK_CLASSID = 20260825;

    private static final int LOCK_OUTBOX_OBJID = 1;

    private static final long NOW = System.currentTimeMillis();

    /** Ten days old — past the 7d ordinary retention, inside the 30d DLQ retention. */
    private static final long TEN_DAYS_OLD = NOW - Duration.ofDays(10).toMillis();

    /** Forty days old — past even the 30d DLQ retention. */
    private static final long FORTY_DAYS_OLD = NOW - Duration.ofDays(40).toMillis();

    /** One hour old — inside every retention window. */
    private static final long ONE_HOUR_OLD = NOW - Duration.ofHours(1).toMillis();

    private static EmbeddedPostgres pg;
    private static DataSource dataSource;
    private static JdbcForwardingOutbox outbox;
    private static JdbcForwardingInbox inbox;
    private static NamedParameterJdbcTemplate raw;

    @BeforeAll
    static void migrateAndWire() throws Exception {
        pg = EmbeddedPostgres.builder().start();
        dataSource = pg.getPostgresDatabase();
        Flyway.configure().dataSource(dataSource).load().migrate();
        outbox = new JdbcForwardingOutbox(dataSource);
        inbox = new JdbcForwardingInbox(dataSource);
        raw = new NamedParameterJdbcTemplate(dataSource);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pg != null) {
            pg.close();
        }
    }

    /**
     * The cleanup sweep is cross-tenant by design (owner maintenance semantics), and the
     * tests share one embedded database — wipe both tables so each test's exact-count
     * assertions see only its own seeded rows regardless of test order.
     */
    @BeforeEach
    void wipeTables() {
        raw.getJdbcTemplate().execute("DELETE FROM agent_bus_forwarding_outbox");
        raw.getJdbcTemplate().execute("DELETE FROM agent_bus_forwarding_inbox");
    }

    @Test
    void v5_migration_adds_inbox_updated_at_and_cleanup_indexes() {
        String nullable = raw.queryForObject(
                "SELECT is_nullable FROM information_schema.columns"
                        + " WHERE table_name = 'agent_bus_forwarding_inbox' AND column_name = 'updated_at'",
                new MapSqlParameterSource(), String.class);
        assertThat(nullable).as("inbox updated_at is NOT NULL after V5").isEqualTo("NO");

        Integer idxCount = raw.queryForObject(
                "SELECT count(*) FROM pg_indexes"
                        + " WHERE indexname IN ('ix_outbox_terminal_cleanup','ix_inbox_terminal_cleanup')",
                new MapSqlParameterSource(), Integer.class);
        assertThat(idxCount).as("both cleanup partial indexes present").isEqualTo(2);
    }

    @Test
    void outbox_purge_deletes_only_old_terminal_rows() {
        String t = tenant();
        seedAcked(t, "ack-old", TEN_DAYS_OLD);          // deleted: ordinary terminal, past 7d
        seedAcked(t, "ack-recent", ONE_HOUR_OLD);       // kept: inside 7d
        seedExpired(t, "exp-old", TEN_DAYS_OLD);        // deleted: ordinary terminal, past 7d
        seedDlq(t, "dlq-old", TEN_DAYS_OLD);            // kept: DLQ window is 30d
        seedDlq(t, "dlq-ancient", FORTY_DAYS_OLD);      // deleted: past 30d
        seedPending(t, "pending");                      // kept: in-flight
        seedDispatching(t, "dispatching");              // kept: in-flight under live lease
        seedRetryScheduled(t, "retry");                 // kept: in-flight

        PurgeResult result = cleanup().purgeOutboxTerminal(policy(7, 30));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.deletedRows()).isEqualTo(3);
        assertOutboxDeleted(t, "ack-old", "exp-old", "dlq-ancient");
        assertOutboxKept(t, "ack-recent", ForwardingStatus.Outbox.ACKED);
        assertOutboxKept(t, "dlq-old", ForwardingStatus.Outbox.DLQ);
        assertOutboxKept(t, "pending", ForwardingStatus.Outbox.PENDING);
        assertOutboxKept(t, "dispatching", ForwardingStatus.Outbox.DISPATCHING);
        assertOutboxKept(t, "retry", ForwardingStatus.Outbox.RETRY_SCHEDULED);
    }

    @Test
    void inbox_purge_deletes_only_old_terminal_rows() {
        String t = tenant();
        seedConsumed(t, "con-old", TEN_DAYS_OLD);       // deleted: ordinary terminal, past 7d
        seedConsumed(t, "con-recent", ONE_HOUR_OLD);    // kept: inside 7d
        seedRejected(t, "rej-old", TEN_DAYS_OLD);       // kept: REJECTED window is 30d
        seedRejected(t, "rej-ancient", FORTY_DAYS_OLD); // deleted: past 30d
        seedReceived(t, "recv");                        // kept: in-flight
        seedDuplicateSuppressedRaw(t, "dup-old", TEN_DAYS_OLD); // deleted: raw-SQL row (adapter never writes it)

        PurgeResult result = cleanup().purgeInboxTerminal(policy(7, 30));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.deletedRows()).isEqualTo(3);
        assertInboxDeleted(t, "con-old", "rej-ancient", "dup-old");
        assertInboxKept(t, "con-recent", ForwardingStatus.Inbox.CONSUMED);
        assertInboxKept(t, "rej-old", ForwardingStatus.Inbox.REJECTED);
        assertInboxKept(t, "recv", ForwardingStatus.Inbox.RECEIVED);
    }

    @Test
    void second_run_is_idempotent() {
        String t = tenant();
        seedAcked(t, "ack-old", TEN_DAYS_OLD);

        PurgeResult first = cleanup().purgeOutboxTerminal(policy(7, 30));
        assertThat(first.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(first.deletedRows()).isEqualTo(1);

        PurgeResult second = cleanup().purgeOutboxTerminal(policy(7, 30));
        assertThat(second.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(second.deletedRows()).isZero();
    }

    @Test
    void row_budget_stops_between_batches() {
        String t = tenant();
        seedAckedRawBatch(t, 10, TEN_DAYS_OLD);

        // batch 5: check(0<4) passes → batch deletes 5 → check(5>=4) stops. The budget is
        // soft between batches (an overshoot of < batchSize is the documented behaviour).
        PurgeResult result = cleanup().purgeOutboxTerminal(policy(7, 30, new Budget(5, 4, 60_000, true)));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.BUDGET_ROWS);
        assertThat(result.deletedRows()).isEqualTo(5);
        assertThat(countOutbox(t)).isEqualTo(5);
    }

    @Test
    void time_budget_stops_between_batches() {
        String t = tenant();
        seedAckedRawBatch(t, 600, TEN_DAYS_OLD);

        PurgeResult result = cleanup().purgeOutboxTerminal(policy(7, 30, new Budget(50, 10_000, 1, true)));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.BUDGET_TIME);
        assertThat(result.deletedRows()).isPositive();
        assertThat(result.deletedRows()).isLessThan(600);
    }

    @Test
    void batch_loop_drains_bucket_to_zero() {
        String t = tenant();
        seedAckedRawBatch(t, 7, TEN_DAYS_OLD);

        PurgeResult result = cleanup().purgeOutboxTerminal(policy(7, 30, new Budget(3, 1000, 60_000, true)));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.deletedRows()).isEqualTo(7);
        assertThat(countOutbox(t)).isZero();
    }

    @Test
    void purge_without_advisory_lock_still_runs() {
        String t = tenant();
        seedAcked(t, "ack-old", TEN_DAYS_OLD);

        PurgeResult result = cleanup().purgeOutboxTerminal(policy(7, 30, new Budget(100, 1000, 60_000, false)));

        assertThat(result.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.deletedRows()).isEqualTo(1);
    }

    /**
     * THE v1-defect regression: the session-level advisory lock must be released on the
     * same physical connection it was taken on. Over a POOLED datasource (Hikari — the
     * production shape), a per-statement template would take the lock on one pooled
     * connection and "release" it on another (a no-op), stranding the lock in the pool —
     * every later run, from any process sharing the database, would then see NO_LOCK
     * forever. Two consecutive runs over the pool must both complete.
     */
    @Test
    void lock_released_between_runs_on_pooled_datasource() {
        HikariConfig config = new HikariConfig();
        config.setDataSource(dataSource);
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(2);
        try (HikariDataSource pool = new HikariDataSource(config)) {
            String t = tenant();
            seedAcked(t, "ack-old", TEN_DAYS_OLD);
            JdbcForwardingCleanup pooled = new JdbcForwardingCleanup(pool, EpochClock.SYSTEM);

            PurgeResult first = pooled.purgeOutboxTerminal(policy(7, 30));
            assertThat(first.stoppedReason()).isEqualTo(StopReason.COMPLETED);
            assertThat(first.deletedRows()).isEqualTo(1);

            PurgeResult second = pooled.purgeOutboxTerminal(policy(7, 30));
            assertThat(second.stoppedReason())
                    .as("lock must be released after the first run — not stranded in the pool")
                    .isEqualTo(StopReason.COMPLETED);
            assertThat(second.deletedRows()).isZero();
        }
    }

    /**
     * §9.3 multi-replica semantics, deterministic form: a second cleaner instance (the
     * gateway process on a shared database) skips with {@code NO_LOCK} while another
     * session holds the lock, and proceeds once it is released.
     *
     * @throws Exception when the manual advisory-lock session or the purge fails
     */
    @Test
    void second_cleaner_skips_while_lock_held_elsewhere() throws Exception {
        String t = tenant();
        seedAcked(t, "ack-old", TEN_DAYS_OLD);
        JdbcForwardingCleanup secondCleaner = new JdbcForwardingCleanup(dataSource, EpochClock.SYSTEM);

        try (Connection conn = dataSource.getConnection()) {
            assertThat(takeAdvisoryLock(conn)).isTrue();
            PurgeResult skipped = secondCleaner.purgeOutboxTerminal(policy(7, 30));
            assertThat(skipped.stoppedReason()).isEqualTo(StopReason.NO_LOCK);
            assertThat(skipped.deletedRows()).isZero();
            assertThat(releaseAdvisoryLock(conn)).isTrue();
        }

        PurgeResult allowed = secondCleaner.purgeOutboxTerminal(policy(7, 30));
        assertThat(allowed.stoppedReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(allowed.deletedRows()).isEqualTo(1);
    }

    @Test
    void cleanup_does_not_disturb_concurrent_claim() throws Exception {
        String t = tenant();
        seedPending(t, "claimable");
        seedAckedRawBatch(t, 200, TEN_DAYS_OLD);

        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            Future<PurgeResult> purgeFuture = executor.submit(() -> {
                bothStarted.countDown();
                release.await();
                return cleanup().purgeOutboxTerminal(policy(7, 30, new Budget(50, 10_000, 60_000, true)));
            });
            Future<List<ForwardingOutboxRecord>> claimFuture = executor.submit(() -> {
                bothStarted.countDown();
                release.await();
                return outbox.claimDue(t, NOW, 10, "claimer", NOW + 60_000);
            });
            bothStarted.await();
            release.countDown();

            PurgeResult purged = purgeFuture.get(30, TimeUnit.SECONDS);
            List<ForwardingOutboxRecord> claimed = claimFuture.get(30, TimeUnit.SECONDS);

            assertThat(purged.deletedRows()).isEqualTo(200);
            assertThat(claimed).hasSize(1);
            assertThat(claimed.get(0).status()).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
            assertThat(outbox.statusOf(id("claimable"), t)).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
        } finally {
            executor.shutdownNow();
        }
    }

    // ===== seeding helpers (adapters first, raw back-dating for age) =====

    private static JdbcForwardingCleanup cleanup() {
        return new JdbcForwardingCleanup(dataSource, EpochClock.SYSTEM);
    }

    private static void seedAcked(String tenantId, String messageId, long updatedAt) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
        outbox.claim(id(messageId), tenantId, NOW, "owner", NOW + 60_000);
        outbox.markAcked(id(messageId), tenantId, "owner");
        backdateOutbox(tenantId, messageId, updatedAt);
    }

    private static void seedExpired(String tenantId, String messageId, long updatedAt) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
        outbox.claim(id(messageId), tenantId, NOW, "owner", NOW + 60_000);
        outbox.markExpired(id(messageId), tenantId, "owner");
        backdateOutbox(tenantId, messageId, updatedAt);
    }

    private static void seedDlq(String tenantId, String messageId, long updatedAt) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
        outbox.claim(id(messageId), tenantId, NOW, "owner", NOW + 60_000);
        outbox.moveToDlq(id(messageId), tenantId, "owner", ForwardingFailureCode.TENANT_MISMATCH);
        backdateOutbox(tenantId, messageId, updatedAt);
    }

    private static void seedRetryScheduled(String tenantId, String messageId) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
        outbox.claim(id(messageId), tenantId, NOW, "owner", NOW + 60_000);
        outbox.scheduleRetry(id(messageId), tenantId, "owner",
                ForwardingFailureCode.DELIVERY_TIMEOUT, NOW + 3_600_000);
    }

    private static void seedPending(String tenantId, String messageId) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
    }

    private static void seedDispatching(String tenantId, String messageId) {
        outbox.enqueue(envelope(tenantId, messageId), "src", "tgt", NOW);
        outbox.claim(id(messageId), tenantId, NOW, "owner", NOW + 60_000);
    }

    /**
     * Raw batch seeding for volume tests (driving hundreds of adapter transitions is slow).
     *
     * @param tenantId the tenant scope of the seeded rows
     * @param count the number of ACKED rows to seed
     * @param updatedAt the back-dated updated_at stamp (epoch millis)
     */
    private static void seedAckedRawBatch(String tenantId, int count, long updatedAt) {
        SqlParameterSource[] batch = new SqlParameterSource[count];
        for (int i = 0; i < count; i++) {
            batch[i] = new MapSqlParameterSource()
                    .addValue("t", tenantId)
                    .addValue("m", "ack-" + i)
                    .addValue("ts", updatedAt);
        }
        raw.batchUpdate("INSERT INTO agent_bus_forwarding_outbox ("
                + "tenant_id, message_id, source_service_id, target_service_id, route_handle, "
                + "status, attempt_count, next_attempt_at, created_at, updated_at, "
                + "last_failure_code, lease_owner, lease_until) "
                + "VALUES (:t, :m, 'src', 'tgt', 'route', 'ACKED', 0, NULL, :ts, :ts, NULL, NULL, NULL)",
                batch);
    }

    private static void seedConsumed(String tenantId, String messageId, long updatedAt) {
        inbox.receive(envelope(tenantId, messageId), "consumer-1", NOW);
        inbox.markConsumed(id(messageId), tenantId, "consumer-1");
        backdateInbox(tenantId, messageId, updatedAt);
    }

    private static void seedRejected(String tenantId, String messageId, long updatedAt) {
        inbox.receive(envelope(tenantId, messageId), "consumer-1", NOW);
        inbox.markRejected(id(messageId), tenantId, "consumer-1",
                ForwardingFailureCode.TENANT_MISMATCH);
        backdateInbox(tenantId, messageId, updatedAt);
    }

    private static void seedReceived(String tenantId, String messageId) {
        inbox.receive(envelope(tenantId, messageId), "consumer-1", NOW);
    }

    /**
     * The adapter never persists DUPLICATE_SUPPRESSED rows (receive's conflict branch
     * leaves the stored row untouched), so this status is seeded with raw SQL.
     *
     * @param tenantId the tenant scope of the seeded row
     * @param messageId the message id of the seeded row
     * @param updatedAt the back-dated updated_at stamp (epoch millis)
     */
    private static void seedDuplicateSuppressedRaw(String tenantId, String messageId, long updatedAt) {
        Map<String, Object> params = new HashMap<>();
        params.put("t", tenantId);
        params.put("m", messageId);
        params.put("ts", updatedAt);
        raw.update("INSERT INTO agent_bus_forwarding_inbox ("
                + "tenant_id, message_id, consumer_service_id, status, "
                + "received_at, consumed_at, failure_code, updated_at) "
                + "VALUES (:t, :m, 'consumer-1', 'DUPLICATE_SUPPRESSED', :ts, NULL, 'duplicate_suppressed', :ts)",
                params);
    }

    private static void backdateOutbox(String tenantId, String messageId, long updatedAt) {
        Map<String, Object> params = new HashMap<>();
        params.put("t", tenantId);
        params.put("m", messageId);
        params.put("ts", updatedAt);
        raw.update("UPDATE agent_bus_forwarding_outbox SET updated_at = :ts"
                + " WHERE tenant_id = :t AND message_id = :m", params);
    }

    private static void backdateInbox(String tenantId, String messageId, long updatedAt) {
        Map<String, Object> params = new HashMap<>();
        params.put("t", tenantId);
        params.put("m", messageId);
        params.put("ts", updatedAt);
        raw.update("UPDATE agent_bus_forwarding_inbox SET updated_at = :ts"
                + " WHERE tenant_id = :t AND message_id = :m", params);
    }

    // ===== assertion helpers =====

    private static void assertOutboxDeleted(String tenantId, String... messageIds) {
        for (String messageId : messageIds) {
            assertThatThrownBy(() -> outbox.statusOf(id(messageId), tenantId))
                    .as("outbox row %s should be purged", messageId)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static void assertOutboxKept(String tenantId, String messageId,
                                         ForwardingStatus.Outbox expected) {
        assertThat(outbox.statusOf(id(messageId), tenantId))
                .as("outbox row %s should survive with status %s", messageId, expected)
                .isEqualTo(expected);
    }

    private static void assertInboxDeleted(String tenantId, String... messageIds) {
        for (String messageId : messageIds) {
            assertThatThrownBy(() -> inbox.statusOf(id(messageId), tenantId, "consumer-1"))
                    .as("inbox row %s should be purged", messageId)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static void assertInboxKept(String tenantId, String messageId,
                                        ForwardingStatus.Inbox expected) {
        assertThat(inbox.statusOf(id(messageId), tenantId, "consumer-1"))
                .as("inbox row %s should survive with status %s", messageId, expected)
                .isEqualTo(expected);
    }

    private static long countOutbox(String tenantId) {
        Long count = raw.queryForObject("SELECT count(*) FROM agent_bus_forwarding_outbox"
                        + " WHERE tenant_id = :t",
                new MapSqlParameterSource("t", tenantId), Long.class);
        return count == null ? 0 : count;
    }

    // ===== misc helpers =====

    private static boolean takeAdvisoryLock(Connection conn) throws Exception {
        return advisoryLockCall(conn, "SELECT pg_try_advisory_lock(?, ?)");
    }

    private static boolean releaseAdvisoryLock(Connection conn) throws Exception {
        return advisoryLockCall(conn, "SELECT pg_advisory_unlock(?, ?)");
    }

    private static boolean advisoryLockCall(Connection conn, String sql) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, LOCK_CLASSID);
            ps.setInt(2, LOCK_OUTBOX_OBJID);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    /**
     * Build a cleanup policy from a retention pair on the default budget
     * (batch 100 / rows 1000 / 60s / advisory lock on).
     *
     * @param retentionDays the ordinary terminal retention, in days
     * @param dlqRetentionDays the DLQ / REJECTED retention, in days
     * @return the cleanup policy
     */
    private static CleanupPolicy policy(long retentionDays, long dlqRetentionDays) {
        return policy(retentionDays, dlqRetentionDays, new Budget(100, 1000, 60_000, true));
    }

    /**
     * Build a cleanup policy from a retention pair and an explicit budget.
     *
     * @param retentionDays the ordinary terminal retention, in days
     * @param dlqRetentionDays the DLQ / REJECTED retention, in days
     * @param budget the batching budget and advisory-lock toggle
     * @return the cleanup policy
     */
    private static CleanupPolicy policy(long retentionDays, long dlqRetentionDays, Budget budget) {
        return new CleanupPolicy(Duration.ofDays(retentionDays), Duration.ofDays(dlqRetentionDays),
                budget.batchSize(), budget.maxRowsPerRun(), budget.maxRunMs(),
                budget.advisoryLockEnabled());
    }

    /**
     * Batch budget and advisory-lock toggle bundled so the {@code policy(...)} helper
     * stays under the parameter limit.
     */
    private record Budget(int batchSize, int maxRowsPerRun, long maxRunMs,
            boolean advisoryLockEnabled) {
    }

    private static ForwardingEnvelope envelope(String tenantId, String messageId) {
        return new ForwardingEnvelope(
                new ForwardingMessageId(messageId), AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                tenantId, "trace-" + messageId,
                "corr-" + messageId, "idem-" + messageId,
                new ForwardingRouteHandle("route-" + messageId, tenantId), "cap",
                "src-" + messageId, "tgt-" + messageId, Long.MAX_VALUE,
                ForwardingEnvelope.PayloadPolicy.CONTROL_ONLY, null);
    }

    private static ForwardingMessageId id(String value) {
        return new ForwardingMessageId(value);
    }

    private static String tenant() {
        return "t-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
