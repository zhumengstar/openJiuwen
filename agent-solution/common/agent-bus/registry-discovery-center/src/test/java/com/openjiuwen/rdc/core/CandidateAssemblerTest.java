/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Unit tests for the candidate projection (FEAT-048 L2 §5.4): always-ONLINE
 * health, documented defaults, and per-row route-handle issuance.
 *
 * @since 0.1.0 (2026)
 */
class CandidateAssemblerTest {
    private final RouteHandleIssuer issuer = new RouteHandleIssuer("unit-test-route-handle-secret-0001");

    private final CandidateAssembler assembler = new CandidateAssembler(issuer);

    @Test
    void projects_rows_with_online_health_and_defaults() {
        RegistryBackend.CardSnapshot card = new RegistryBackend.CardSnapshot("agent-1", "agent-1",
                "{\"name\":\"agent-1\"}");
        RegistryBackend.BackendInstance row = new RegistryBackend.BackendInstance(
                "i-abc", "svc-1", "i-abc", 0, 0, "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", "agent-1");

        List<CandidateEntry> entries = assembler.assemble("tenant-A", "agent-1", card, List.of(row));

        assertThat(entries).hasSize(1);
        CandidateEntry entry = entries.get(0);
        assertThat(entry.health()).isEqualTo(CandidateEntry.ONLINE);
        assertThat(entry.weight()).isEqualTo(100);
        assertThat(entry.maxConcurrency()).isEqualTo(10);
        assertThat(entry.routeHandle()).startsWith("rh1:");
        assertThat(entry.card().name()).isEqualTo("agent-1");
        assertThat(entry.card().rawJson()).isEqualTo("{\"name\":\"agent-1\"}");
    }

    @Test
    void issued_handle_encodes_tenant_and_row_identity() {
        RegistryBackend.CardSnapshot card = new RegistryBackend.CardSnapshot("agent-1", "agent-1", "{}");
        RegistryBackend.BackendInstance row = new RegistryBackend.BackendInstance(
                "i-abc", "svc-1", "rk", 50, 5, null, "JIUWEN", "1.0.0", "2.0.0", "agent-1");

        List<CandidateEntry> entries = assembler.assemble("tenant-A", "agent-1", card, List.of(row));

        RouteHandleIssuer verifier = new RouteHandleIssuer("unit-test-route-handle-secret-0001");
        RouteHandleIssuer.HandlePayload payload = verifier.decode(entries.get(0).routeHandle());
        assertThat(payload.tenantId()).isEqualTo("tenant-A");
        assertThat(payload.agentId()).isEqualTo("agent-1");
        assertThat(payload.instanceId()).isEqualTo("i-abc");
        assertThat(entries.get(0).weight()).isEqualTo(50);
        assertThat(entries.get(0).maxConcurrency()).isEqualTo(5);
    }

    @Test
    void positive_backend_values_are_preserved_not_defaulted() {
        RegistryBackend.CardSnapshot card = new RegistryBackend.CardSnapshot("agent-1", "agent-1", "{}");
        RegistryBackend.BackendInstance row = new RegistryBackend.BackendInstance(
                "i-abc", "svc-1", "rk", 7, 3, null, null, null, null, "agent-1");

        List<CandidateEntry> entries = assembler.assemble("tenant-A", "agent-1", card, List.of(row));

        assertThat(entries.get(0).weight()).isEqualTo(7);
        assertThat(entries.get(0).maxConcurrency()).isEqualTo(3);
    }
}
