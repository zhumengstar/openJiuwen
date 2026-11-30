/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.self;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.CardPageQuery;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryApiException;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;
import com.openjiuwen.rdc.core.TenantCardRef;
import com.openjiuwen.rdc.model.AgentRegistryEntry;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.CardSnapshotRow;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.InstanceIdentityRow;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.V2ResolveRow;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Self-backend adapter unit tests over a mocked repository (FEAT-048 L2
 * §4.3): identity derivation with idempotent reuse, card validation, card
 * snapshot preference chain, pagination, and drain-grace D4 semantics.
 *
 * @since 0.1.0 (2026)
 */
class SelfBackendAdapterTest {
    private static final String CARD_JSON = "{\"name\":\"agent-1\",\"version\":\"1.0\"}";

    private final AgentRegistryRepository repository = mock(AgentRegistryRepository.class);

    private final SelfBackendAdapter adapter = new SelfBackendAdapter(repository, 30);

    @Test
    void register_validates_card_name_equals_agent_id() {
        RegistrationCommand command = command("{\"name\":\"other-name\"}");

        assertThatThrownBy(() -> adapter.register(command))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.INVALID_ARGUMENT);
        verify(repository, never()).upsert(any(), anyString());
    }

    @Test
    void register_rejects_missing_or_malformed_card() {
        assertThatThrownBy(() -> adapter.register(command(null)))
                .isInstanceOf(RegistryApiException.class);
        assertThatThrownBy(() -> adapter.register(command("not-json{")))
                .isInstanceOf(RegistryApiException.class);
        assertThatThrownBy(() -> adapter.register(command("{\"version\":\"1.0\"}")))
                .isInstanceOf(RegistryApiException.class);
    }

    @Test
    void register_derives_identity_upserts_instance_and_card_snapshot() {
        when(repository.findInstance(anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        RegistryBackend.RegisterOutcome outcome = adapter.register(command(CARD_JSON));

        ArgumentCaptor<AgentRegistryEntry> entry = ArgumentCaptor.forClass(AgentRegistryEntry.class);
        verify(repository).upsert(entry.capture(), eq(CARD_JSON));
        verify(repository).upsertCardSnapshot("tenant-A", "agent-1", "agent-1", CARD_JSON);
        assertThat(outcome.instanceId()).startsWith("i-").hasSize(18);
        assertThat(entry.getValue().getInstanceId()).isEqualTo(outcome.instanceId());
        assertThat(entry.getValue().getEndpointUrl()).isEqualTo("http://10.0.0.1:8080/a2a");
        assertThat(entry.getValue().getRouteKey()).isEqualTo(outcome.instanceId());
        assertThat(entry.getValue().getFrameworkType()).isEqualTo(
                com.openjiuwen.rdc.model.FrameworkType.JIUWEN);
    }

    @Test
    void register_reuses_derived_id_for_same_address_idempotently() {
        String derived = com.openjiuwen.rdc.core.InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);
        when(repository.findInstance("tenant-A", "agent-1", derived))
                .thenReturn(Optional.of(new InstanceIdentityRow("agent-1", "http://10.0.0.1:8080/a2a", "ACTIVE")));

        RegistryBackend.RegisterOutcome outcome = adapter.register(command(CARD_JSON));

        assertThat(outcome.instanceId()).isEqualTo(derived);
    }

    @Test
    void register_rederives_with_salt_on_address_collision() {
        String derived = com.openjiuwen.rdc.core.InstanceIdDeriver.derive("tenant-A", "agent-1", "10.0.0.1", 8080);
        when(repository.findInstance("tenant-A", "agent-1", derived)).thenReturn(Optional.of(
                new InstanceIdentityRow("agent-1", "http://10.9.9.9:9999/a2a", "ACTIVE")));
        String salted = com.openjiuwen.rdc.core.InstanceIdDeriver.derive(
                "tenant-A", "agent-1", "10.0.0.1", 8080, "1");
        when(repository.findInstance("tenant-A", "agent-1", salted)).thenReturn(Optional.empty());

        RegistryBackend.RegisterOutcome outcome = adapter.register(command(CARD_JSON));

        assertThat(outcome.instanceId()).isEqualTo(salted);
    }

    @Test
    void heartbeat_maps_known_and_unknown_instances() {
        when(repository.refreshHeartbeatByInstance("tenant-A", "agent-1", "i-abc")).thenReturn(true);
        when(repository.refreshHeartbeatByInstance("tenant-A", "agent-1", "i-gone")).thenReturn(false);

        assertThat(adapter.heartbeat(new TenantAgentInstanceRef("tenant-A", "agent-1", "i-abc")))
                .hasValue(new RegistryBackend.HeartbeatOutcome("i-abc"));
        assertThat(adapter.heartbeat(new TenantAgentInstanceRef("tenant-A", "agent-1", "i-gone"))).isEmpty();
    }

    @Test
    void deregister_resolves_service_id_then_deletes_the_instance_row() {
        when(repository.findInstance("tenant-A", "agent-1", "i-abc")).thenReturn(Optional.of(
                new InstanceIdentityRow("agent-1", "http://10.0.0.1:8080/a2a", "ACTIVE")));

        adapter.deregister(new TenantAgentInstanceRef("tenant-A", "agent-1", "i-abc"));

        verify(repository).delete("tenant-A", "agent-1", "agent-1", "i-abc");
    }

    @Test
    void get_card_prefers_v2_snapshot_then_falls_back_to_instance_row() {
        when(repository.findCardSnapshot("tenant-A", "agent-1")).thenReturn(Optional.of(
                new CardSnapshotRow("agent-1", "agent-1", CARD_JSON)));

        assertThat(adapter.getCard(new TenantCardRef("tenant-A", "agent-1", null)))
                .hasValue(new RegistryBackend.CardSnapshot("agent-1", "agent-1", CARD_JSON));

        when(repository.findCardSnapshot("tenant-A", "agent-1")).thenReturn(Optional.empty());
        when(repository.findInstanceCardFallback("tenant-A", "agent-1")).thenReturn(Optional.of(
                new CardSnapshotRow("agent-1", "agent-1", "{\"name\":\"agent-1\",\"legacy\":true}")));

        assertThat(adapter.getCard(new TenantCardRef("tenant-A", "agent-1", null)))
                .hasValue(new RegistryBackend.CardSnapshot("agent-1", "agent-1",
                        "{\"name\":\"agent-1\",\"legacy\":true}"));

        when(repository.findInstanceCardFallback("tenant-A", "agent-1")).thenReturn(Optional.empty());
        assertThat(adapter.getCard(new TenantCardRef("tenant-A", "agent-1", null))).isEmpty();
    }

    @Test
    void list_cards_fetches_limit_plus_one_continuation_token() {
        when(repository.listCardSnapshots("tenant-A", null, 3)).thenReturn(List.of(
                new CardSnapshotRow("agent-1", "agent-1", CARD_JSON),
                new CardSnapshotRow("agent-2", "agent-2", CARD_JSON),
                new CardSnapshotRow("agent-3", "agent-3", CARD_JSON)));

        RegistryBackend.CardSnapshotPage page = adapter.listCards(new CardPageQuery("tenant-A", 2, null));

        assertThat(page.snapshots()).hasSize(2);
        assertThat(page.nextToken()).isNotNull();
        when(repository.listCardSnapshots("tenant-A", null, 3)).thenReturn(List.of(
                new CardSnapshotRow("agent-1", "agent-1", CARD_JSON)));
        assertThat(adapter.listCards(new CardPageQuery("tenant-A", 2, null)).nextToken()).isNull();
    }

    @Test
    void list_cards_with_malformed_token_answers_400() {
        assertThatThrownBy(() -> adapter.listCards(new CardPageQuery("tenant-A", 2, "!!not-base64!!")))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.INVALID_ARGUMENT);
    }

    @Test
    void resolve_serves_grace_window_and_refuses_removed_expired() {
        when(repository.findForV2Resolve("tenant-A", "agent-1", "agent-1", "i-abc")).thenReturn(Optional.of(
                new V2ResolveRow("http://10.0.0.1:8080/a2a", "i-abc", "1.0.0", "2.0.0", "ACTIVE", null)));
        assertThat(adapter.resolve(ref())).isPresent();

        Instant now = Instant.now();
        when(repository.findForV2Resolve("tenant-A", "agent-1", "agent-1", "i-abc")).thenReturn(Optional.of(
                new V2ResolveRow("http://10.0.0.1:8080/a2a", "i-abc", "1.0.0", "2.0.0", "DRAINING",
                        now.minusSeconds(10))));
        assertThat(adapter.resolve(ref())).isPresent();

        when(repository.findForV2Resolve("tenant-A", "agent-1", "agent-1", "i-abc")).thenReturn(Optional.of(
                new V2ResolveRow("http://10.0.0.1:8080/a2a", "i-abc", "1.0.0", "2.0.0", "DRAINING",
                        now.minusSeconds(60))));
        assertThat(adapter.resolve(ref())).isEmpty();

        when(repository.findForV2Resolve("tenant-A", "agent-1", "agent-1", "i-abc")).thenReturn(Optional.of(
                new V2ResolveRow("http://10.0.0.1:8080/a2a", "i-abc", "1.0.0", "2.0.0", "REMOVED", null)));
        assertThat(adapter.resolve(ref())).isEmpty();

        when(repository.findForV2Resolve("tenant-A", "agent-1", "agent-1", "i-abc"))
                .thenReturn(Optional.empty());
        assertThat(adapter.resolve(ref())).isEmpty();
    }

    @Test
    void list_candidates_maps_registry_rows_to_backend_instances() {
        AgentRegistryRepository.RegistryRow row = new AgentRegistryRepository.RegistryRow(
                "agent-1", "i-abc", "agent-1", "agent-1", com.openjiuwen.rdc.model.FrameworkType.JIUWEN,
                "i-abc", "1.0.0", "2.0.0", 100, "cn-east-1", 10, "ONLINE", List.of());
        when(repository.listByAgentId("tenant-A", "agent-1", "1.0.0")).thenReturn(List.of(row));

        List<RegistryBackend.BackendInstance> candidates =
                adapter.listCandidates(new CandidateQuery("tenant-A", "agent-1", "1.0.0", null));

        assertThat(candidates).hasSize(1);
        assertThat(candidates.get(0).instanceId()).isEqualTo("i-abc");
        assertThat(candidates.get(0).frameworkType()).isEqualTo("JIUWEN");
        assertThat(candidates.get(0).weight()).isEqualTo(100);
    }

    private static RegistryBackend.ResolvedRouteRef ref() {
        return new RegistryBackend.ResolvedRouteRef("tenant-A", "agent-1", "agent-1", "i-abc", "i-abc",
                "1.0.0", "2.0.0", null);
    }

    private static RegistrationCommand command(String cardJson) {
        return new RegistrationCommand("tenant-A", "agent-1", "10.0.0.1", 8080, "/a2a", "agent-1", 100, 10,
                null, null, "1.0.0", "1.0.0", cardJson);
    }
}
