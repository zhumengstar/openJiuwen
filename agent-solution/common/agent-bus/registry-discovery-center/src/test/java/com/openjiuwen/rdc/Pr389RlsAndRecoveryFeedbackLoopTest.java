/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.rdc.model.AgentRegistryEntry;
import com.openjiuwen.rdc.model.InstanceIdCodec;
import com.openjiuwen.rdc.model.ServiceIdCodec;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;
import com.openjiuwen.rdc.repository.EmbeddedPostgresTestSupport;
import com.openjiuwen.rdc.repository.JdbcAgentRegistryRepository;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.AbstractDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * Feedback-loop tests for PR #389 review issues #3 and #4 — both are
 * "tests pass under owner connection but break under restricted role" bugs.
 *
 * <h3>#3 — {@code scanDueForProbe} RLS trap (fixed by issue #214)</h3>
 * The scan SQL has no {@code withTenant} wrap, so under a restricted
 * ({@code app_role_rls}) connection the RLS policy
 * {@code USING (tenant_id = current_setting('app.tenant_id', true))}
 * evaluates to {@code tenant_id = NULL} → never true → scan returns empty.
 * Productionized on a restricted role, the scheduler silently stops probing.
 * The owner-role IT ({@link AgentRegistryEndToEndIntegrationTest}) never
 * catches this because the owner bypasses RLS.
 *
 * <p>Since issue #214 the tables are {@code FORCE ROW LEVEL SECURITY} and
 * cross-tenant maintenance runs under the explicit {@code app.rdc_maintenance}
 * scope (the only escape hatch, reachable exclusively from the scheduler /
 * reconciliation maintenance paths). The scan therefore works for restricted
 * roles, while plain per-tenant SQL still fails closed without
 * {@code app.tenant_id}.</p>
 *
 * <h3>#4 — DEGRADED is an unrecoverable terminal state</h3>
 * {@code scanDueForProbe} only picks {@code status = 'ONLINE'} rows. Once an
 * agent is downgraded to DEGRADED on a probe failure, it is never re-probed
 * — even if it recovers, it stays DEGRADED until the 15-second visibility
 * window evicts it or a fresh {@code upsert} re-registers it. Flappy
 * networks make this pathological.
 *
 * <p>These tests fail RED against the unfixed code and turn GREEN once:
 * <ul>
 *   <li>#3a — under a restricted role the scan runs in maintenance scope
 *       ({@code app.rdc_maintenance}) and sees stale rows — the scheduler no
 *       longer requires an owner-role connection (issue #214).</li>
 *   <li>#3b — plain per-tenant SQL on the restricted role still fails closed
 *       without {@code app.tenant_id}: RLS remains the tenant backstop for
 *       user-driven paths.</li>
 *   <li>#4 — a DEGRADED row whose heartbeat is stale IS picked up by
 *       {@code scanDueForProbe} (the fix: {@code status IN ('ONLINE',
 *       'DEGRADED')}), and a successful probe restores it to ONLINE.</li>
 * </ul>
 *
 * <p>Authority: PR #389 review issues #3 / #4 + issue #214 (FORCE RLS +
 * maintenance scope). ADR-0160 decision 4 / 6 + HD3-004 lease/TTL.
 *
 * @since 0.1.0 (2026)
 */
class Pr389RlsAndRecoveryFeedbackLoopTest {
    private static DataSource superuser;
    private static DataSource appRoleSource;
    private static JdbcAgentRegistryRepository appRoleRepo;
    private static JdbcAgentRegistryRepository ownerRepo;

    private static final String SAMPLE_ENDPOINT = "https://agent.example/agent";
    private static final String SERVICE_ID = ServiceIdCodec.derive(SAMPLE_ENDPOINT);
    private static final String INSTANCE_ID = InstanceIdCodec.derive(SAMPLE_ENDPOINT);
    private static final ObjectMapper TEST_MAPPER = new ObjectMapper();

    @BeforeAll
    static void bootPostgresAndRestrictedRole() throws Exception {
        superuser = EmbeddedPostgresTestSupport.sharedDataSource();

        // app_role: restricted, RLS-bound. Idempotent for shared embedded PG.
        new org.springframework.jdbc.core.JdbcTemplate(superuser).execute(
                "DO $$ BEGIN "
                + "IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_role') THEN "
                + "CREATE ROLE app_role; END IF; END $$; "
                + "GRANT USAGE ON SCHEMA public TO app_role; "
                + "GRANT SELECT, INSERT, UPDATE, DELETE ON agent_registry_mvp TO app_role; "
                + "GRANT SELECT, INSERT, UPDATE, DELETE ON agent_card_registration TO app_role; "
                + "GRANT SELECT, INSERT, UPDATE, DELETE ON agent_card_source_ref TO app_role");

        appRoleSource = new SetRoleDataSource(superuser, "app_role");
        appRoleRepo = new JdbcAgentRegistryRepository(appRoleSource);
        ownerRepo = new JdbcAgentRegistryRepository(superuser);
    }

    @BeforeEach
    void cleanTable() {
        new org.springframework.jdbc.core.JdbcTemplate(superuser).execute(
                "DELETE FROM agent_card_source_ref; "
                + "DELETE FROM agent_card_registration; "
                + "DELETE FROM agent_registry_mvp");
    }

    // ---- #3: scanDueForProbe RLS trap -------------------------------------

    /**
     * Owner-role scan sees the row. This is the baseline — it's what the
     * existing IT (which uses owner throughout) implicitly relies on.
     *
     * @since 0.1.0
     */
    @Test
    void owner_role_scan_sees_stale_online_row() {
        upsertCard(ownerRepo, sampleCard("tenant-rls-X", "agent-X"));
        backdateHeartbeat("tenant-rls-X", "agent-X", "10 seconds");

        List<AgentRegistryRepository.ProbeTarget> targets =
                ownerRepo.scanDueForProbe(System.currentTimeMillis(), 100);

        assertThat(targets).hasSize(1);
        assertThat(targets.get(0).tenantId()).isEqualTo("tenant-rls-X");
    }

    /**
     * <b>Issue #214 fix.</b> Under {@code app_role} with no {@code app.tenant_id}
     * set, the maintenance-scoped scan sets {@code app.rdc_maintenance} in its
     * transaction, which the {@code *_maintenance} RLS policy accepts — so the
     * restricted-role scheduler now sees stale rows without an owner-role
     * connection. The maintenance scope is the single, internal-only escape
     * hatch from per-tenant RLS; user-driven paths never set it.
     *
     * @since 0.1.0
     */
    @Test
    void app_role_scan_under_maintenance_scope_returns_rows() {
        upsertCard(ownerRepo, sampleCard("tenant-rls-Y", "agent-Y"));
        backdateHeartbeat("tenant-rls-Y", "agent-Y", "10 seconds");

        List<AgentRegistryRepository.ProbeTarget> targets =
                appRoleRepo.scanDueForProbe(System.currentTimeMillis(), 100);

        assertThat(targets)
                .as("issue #214: scanDueForProbe runs in maintenance scope, so the "
                    + "restricted-role scheduler probes stale rows without an owner-role "
                    + "connection")
                .hasSize(1);
        assertThat(targets.get(0).tenantId()).isEqualTo("tenant-rls-Y");
    }

    /**
     * RLS still fails closed for plain per-tenant SQL on the restricted role:
     * without {@code app.tenant_id} (and without the maintenance scope) a
     * query sees nothing — the tenant backstop for user-driven paths
     * (issue #214 FORCE ROW LEVEL SECURITY).
     *
     * @since 0.1.0
     * @throws Exception Exception
     */
    @Test
    void app_role_plain_query_without_tenant_context_fail_closed() throws Exception {
        upsertCard(ownerRepo, sampleCard("tenant-rls-Z", "agent-Z"));

        try (Connection c = appRoleSource.getConnection();
             Statement st = c.createStatement()) {
            var rs = st.executeQuery("SELECT count(*) FROM agent_registry_mvp");
            rs.next();
            assertThat(rs.getInt(1))
                    .as("issue #214: plain SQL on the restricted role without "
                        + "app.tenant_id is RLS-filtered to zero rows (fail-closed)")
                    .isZero();
        }

        // With app.tenant_id set on the same connection, the row IS visible —
        // proves the tenant policy itself works when the context is bound.
        try (Connection c = appRoleSource.getConnection();
             Statement st = c.createStatement()) {
            st.execute("SET app.tenant_id = 'tenant-rls-Z'");
            var rs = st.executeQuery("SELECT count(*) FROM agent_registry_mvp");
            rs.next();
            assertThat(rs.getInt(1))
                    .as("app_role + SET app.tenant_id=Z on the same connection sees the row")
                    .isEqualTo(1);
        }
    }

    // ---- PR #494 review P2: maintenance scope must not leak --------------

    /**
     * PR #494 review P2 regression: {@code withMaintenanceScope} must not
     * leak {@code app.rdc_maintenance} into an outer transaction. The scope
     * runs in REQUIRES_NEW, so the flag is confined to the inner transaction:
     * a plain query in the SAME outer transaction afterwards is still
     * fail-closed (no {@code app.tenant_id}, no {@code app.rdc_maintenance} →
     * RLS hides every row). Before the fix (PROPAGATION_REQUIRED) the flag
     * stayed set for the remainder of the outer transaction and the
     * {@code *_maintenance} policy let the query through — silently widening
     * RLS to all tenants.
     *
     * @since 0.1.0
     */
    @Test
    void maintenance_scope_does_not_leak_into_outer_transaction() {
        upsertCard(ownerRepo, sampleCard("tenant-P", "agent-P"));
        upsertCard(ownerRepo, sampleCard("tenant-Q", "agent-Q"));

        org.springframework.transaction.support.TransactionTemplate outer =
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(appRoleSource));
        outer.executeWithoutResult(status -> {
            // Maintenance call inside the outer transaction (REQUIRES_NEW
            // internally — the flag must NOT outlive this call).
            appRoleRepo.scanDueForProbe(System.currentTimeMillis(), 100);

            // Same outer transaction, same connection: a plain cross-tenant
            // query is still RLS-filtered to zero rows.
            Integer count = new org.springframework.jdbc.core.JdbcTemplate(appRoleSource)
                    .queryForObject("SELECT count(*) FROM agent_registry_mvp", Integer.class);
            assertThat(count)
                    .as("PR #494 P2: app.rdc_maintenance must not leak from the "
                        + "maintenance scope into the outer transaction")
                    .isZero();
        });
    }

    // ---- RLS write-path coverage (PR #389 review test gap) ---------------

    /**
     * PR #389 review test gap: all RLS tests in the original suite were
     * SELECT-only. This case proves the adapter's {@code withTenant} wrap
     * scopes UPDATE correctly under a restricted role — an app_role call
     * targeting tenant-A does NOT touch a tenant-B row even when the
     * (tenant_id, agent_id) key collides.
     *
     * <p>Setup: register tenant-B/agent-X as owner (so the row exists).
     * Then call {@code appRoleRepo.updateStatus("tenant-A", "agent-X",
     * serviceId, "DEGRADED", false)} — the adapter sets app.tenant_id=A
     * inside the transaction, the UPDATE's WHERE clause is
     * {@code tenant_id='tenant-A' AND agent_id='agent-X' AND service_id=...},
     * which matches 0 rows (tenant-B's row has tenant_id='tenant-B'). The
     * tenant-B row's status is untouched.
     *
     * @since 0.1.0
     */
    @Test
    void app_role_update_for_tenant_a_does_not_touch_tenant_b_row() {
        upsertCard(ownerRepo, sampleCard("tenant-B", "agent-X"));
        String originalStatus = readStatus("tenant-B", "agent-X");

        // app_role call targeting tenant-A — must not affect tenant-B's row.
        // serviceId is included (REQ-2026-006) but irrelevant here: the
        // tenant_id mismatch in the WHERE clause already excludes tenant-B's row.
        boolean updated = appRoleRepo.updateStatus(new AgentRegistryRepository
                .StatusUpdate("tenant-A", "agent-X", SERVICE_ID, INSTANCE_ID, "DEGRADED", false));
        assertThat(updated)
                .as("app_role update for tenant-A matched 0 rows (tenant-B's row "
                    + "is invisible under app.tenant_id=A both via RLS and the "
                    + "application-layer WHERE)")
                .isFalse();

        assertThat(readStatus("tenant-B", "agent-X"))
                .as("tenant-B row's status must be untouched by the tenant-A call")
                .isEqualTo(originalStatus);
    }

    /**
     * PR #389 review test gap: cross-tenant DELETE under restricted role.
     * The adapter sets app.tenant_id=A, then DELETE WHERE tenant_id=A AND
     * agent_id=X — matches 0 rows for a tenant-B entry.
     *
     * @since 0.1.0
     */
    @Test
    void app_role_delete_for_tenant_a_does_not_remove_tenant_b_row() {
        upsertCard(ownerRepo, sampleCard("tenant-B", "agent-Y"));

        boolean deleted = appRoleRepo.delete("tenant-A", "agent-Y");
        assertThat(deleted)
                .as("app_role delete for tenant-A matched 0 rows")
                .isFalse();

        // tenant-B row still exists.
        assertThat(readStatus("tenant-B", "agent-Y"))
                .as("tenant-B row must still exist after the tenant-A delete attempt")
                .isNotNull();
    }

    /**
     * PR #389 review test gap: cross-tenant INSERT under restricted role.
     * The V2 RLS policy has USING but no WITH CHECK, so INSERTs are not
     * RLS-filtered. The adapter's application-layer isolation comes from
     * the explicit {@code tenantId} parameter — the INSERT always sets
     * tenant_id to the caller's tenantId, never to another tenant. This
     * test documents that contract: an app_role caller passing tenantId=A
     * inserts a tenant-A row (never tenant-B), regardless of any
     * app.tenant_id setting.
     *
     * @since 0.1.0
     */
    @Test
    void app_role_upsert_inserts_only_into_callers_tenant() {
        upsertCard(appRoleRepo, sampleCard("tenant-A", "agent-Z"));

        // Row landed in tenant-A (the caller's tenantId), not anywhere else.
        assertThat(ownerRepo.findEndpoint("tenant-A", "agent-Z", SERVICE_ID, INSTANCE_ID))
                .as("app_role upsert with tenantId=A must insert into tenant-A")
                .isPresent();
        // Cross-tenant leakage check: no tenant-B row with this agentId.
        assertThat(ownerRepo.findEndpoint("tenant-B", "agent-Z", SERVICE_ID, INSTANCE_ID))
                .as("app_role upsert must NOT leak into tenant-B")
                .isEmpty();
    }

    // ---- #7: upsert preserves DRAINING -----------------------------------

    /**
     * PR #389 #7: re-registering an agent that is in {@code DRAINING} state
     * (operator-initiated graceful drain) MUST NOT pull it back to
     * {@code ONLINE}. Without this, an agent restart during drain re-routes
     * traffic back to the draining entry, defeating the operator's intent.
     *
     * <p>The fix uses a CASE expression in the ON CONFLICT UPDATE:
     * {@code status = CASE WHEN agent_registry_mvp.status = 'DRAINING'
     * THEN 'DRAINING' ELSE 'ONLINE' END}.
     *
     * @since 0.1.0
     */
    @Test
    void upsert_preserves_draining_status_across_re_registration() {
        // Register, then force into DRAINING (operator-initiated drain).
        upsertCard(ownerRepo, sampleCard("tenant-drain", "agent-drain"));
        ownerRepo.updateStatus(new AgentRegistryRepository
                .StatusUpdate("tenant-drain", "agent-drain", SERVICE_ID, INSTANCE_ID, "DRAINING", false));
        assertThat(readStatus("tenant-drain", "agent-drain")).isEqualTo("DRAINING");

        // Re-register (upsert) the same agent — DRAINING must be preserved.
        upsertCard(ownerRepo, sampleCard("tenant-drain", "agent-drain"));
        assertThat(readStatus("tenant-drain", "agent-drain"))
                .as("PR #389 #7: DRAINING status preserved across re-registration "
                    + "(operator's drain intent overrides agent restart)")
                .isEqualTo("DRAINING");
    }

    /**
     * Control for {@link #upsert_preserves_draining_status_across_re_registration}:
     * re-registering an agent in any non-DRAINING state (ONLINE / DEGRADED /
     * OFFLINE) resets it to ONLINE — the agent-restart semantic.
     *
     * @since 0.1.0
     */
    @Test
    void upsert_resets_degraded_to_online_on_re_registration() {
        upsertCard(ownerRepo, sampleCard("tenant-rec2", "agent-rec2"));
        ownerRepo.updateStatus(new AgentRegistryRepository
                .StatusUpdate("tenant-rec2", "agent-rec2", SERVICE_ID, INSTANCE_ID, "DEGRADED", false));
        assertThat(readStatus("tenant-rec2", "agent-rec2")).isEqualTo("DEGRADED");

        upsertCard(ownerRepo, sampleCard("tenant-rec2", "agent-rec2"));
        assertThat(readStatus("tenant-rec2", "agent-rec2"))
                .as("non-DRAINING states reset to ONLINE on re-registration")
                .isEqualTo("ONLINE");
    }

    // ---- #4: DEGRADED recovery -------------------------------------------

    /**
     * PR #389 #4: once an agent is DEGRADED, the scan MUST still pick it up
     * so a successful probe can restore it to ONLINE. The fix is to widen
     * the scan's status filter from {@code status = 'ONLINE'} to
     * {@code status IN ('ONLINE','DEGRADED')}.
     *
     * <p>RED on the unfixed code (scan returns empty for a DEGRADED row);
     * GREEN once the status filter is widened.
     *
     * @since 0.1.0
     */
    @Test
    void degraded_row_repicked_restored_online() {
        // Register, then force-degrade to DEGRADED with a backdated heartbeat.
        upsertCard(ownerRepo, sampleCard("tenant-rec", "agent-rec"));
        ownerRepo.updateStatus(new AgentRegistryRepository
                .StatusUpdate("tenant-rec", "agent-rec", SERVICE_ID, INSTANCE_ID, "DEGRADED", false));
        backdateHeartbeat("tenant-rec", "agent-rec", "10 seconds");

        // Scan MUST include DEGRADED rows so the probe can retry them.
        List<AgentRegistryRepository.ProbeTarget> targets =
                ownerRepo.scanDueForProbe(System.currentTimeMillis(), 100);
        assertThat(targets)
                .as("PR #389 #4: scanDueForProbe MUST pick up DEGRADED rows so a "
                    + "recovered agent can be restored to ONLINE (was: only ONLINE)")
                .hasSize(1);
        assertThat(targets.get(0).agentId()).isEqualTo("agent-rec");

        // Simulate a successful probe → status restored to ONLINE.
        ownerRepo.updateStatus(new AgentRegistryRepository
                .StatusUpdate("tenant-rec", "agent-rec", SERVICE_ID, INSTANCE_ID, "ONLINE", true));
        String statusAfterRecovery = readStatus("tenant-rec", "agent-rec");
        assertThat(statusAfterRecovery)
                .as("DEGRADED → ONLINE recovery on successful probe")
                .isEqualTo("ONLINE");
    }

    // ---- helpers ---------------------------------------------------------

    /**
     * FEAT-016: {@code service_id} is host-only; {@code instance_id} is host-port.
     *
     * @param repo repo
     * @param card card
     */
    private static void upsertCard(AgentRegistryRepository repo, AgentRegistryEntry card) {
        // REQ-2026-006: serviceId is server-derived from endpointUrl. The
        // production push path (MvpRegistryController) and pull path
        // (PullRegistrationBootstrap) both call ServiceIdCodec.applyTo; this
        // test-only helper mirrors that so repo.upsert sees a non-null
        // serviceId (the adapter rejects null with IllegalArgumentException).
        ServiceIdCodec.applyTo(card);
        InstanceIdCodec.applyTo(card);
        repo.upsert(card, serializeA2a(card.getA2aAgentCard()).orElse(null));
    }

    private static Optional<String> serializeA2a(org.a2aproject.sdk.spec.AgentCard card) {
        if (card == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(TEST_MAPPER.writeValueAsString(card));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private static AgentRegistryEntry sampleCard(String tenant, String agent) {
        AgentRegistryEntry card = new AgentRegistryEntry();
        card.setTenantId(tenant);
        card.setAgentId(agent);
        card.setAgentName("test-agent");
        card.setFrameworkType(com.openjiuwen.rdc.model.FrameworkType.JIUWEN);
        card.setRouteKey("rk://svc/default");
        card.setContractVersion("1.0.0");
        card.setCapabilityVersion("2.1.0");
        card.setEndpointUrl("https://agent.example/agent");
        card.setMaxConcurrency(10);
        card.setWeight(100);
        card.setRegion("cn-east-1");
        card.setA2aAgentCard(org.a2aproject.sdk.spec.AgentCard.builder()
                .name("test-agent")
                .description("test probe")
                .version("1.0.0")
                .capabilities(new org.a2aproject.sdk.spec.AgentCapabilities(
                        false, false, false, java.util.List.of()))
                .defaultInputModes(java.util.List.of())
                .defaultOutputModes(java.util.List.of())
                .skills(java.util.List.of())
                .supportedInterfaces(java.util.List.of())
                .build());
        return card;
    }

    private static void backdateHeartbeat(String tenant, String agent, String interval) {
        new org.springframework.jdbc.core.JdbcTemplate(superuser).update(
                "UPDATE agent_registry_mvp SET last_heartbeat = NOW() - INTERVAL '" + interval + "' "
                + "WHERE tenant_id = ? AND agent_id = ?", tenant, agent);
    }

    private static String readStatus(String tenant, String agent) {
        return new org.springframework.jdbc.core.JdbcTemplate(superuser).queryForObject(
                "SELECT status FROM agent_registry_mvp WHERE tenant_id = ? AND agent_id = ?",
                String.class, tenant, agent);
    }

    /**
     * Test-only {@link DataSource} wrapper that runs {@code SET ROLE <role>}
     * on every connection. Mirrors the C3Forwarding RLS IT pattern.
     */
    private static final class SetRoleDataSource extends AbstractDataSource {
        private final DataSource delegate;
        private final String role;

        SetRoleDataSource(DataSource delegate, String role) {
            this.delegate = delegate;
            this.role = role;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection c = delegate.getConnection();
            try (Statement st = c.createStatement()) {
                st.execute("SET ROLE " + role);
            }
            return c;
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            Connection c = delegate.getConnection(username, password);
            try (Statement st = c.createStatement()) {
                st.execute("SET ROLE " + role);
            }
            return c;
        }
    }
}
