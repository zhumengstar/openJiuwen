/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.rdc.backend.self.SelfBackendAdapter;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantCardRef;
import com.openjiuwen.rdc.model.FrameworkType;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.CardSnapshotRow;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.V2ResolveRow;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import javax.sql.DataSource;

/**
 * Unified API v2 storage integration tests (FEAT-048 L2 §3.3/§5.2) against
 * embedded PostgreSQL: A1 upsert + card snapshot, A2 heartbeat refresh, A3
 * deletes the instance but never the card, D3 keyset pagination, D4 drain
 * facts, and the v1-card fallback chain.
 *
 * @since 0.1.0 (2026)
 */
class RegistryV2StoreIntegrationTest {
    private static final String TENANT = "tenant-v2";
    private static final String AGENT = "agent-v2";
    private static final String CARD_JSON = "{\"name\":\"agent-v2\",\"version\":\"1.0\"}";

    private static DataSource dataSource;
    private static JdbcAgentRegistryRepository repository;
    private static SelfBackendAdapter adapter;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void bootStack() throws Exception {
        dataSource = EmbeddedPostgresTestSupport.sharedDataSource();
        repository = new JdbcAgentRegistryRepository(dataSource);
        adapter = new SelfBackendAdapter(repository, 30);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void shutDown() {
    }

    @BeforeEach
    void clean() {
        jdbc.execute("DELETE FROM agent_registry_mvp");
        jdbc.execute("DELETE FROM registry_v2_card_snapshot");
    }

    @Test
    void a1_upsert_derives_identity_and_writes_card_snapshot() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());

        assertThat(outcome.instanceId()).startsWith("i-");
        assertThat(repository.findInstance(TENANT, AGENT, outcome.instanceId()))
                .hasValueSatisfying(row -> {
                    assertThat(row.serviceId()).isEqualTo(AGENT);
                    assertThat(row.endpointUrl()).isEqualTo("http://10.0.0.9:8099/a2a");
                    assertThat(row.lifecycleStatus()).isEqualTo("ACTIVE");
                });
        assertThat(repository.findCardSnapshot(TENANT, AGENT))
                .hasValue(new CardSnapshotRow(AGENT, "agent-v2", CARD_JSON));
        assertThat(adapter.getCard(new TenantCardRef(TENANT, AGENT, null))).isPresent();
    }

    @Test
    void a1_re_registration_is_idempotent_on_the_same_instance_id() {
        RegistryBackend.RegisterOutcome first = adapter.register(command());
        RegistryBackend.RegisterOutcome second = adapter.register(command());

        assertThat(second.instanceId()).isEqualTo(first.instanceId());
        assertThat(repository.listCardSnapshots(TENANT, null, 10)).hasSize(1);
    }

    @Test
    void a2_refreshes_the_instance_heartbeat() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        jdbc.update("UPDATE agent_registry_mvp SET last_heartbeat = NOW() - INTERVAL '9 seconds' "
                + "WHERE tenant_id = ? AND agent_id = ?", TENANT, AGENT);

        boolean refreshed = repository.refreshHeartbeatByInstance(TENANT, AGENT, outcome.instanceId());

        assertThat(refreshed).isTrue();
        Integer seconds = jdbc.queryForObject(
                "SELECT EXTRACT(EPOCH FROM (NOW() - last_heartbeat))::int FROM agent_registry_mvp "
                        + "WHERE tenant_id = ? AND agent_id = ?",
                Integer.class, TENANT, AGENT);
        assertThat(seconds).isLessThanOrEqualTo(1);
    }

    @Test
    void a3_deletes_the_instance_row_but_never_the_card_snapshot() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());

        adapter.deregister(new com.openjiuwen.rdc.core.TenantAgentInstanceRef(TENANT, AGENT,
                outcome.instanceId()));

        assertThat(repository.findInstance(TENANT, AGENT, outcome.instanceId())).isEmpty();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM agent_registry_mvp WHERE tenant_id = ? AND agent_id = ?",
                Integer.class, TENANT, AGENT)).isZero();
        assertThat(repository.findCardSnapshot(TENANT, AGENT))
                .hasValue(new CardSnapshotRow(AGENT, "agent-v2", CARD_JSON));
    }

    @Test
    void d3_keyset_pagination_walks_the_tenant_directory() {
        for (int i = 1; i <= 3; i++) {
            jdbc.update("INSERT INTO registry_v2_card_snapshot (tenant_id, agent_id, agent_name, card_json) "
                            + "VALUES (?, ?, ?, ?)", TENANT, "agent-" + i, "agent-" + i, CARD_JSON);
        }
        jdbc.update("INSERT INTO registry_v2_card_snapshot (tenant_id, agent_id, agent_name, card_json) "
                + "VALUES (?, ?, ?, ?)", "tenant-other", "agent-x", "agent-x", CARD_JSON);

        List<CardSnapshotRow> page1 = repository.listCardSnapshots(TENANT, null, 2);
        assertThat(page1).extracting(CardSnapshotRow::agentId).containsExactly("agent-1", "agent-2");

        List<CardSnapshotRow> page2 = repository.listCardSnapshots(TENANT, page1.get(1).agentId(), 2);
        assertThat(page2).extracting(CardSnapshotRow::agentId).containsExactly("agent-3");
    }

    @Test
    void d4_reads_drain_facts_for_the_grace_window_decision() {
        adapter.register(command());
        jdbc.update("UPDATE agent_registry_mvp SET lifecycle_status = 'DRAINING', status = 'DRAINING', "
                        + "draining_since = CURRENT_TIMESTAMP WHERE tenant_id = ? AND agent_id = ?",
                TENANT, AGENT);

        V2ResolveRow row = repository.findForV2Resolve(TENANT, AGENT, AGENT,
                com.openjiuwen.rdc.core.InstanceIdDeriver.derive(TENANT, AGENT, "10.0.0.9", 8099)).orElseThrow();

        assertThat(row.lifecycleStatus()).isEqualTo("DRAINING");
        assertThat(row.drainingSince()).isNotNull();
        assertThat(row.endpointUrl()).isEqualTo("http://10.0.0.9:8099/a2a");
    }

    @Test
    void v1_instance_row_card_serves_as_the_fallback_snapshot() {
        jdbc.update("INSERT INTO agent_registry_mvp (tenant_id, agent_id, service_id, instance_id, agent_name, "
                        + "framework_type, route_key, contract_version, capability_version, endpoint_url, "
                        + "max_concurrency, weight, region, a2a_agent_card, capabilities, status, last_heartbeat, "
                        + "lifecycle_status, effective_health, freshness, lease_expires_at, last_validated_at, "
                        + "source_id, source_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "CAST(? AS jsonb), ?, 'ONLINE', CURRENT_TIMESTAMP, 'ACTIVE', 'HEALTHY', 'FRESH', "
                        + "CURRENT_TIMESTAMP + INTERVAL '1 hour', CURRENT_TIMESTAMP, 'legacy-push', 0)",
                TENANT, "agent-v1", "agent-v1", "v1-pod-0", "agent-v1", FrameworkType.JIUWEN.name(), "/v1/query",
                "1.0.0", "1.0.0", "http://10.0.0.7:8077/a2a", 10, 100, null,
                "{\"name\":\"agent-v1\",\"legacy\":true}", new String[] {});
        assertThat(repository.findCardSnapshot(TENANT, "agent-v1")).isEmpty();
        assertThat(repository.findInstanceCardFallback(TENANT, "agent-v1"))
                .hasValueSatisfying(row -> {
                    assertThat(row.agentId()).isEqualTo("agent-v1");
                    // v1 stores the card as jsonb — ::text yields the normalized form
                    assertThat(row.cardJson()).contains("\"agent-v1\"").contains("legacy");
                });
    }

    @Test
    void unknown_instances_refresh_and_resolve_answer_absent() {
        assertThat(repository.refreshHeartbeatByInstance(TENANT, "ghost", "i-ghost")).isFalse();
        assertThat(repository.findForV2Resolve(TENANT, "ghost", "ghost", "i-ghost")).isEmpty();
        assertThat(repository.findInstance(TENANT, "ghost", "i-ghost")).isEmpty();
        assertThat(repository.findCardSnapshot(TENANT, "ghost")).isEmpty();
    }

    private static RegistrationCommand command() {
        return new RegistrationCommand(TENANT, AGENT, "10.0.0.9", 8099, "/a2a", AGENT, 100, 10,
                "cn-east-1", "JIUWEN", "1.0.0", "1.0.0", CARD_JSON);
    }
}
