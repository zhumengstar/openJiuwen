/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.rdc.model.FrameworkType;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.ReconcileUpsertCommand;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import javax.sql.DataSource;

/**
 * Issue #217 — REMOVED registry entries retention / reaper semantics.
 *
 * <p>V14 adds {@code removed_at} (stamped once by {@code markRemoved} via
 * COALESCE) plus a partial index scoping the retention reaper to REMOVED rows.
 * {@code deleteRemovedOlderThan} physically deletes only rows whose REMOVED
 * state predates the cutoff; rows still inside the retention window, legacy
 * REMOVED rows without a timestamp, and non-REMOVED lifecycle rows must
 * survive.
 *
 * @since 0.1.0 (2026)
 */
class AgentRegistryRemovedRetentionTest {
    private static DataSource dataSource;
    private static JdbcTemplate jdbc;
    private static JdbcAgentRegistryRepository repository;

    @BeforeAll
    static void migrateAndWire() throws Exception {
        dataSource = EmbeddedPostgresTestSupport.sharedDataSource();
        jdbc = new JdbcTemplate(dataSource);
        repository = new JdbcAgentRegistryRepository(dataSource);
    }

    @BeforeEach
    void cleanTable() {
        jdbc.execute("DELETE FROM agent_registry_mvp");
    }

    @Test
    void v14_adds_removed_at_column_and_partial_index() {
        Integer columnCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pg_attribute "
                + "WHERE attrelid = 'agent_registry_mvp'::regclass AND attname = 'removed_at'",
                Integer.class);
        assertThat(columnCount)
                .as("issue #217 V14: removed_at TIMESTAMPTZ column must exist")
                .isEqualTo(1);

        Integer indexCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pg_indexes "
                + "WHERE tablename = 'agent_registry_mvp' "
                + "AND indexname = 'idx_agent_registry_mvp_removed_retention'",
                Integer.class);
        assertThat(indexCount)
                .as("issue #217 V14: partial retention index must exist")
                .isEqualTo(1);

        String predicate = jdbc.queryForObject(
                "SELECT pg_get_expr(i.indpred, i.indrelid) FROM pg_index i "
                + "JOIN pg_class c ON c.oid = i.indrelid "
                + "JOIN pg_class ci ON ci.oid = i.indexrelid "
                + "WHERE c.relname = 'agent_registry_mvp' AND ci.relname = ?",
                String.class, "idx_agent_registry_mvp_removed_retention");
        assertThat(predicate)
                .as("issue #217 V14: index must be partial on REMOVED rows with a timestamp")
                .contains("'REMOVED'")
                .contains("removed_at");
    }

    @Test
    void delete_removed_older_than_removes_only_expired_removed_rows() {
        insertRow("tenant-A", "agent-expired", "REMOVED",
                "CURRENT_TIMESTAMP - INTERVAL '10 days'");
        insertRow("tenant-A", "agent-recent", "REMOVED",
                "CURRENT_TIMESTAMP - INTERVAL '1 day'");
        // Legacy REMOVED row never stamped by the pre-#217 code path.
        insertRow("tenant-A", "agent-no-ts", "REMOVED", "NULL");
        // Non-REMOVED lifecycle row with a stale removed_at (e.g. recycled) must survive.
        insertRow("tenant-A", "agent-active", "ACTIVE",
                "CURRENT_TIMESTAMP - INTERVAL '10 days'");

        int deleted = repository.deleteRemovedOlderThan(Instant.now().minus(Duration.ofDays(7)));

        assertThat(deleted)
                .as("only the REMOVED row older than the cutoff may be reaped")
                .isEqualTo(1);
        List<String> remaining = jdbc.queryForList(
                "SELECT agent_id FROM agent_registry_mvp ORDER BY agent_id", String.class);
        assertThat(remaining)
                .as("not-yet-expired REMOVED, untimestamped REMOVED and non-REMOVED rows must remain")
                .containsExactly("agent-active", "agent-no-ts", "agent-recent");
    }

    @Test
    void repeat_mark_removed_keeps_original_removed_at() {
        insertRow("tenant-A", "agent-rm", "ACTIVE", "NULL");

        repository.markRemoved("tenant-A", "agent-rm", "svc-agent-rm");

        Timestamp first = jdbc.queryForObject(
                "SELECT removed_at FROM agent_registry_mvp "
                + "WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.class, "tenant-A", "agent-rm");
        assertThat(first)
                .as("issue #217: first markRemoved must stamp removed_at")
                .isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT lifecycle_status FROM agent_registry_mvp "
                + "WHERE tenant_id = ? AND agent_id = ?",
                String.class, "tenant-A", "agent-rm")).isEqualTo("REMOVED");

        // Simulate time passing: pull removed_at back, then re-mark. COALESCE
        // must keep the original stamp so the retention window is not reset.
        jdbc.update("UPDATE agent_registry_mvp SET removed_at = ? "
                        + "WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.valueOf("2026-01-01 00:00:00"), "tenant-A", "agent-rm");

        repository.markRemoved("tenant-A", "agent-rm", "svc-agent-rm");

        Timestamp after = jdbc.queryForObject(
                "SELECT removed_at FROM agent_registry_mvp "
                + "WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.class, "tenant-A", "agent-rm");
        assertThat(after)
                .as("issue #217: repeat markRemoved must not overwrite removed_at (COALESCE)")
                .isEqualTo(Timestamp.valueOf("2026-01-01 00:00:00"));
    }

    @Test
    void resurrected_instance_resets_removed_at_before_next_removal() {
        insertRow("tenant-A", "agent-cyc", "ACTIVE", "NULL");

        repository.markRemoved("tenant-A", "agent-cyc", "svc-agent-cyc");
        jdbc.update("UPDATE agent_registry_mvp SET removed_at = ? "
                        + "WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.valueOf("2026-01-01 00:00:00"), "tenant-A", "agent-cyc");

        // Instance comes back online: the reconcile upsert restores ACTIVE
        // and must clear removed_at so the retention window restarts
        // (PR #494 review P1) — otherwise the next markRemoved would reuse
        // the old stamp and the row could be reaped immediately.
        repository.reconcileUpsert(upsertCommand("tenant-A", "agent-cyc"));

        Timestamp cleared = jdbc.queryForObject(
                "SELECT removed_at FROM agent_registry_mvp WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.class, "tenant-A", "agent-cyc");
        assertThat(cleared)
                .as("revival must clear removed_at")
                .isNull();

        // Second removal gets a fresh stamp — not the pre-revival one.
        repository.markRemoved("tenant-A", "agent-cyc", "svc-agent-cyc");
        Timestamp second = jdbc.queryForObject(
                "SELECT removed_at FROM agent_registry_mvp WHERE tenant_id = ? AND agent_id = ?",
                Timestamp.class, "tenant-A", "agent-cyc");
        assertThat(second)
                .as("re-removal must stamp a fresh removed_at")
                .isNotNull()
                .isNotEqualTo(Timestamp.valueOf("2026-01-01 00:00:00"));
    }

    private static ReconcileUpsertCommand upsertCommand(String tenantId, String agentId) {
        return new ReconcileUpsertCommand(
                tenantId, agentId, "svc-" + agentId, "svc-" + agentId, "billing-svc",
                "static-config", 7L, "name", FrameworkType.JIUWEN, "rk", "1.0", "1.0",
                "http://x", 100, 100, "cn-east-1", "{}", "digest-cyc", "{}",
                "ACTIVE", "HEALTHY", "FRESH", "ONLINE");
    }

    private void insertRow(String tenantId, String agentId, String lifecycle, String removedAtSql) {
        String status = "REMOVED".equals(lifecycle) ? "OFFLINE" : "ONLINE";
        String effectiveHealth = "REMOVED".equals(lifecycle) ? "UNHEALTHY" : "HEALTHY";
        jdbc.update("INSERT INTO agent_registry_mvp ("
                + "tenant_id, agent_id, service_id, instance_id, source_id, source_revision, "
                + "agent_name, framework_type, "
                + "route_key, contract_version, capability_version, "
                + "endpoint_url, weight, status, lifecycle_status, effective_health, "
                + "freshness, lease_expires_at, last_validated_at, removed_at) "
                + "VALUES (?, ?, ?, ?, 'legacy-push', 0, 'name', 'JIUWEN', "
                + "'rk', '1.0', '1.0', 'http://x', 100, ?, ?, ?, 'FRESH', "
                + "CURRENT_TIMESTAMP + INTERVAL '1 hour', CURRENT_TIMESTAMP, " + removedAtSql + ")",
                tenantId, agentId, "svc-" + agentId, "svc-" + agentId,
                status, lifecycle, effectiveHealth);
    }
}
