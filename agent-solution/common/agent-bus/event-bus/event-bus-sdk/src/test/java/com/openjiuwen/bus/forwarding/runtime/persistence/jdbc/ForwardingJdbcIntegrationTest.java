/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime.persistence.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.ClaimDueRequest;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingLeaseException;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingOutboxRecord;
import com.openjiuwen.bus.forwarding.spi.ForwardingReceipt;
import com.openjiuwen.bus.forwarding.spi.ForwardingRouteHandle;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

/**
 * Real-SQL integration test for the Stage 12 C3 JDBC adapter (MI12-004).
 *
 * <p>Boots an in-process PostgreSQL (Zonky embedded-postgres — the host's Docker
 * daemon can only reach registries through an authenticated proxy and there is no
 * sudo to fix it; see pom for the full rationale). Runs the agent-bus Flyway
 * migration, and drives {@link JdbcForwardingOutbox} / {@link JdbcForwardingInbox}
 * against real SQL — 兑现 forwarding-persistence §5「真实 adapter 落地后补 real-SQL
 * 集成验证」. Covers the six MI12-004 behaviours (concurrent claim, lease guard,
 * reclaim, renew-or-lose, CHECK fallback, tenant isolation) plus migration/RLS
 * correctness.
 *
 * <p>The adapter runs as the embedded superuser (the table owner, so RLS is
 * bypassed); a separate {@code app_role} connection exercises the §7.3 RLS policy
 * directly. Production deployment points the adapter at such a restricted role so
 * RLS binds.
 */
class ForwardingJdbcIntegrationTest {
    private static EmbeddedPostgres pg;
    private static JdbcForwardingOutbox outbox;
    private static JdbcForwardingInbox inbox;
    private static NamedParameterJdbcTemplate raw;
    private static DataSource dataSource;

    @BeforeAll
    static void migrateAndWire() throws Exception {
        pg = EmbeddedPostgres.builder().start();
        dataSource = pg.getPostgresDatabase();

        Flyway.configure().dataSource(dataSource).load().migrate();

        // app_role: a non-owner role bound by RLS, used to prove the §7.3 policy.
        new NamedParameterJdbcTemplate(dataSource).getJdbcTemplate().execute(
                "CREATE ROLE app_role; "
                + "GRANT USAGE ON SCHEMA public TO app_role; "
                + "GRANT SELECT ON agent_bus_forwarding_outbox, agent_bus_forwarding_inbox TO app_role");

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

    @Test
    void flyway_migration_creates_tables_indexes_and_rls() {
        Boolean rlsOutbox = raw.queryForObject(
                "SELECT relrowsecurity FROM pg_class WHERE relname = 'agent_bus_forwarding_outbox'",
                new MapSqlParameterSource(), Boolean.class);
        Boolean rlsInbox = raw.queryForObject(
                "SELECT relrowsecurity FROM pg_class WHERE relname = 'agent_bus_forwarding_inbox'",
                new MapSqlParameterSource(), Boolean.class);
        assertThat(rlsOutbox).as("RLS enabled on outbox").isTrue();
        assertThat(rlsInbox).as("RLS enabled on inbox").isTrue();

        Integer policyCount = raw.queryForObject(
                "SELECT count(*) FROM pg_policies "
                + "WHERE tablename IN ('agent_bus_forwarding_outbox','agent_bus_forwarding_inbox')",
                new MapSqlParameterSource(), Integer.class);
        assertThat(policyCount).as("one tenant-isolation policy per table").isEqualTo(2);

        Integer idxCount = raw.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname = 'ix_outbox_claim_due'",
                new MapSqlParameterSource(), Integer.class);
        assertThat(idxCount).as("claim-due partial index present").isEqualTo(1);
    }

    @Test
    void enqueue_claim_then_ack_round_trips_status() {
        String t = tenant();
        enqueue(t, "m1");
        assertThat(outbox.statusOf(id("m1"), t)).isEqualTo(ForwardingStatus.Outbox.PENDING);

        long now = System.currentTimeMillis();
        List<ForwardingOutboxRecord> claimed = outbox.claimDue(t, now, 5, "owner-A", now + 60_000);
        assertThat(claimed).hasSize(1);
        ForwardingOutboxRecord rec = claimed.get(0);
        assertThat(rec.status()).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
        assertThat(rec.lease().leaseOwner()).isEqualTo("owner-A");
        assertThat(rec.attemptCount()).isZero();
        assertThat(rec.sourceServiceId()).isEqualTo("src");
        assertThat(rec.targetServiceId()).isEqualTo("tgt");
        assertThat(rec.routeHandle().value()).isEqualTo("route-m1");
        assertThat(rec.routeHandle().tenantScope()).isEqualTo(t);
        assertThat(outbox.statusOf(id("m1"), t)).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);

        assertThat(outbox.markAcked(id("m1"), t, "owner-A")).isEqualTo(ForwardingStatus.Outbox.ACKED);
        assertThat(outbox.statusOf(id("m1"), t)).isEqualTo(ForwardingStatus.Outbox.ACKED);
    }

    @Test
    void enqueue_claim_round_trips_first_class_control_plane() {
        // P-06: the control plane (traceId / idempotencyKey / capability / deadline) + inlinePayload +
        // originalCaller ride FIRST-CLASS outbox columns — they must survive enqueue→claim through the
        // JDBC adapter. Pre-P-06 they rode payloadRef (a persisted column); P-06 moved them off payloadRef,
        // so the JDBC layer must persist them as columns or they are lost at the enqueue boundary (and the
        // relay's control-plane-presence governance then rejects every request).
        String t = tenant();
        ForwardingEnvelope env = new ForwardingEnvelope(
                new ForwardingMessageId("m-ctrl"), AgentBusEventType.CLIENT_INVOCATION_REQUESTED,
                t, "trace-ctrl", "corr-ctrl", "idem-ctrl",
                new ForwardingRouteHandle("route-ctrl", t), "cap-ctrl",
                "src", "tgt", 1_700_000_000_000L,
                ForwardingEnvelope.PayloadPolicy.DATA_BEARING, "ref://body/ctrl", "inline-ctrl", "caller-ctrl");
        assertThat(outbox.enqueue(env, "src", "tgt", System.currentTimeMillis()).accepted()).isTrue();

        long now = System.currentTimeMillis();
        List<ForwardingOutboxRecord> claimed = outbox.claimDue(t, now, 5, "owner-A", now + 60_000);
        assertThat(claimed).hasSize(1);
        ForwardingOutboxRecord rec = claimed.get(0);
        // control plane round-trips via first-class columns
        assertThat(rec.traceId()).isEqualTo("trace-ctrl");
        assertThat(rec.idempotencyKey()).isEqualTo("idem-ctrl");
        assertThat(rec.capability()).isEqualTo("cap-ctrl");
        assertThat(rec.deadlineMillisEpoch()).isEqualTo(1_700_000_000_000L);
        assertThat(rec.correlationId()).isEqualTo("corr-ctrl");
        assertThat(rec.eventType()).isEqualTo(AgentBusEventType.CLIENT_INVOCATION_REQUESTED);
        // data: payloadRef (large body reference) + inlinePayload (small body) + originalCaller (routing)
        assertThat(rec.payloadRef()).isEqualTo("ref://body/ctrl");
        assertThat(rec.inlinePayload()).isEqualTo("inline-ctrl");
        assertThat(rec.originalCaller()).isEqualTo("caller-ctrl");
    }

    @Test
    void concurrent_claim_never_duplicates_a_record() throws Exception {
        String t = tenant();
        for (int i = 0; i < 20; i++) {
            enqueue(t, "c" + i);
        }
        long now = System.currentTimeMillis();
        long until = now + 60_000;

        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch start = new CountDownLatch(2);
        ExecutorService pool = new ThreadPoolExecutor(
                2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        List<Future<List<ForwardingOutboxRecord>>> futures = new ArrayList<>();
        for (String owner : List.of("worker-1", "worker-2")) {
            futures.add(pool.submit(() -> {
                start.countDown();
                ready.await();
                return outbox.claimDue(t, now, 20, owner, until);
            }));
        }
        ready.countDown();
        start.await();
        List<ForwardingOutboxRecord> a = futures.get(0).get(30, TimeUnit.SECONDS);
        List<ForwardingOutboxRecord> b = futures.get(1).get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        List<ForwardingOutboxRecord> all = new ArrayList<>();
        all.addAll(a);
        all.addAll(b);
        assertThat(all).as("every due record claimed exactly once across both workers")
                .hasSize(20);
        HashSet<String> messageIds = new HashSet<>();
        for (ForwardingOutboxRecord r : all) {
            assertThat(messageIds.add(r.messageId().value()))
                    .as("no record claimed by both workers: " + r.messageId().value())
                    .isTrue();
        }
    }

    @Test
    void stale_ack_by_non_owner_is_classified_owner_mismatch() {
        String t = tenant();
        enqueue(t, "s1");
        long now = System.currentTimeMillis();
        outbox.claimDue(t, now, 5, "owner-A", now + 60_000);

        assertThatThrownBy(() -> outbox.markAcked(id("s1"), t, "owner-B"))
                .isInstanceOfSatisfying(ForwardingLeaseException.class, ex -> {
                    assertThat(ex).hasMessageContaining("owner mismatch");
                    assertThat(ex.reason()).isEqualTo(ForwardingLeaseException.Reason.OWNER_MISMATCH);
                });
        // record untouched: still DISPATCHING, still owned by A
        assertThat(outbox.statusOf(id("s1"), t)).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
    }

    @Test
    void ack_of_unknown_record_is_record_not_found() {
        String t = tenant();
        assertThatThrownBy(() -> outbox.markAcked(id("ghost"), t, "owner-A"))
                .isInstanceOfSatisfying(ForwardingLeaseException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(ForwardingLeaseException.Reason.RECORD_NOT_FOUND));
    }

    @Test
    void claim_by_id_targets_only_the_named_record() {
        // Defect A fix: claim(id) claims EXACTLY the named row, never a sibling due record (the
        // untargeted claimDue could grab another role's naked row on the shared outbox).
        String t = tenant();
        enqueue(t, "c1");
        enqueue(t, "c2");                                  // a sibling due record
        long now = System.currentTimeMillis();

        Optional<ForwardingOutboxRecord> claimed = outbox.claim(id("c1"), t, now, "owner-A", now + 60_000);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().messageId().value()).isEqualTo("c1");
        assertThat(claimed.get().status()).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
        assertThat(claimed.get().lease().leaseOwner()).isEqualTo("owner-A");
        // the sibling is untouched (still PENDING) — never claimed by the targeted claim
        assertThat(outbox.statusOf(id("c2"), t)).isEqualTo(ForwardingStatus.Outbox.PENDING);

        // terminal / unknown ids are not claimable → empty
        outbox.markAcked(id("c1"), t, "owner-A");
        assertThat(outbox.claim(id("c1"), t, now, "owner-B", now + 60_000))
                .as("terminal record not claimable").isEmpty();
        assertThat(outbox.claim(id("unknown"), t, now, "owner-B", now + 60_000))
                .as("unknown id empty").isEmpty();
    }

    @Test
    void claim_by_id_reclaims_expired_lease_but_not_a_live_one() {
        // HA: an expired DISPATCHING lease (a prior crashed attempt) is reclaimed by id; a LIVE lease
        // held by another owner is NOT stolen (the due-condition requires lease_until <= now).
        String t = tenant();
        enqueue(t, "r1");
        long past = System.currentTimeMillis() - 10_000;
        outbox.claimDue(t, past, 5, "stalled", past + 1);          // stalled holder, expired lease
        long now = System.currentTimeMillis();
        Optional<ForwardingOutboxRecord> reclaimed = outbox.claim(id("r1"), t, now, "owner-B", now + 60_000);
        assertThat(reclaimed).isPresent();
        assertThat(reclaimed.get().lease().leaseOwner()).isEqualTo("owner-B");
        assertThat(outbox.markAcked(id("r1"), t, "owner-B")).isEqualTo(ForwardingStatus.Outbox.ACKED);

        // a LIVE lease is not stolen: owner-A claims r2, then owner-B's claim(id) returns empty.
        enqueue(t, "r2");
        outbox.claim(id("r2"), t, now, "owner-A", now + 60_000);
        assertThat(outbox.claim(id("r2"), t, now, "owner-B", now + 60_000))
                .as("live lease held by another owner not stolen").isEmpty();
    }

    @Test
    void source_scoped_claim_due_only_claims_the_callers_own_rows() {
        // Defect A fix: the source-scoped claimDue never returns another role's records — the gateway
        // sweeper thus never claims-and-releases a foreign row. Two sources share the table; only the
        // scoped source is claimed.
        String t = tenant();
        outbox.enqueue(envelope(t, "own-1"), "gateway-01", "tgt", System.currentTimeMillis());
        outbox.enqueue(envelope(t, "own-2"), "gateway-01", "tgt", System.currentTimeMillis());
        outbox.enqueue(envelope(t, "foreign-1"), "eventbus-01", "tgt", System.currentTimeMillis());
        long now = System.currentTimeMillis();

        List<ForwardingOutboxRecord> claimed =
                outbox.claimDue(new ClaimDueRequest(t, now, 10, "gateway-01", now + 60_000, "gateway-01"));
        assertThat(claimed).hasSize(2);
        assertThat(claimed).extracting(r -> r.sourceServiceId())
                .containsOnly("gateway-01");
        // the foreign record is untouched (still PENDING)
        assertThat(outbox.statusOf(id("foreign-1"), t)).isEqualTo(ForwardingStatus.Outbox.PENDING);
    }

    @Test
    void expired_lease_is_reclaimed_by_another_owner() {
        String t = tenant();
        enqueue(t, "r1");
        // claim with an already-expired lease (past timestamps) — simulates a
        // stalled holder whose lease_until has passed.
        long past = System.currentTimeMillis() - 10_000;
        List<ForwardingOutboxRecord> first = outbox.claimDue(t, past, 5, "stalled", past + 1);
        assertThat(first).hasSize(1);
        assertThat(first.get(0).lease().leaseOwner()).isEqualTo("stalled");

        // a second owner reclaims it via the stuck-holder path.
        long now = System.currentTimeMillis();
        List<ForwardingOutboxRecord> reclaimed = outbox.claimDue(t, now, 5, "owner-B", now + 60_000);
        assertThat(reclaimed).hasSize(1);
        assertThat(reclaimed.get(0).messageId().value()).isEqualTo("r1");
        assertThat(reclaimed.get(0).lease().leaseOwner()).isEqualTo("owner-B");

        // the stalled holder can no longer ack — the lease is owned by B now.
        assertThatThrownBy(() -> outbox.markAcked(id("r1"), t, "stalled"))
                .isInstanceOf(ForwardingLeaseException.class);
        assertThat(outbox.markAcked(id("r1"), t, "owner-B")).isEqualTo(ForwardingStatus.Outbox.ACKED);
    }

    @Test
    void renew_extends_lease_so_ack_succeeds() {
        String t = tenant();
        enqueue(t, "rn1");
        long past = System.currentTimeMillis() - 10_000;
        outbox.claimDue(t, past, 5, "owner-A", past + 1); // lease already expired

        // renew (A still the recorded owner) pushes lease_until into the future.
        long future = System.currentTimeMillis() + 120_000;
        assertThat(outbox.renewLease(id("rn1"), t, "owner-A", future)).isTrue();
        assertThat(outbox.markAcked(id("rn1"), t, "owner-A")).isEqualTo(ForwardingStatus.Outbox.ACKED);
    }

    @Test
    void ack_fails_with_no_lease_when_lease_has_expired_without_renew() {
        String t = tenant();
        enqueue(t, "rn2");
        long past = System.currentTimeMillis() - 10_000;
        outbox.claimDue(t, past, 5, "owner-A", past + 1); // expired, not renewed

        assertThatThrownBy(() -> outbox.markAcked(id("rn2"), t, "owner-A"))
                .isInstanceOfSatisfying(ForwardingLeaseException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(ForwardingLeaseException.Reason.NO_LEASE));
        assertThat(outbox.statusOf(id("rn2"), t)).isEqualTo(ForwardingStatus.Outbox.DISPATCHING);
    }

    @Test
    void release_lease_expires_it_so_another_owner_can_reclaim() {
        String t = tenant();
        enqueue(t, "rel1");
        long now = System.currentTimeMillis();
        outbox.claimDue(t, now, 5, "owner-A", now + 60_000);
        assertThat(outbox.releaseLease(id("rel1"), t, "owner-A")).isTrue();
        // a second release by the same owner is a no-op (already released).
        assertThat(outbox.releaseLease(id("rel1"), t, "owner-A")).isFalse();

        // B reclaims immediately (lease_until now in the past).
        List<ForwardingOutboxRecord> reclaimed = outbox.claimDue(t, now, 5, "owner-B", now + 60_000);
        assertThat(reclaimed).hasSize(1);
        assertThat(reclaimed.get(0).lease().leaseOwner()).isEqualTo("owner-B");
        // A can no longer ack.
        assertThatThrownBy(() -> outbox.markAcked(id("rel1"), t, "owner-A"))
                .isInstanceOf(ForwardingLeaseException.class);
    }

    @Test
    void check_constraint_rejects_dispatching_without_lease() {
        String t = tenant();
        assertThatThrownBy(() -> raw.getJdbcTemplate().execute(
                "INSERT INTO agent_bus_forwarding_outbox (tenant_id, message_id, "
                + "source_service_id, target_service_id, route_handle, status, "
                + "attempt_count, created_at, updated_at) "
                + "VALUES ('" + t + "','bad1','s','tg','rh','DISPATCHING',0,1,1)"))
                .hasMessageContaining("ck_outbox_lease_status");
    }

    @Test
    void check_constraint_rejects_acked_with_failure_code() {
        String t = tenant();
        assertThatThrownBy(() -> raw.getJdbcTemplate().execute(
                "INSERT INTO agent_bus_forwarding_outbox (tenant_id, message_id, "
                + "source_service_id, target_service_id, route_handle, status, "
                + "attempt_count, created_at, updated_at, last_failure_code) "
                + "VALUES ('" + t + "','bad2','s','tg','rh','ACKED',0,1,1,'delivery_timeout')"))
                .hasMessageContaining("ck_outbox_failure_code");
    }

    @Test
    void cross_tenant_claim_returns_nothing() {
        String a = tenant();
        String b = tenant();
        enqueue(a, "x1");
        long now = System.currentTimeMillis();
        // tenant B claims — must not see tenant A's record.
        List<ForwardingOutboxRecord> claimed = outbox.claimDue(b, now, 5, "owner-B", now + 60_000);
        assertThat(claimed).isEmpty();
        // tenant A's record is still claimable by A.
        assertThat(outbox.claimDue(a, now, 5, "owner-A", now + 60_000)).hasSize(1);
    }

    @Test
    void cross_tenant_statusof_is_record_not_found() {
        String a = tenant();
        String b = tenant();
        enqueue(a, "y1");
        assertThatThrownBy(() -> outbox.statusOf(id("y1"), b))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no outbox entry");
    }

    @Test
    void rls_policy_filters_rows_by_session_tenant_setting() throws Exception {
        String a = tenant();
        String b = tenant();
        enqueue(a, "rl1");
        enqueue(b, "rl2");

        // SET ROLE app_role binds the connection by RLS.
        assertThat(visibleOutboxCount("app.tenant_id", a)).isEqualTo(1);
        assertThat(visibleOutboxCount("app.tenant_id", b)).isEqualTo(1);
        // fail-closed: an unset tenant session sees nothing.
        assertThat(visibleOutboxCountUnset()).isZero();
    }

    @Test
    void inbox_receive_reprocesses_in_flight_and_suppresses_terminal() {
        String t = tenant();
        ForwardingEnvelope env = envelope(t, "i1");
        long now = System.currentTimeMillis();

        // first arrival → RECEIVED
        assertThat(inbox.receive(env, "consumer-1", now)).isEqualTo(ForwardingStatus.Inbox.RECEIVED);

        // re-arrival while still in-flight (RECEIVED, not yet consumed — a crash between receive and
        // markConsumed) → RECEIVED (re-process, at-least-once; row untouched). Pre-fix this returned
        // DUPLICATE_SUPPRESSED, which suppressed the re-drive and could lose an un-produced hop2.
        assertThat(inbox.receive(env, "consumer-1", now)).isEqualTo(ForwardingStatus.Inbox.RECEIVED);

        // consume → CONSUMED (terminal)
        assertThat(inbox.markConsumed(id("i1"), t, "consumer-1"))
                .isEqualTo(ForwardingStatus.Inbox.CONSUMED);

        // re-arrival after consume (terminal) → DUPLICATE_SUPPRESSED (suppress, no re-execution).
        assertThat(inbox.receive(env, "consumer-1", now))
                .isEqualTo(ForwardingStatus.Inbox.DUPLICATE_SUPPRESSED);

        // a distinct consumer dedups independently (its own inbox row).
        assertThat(inbox.receive(env, "consumer-2", now)).isEqualTo(ForwardingStatus.Inbox.RECEIVED);
    }

    @Test
    void inbox_mark_rejected_records_failure_code() {
        String t = tenant();
        inbox.receive(envelope(t, "i2"), "consumer-1", System.currentTimeMillis());
        assertThat(inbox.markRejected(id("i2"), t, "consumer-1", ForwardingFailureCode.TENANT_MISMATCH))
                .isEqualTo(ForwardingStatus.Inbox.REJECTED);
    }

    @Test
    void inbox_check_constraint_rejects_duplicate_without_dup_code() {
        String t = tenant();
        // updated_at is supplied (NOT NULL since V5) so the row reaches the intended
        // ck_inbox_dup_code CHECK instead of failing the column constraint first.
        assertThatThrownBy(() -> raw.getJdbcTemplate().execute(
                "INSERT INTO agent_bus_forwarding_inbox (tenant_id, message_id, "
                + "consumer_service_id, status, received_at, failure_code, updated_at) "
                + "VALUES ('" + t + "','ib','c','DUPLICATE_SUPPRESSED',1,'tenant_mismatch',1)"))
                .hasMessageContaining("ck_inbox_dup_code");
    }

    private long visibleOutboxCount(String settingKey, String settingValue) throws Exception {
        try (Connection c = dataSource.getConnection();
             var st = c.createStatement()) {
            st.execute("SET ROLE app_role");
            st.execute("SET " + settingKey + " = '" + settingValue + "'");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM agent_bus_forwarding_outbox")) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long visibleOutboxCountUnset() throws Exception {
        try (Connection c = dataSource.getConnection();
             var st = c.createStatement()) {
            st.execute("SET ROLE app_role");
            // deliberately do NOT SET app.tenant_id → current_setting(...,true) is NULL
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM agent_bus_forwarding_outbox")) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void enqueue(String tenantId, String messageId) {
        ForwardingReceipt r = outbox.enqueue(envelope(tenantId, messageId), "src", "tgt",
                System.currentTimeMillis());
        assertThat(r.accepted()).isTrue();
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
