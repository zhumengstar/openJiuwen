/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Facade orchestration tests over a fake backend (FEAT-048 L2 §4.2/§2.1):
 * D1 three-state semantics, heartbeat re-registration signal, guard 410,
 * validation 400s, D3 paging pass-through and D4 tenant binding.
 *
 * @since 0.1.0 (2026)
 */
class DefaultRegistryFacadeTest {
    private static final String CARD_JSON = "{\"name\":\"agent-1\",\"version\":\"1.0\"}";

    private final RecordingBackend backend = new RecordingBackend();

    private DefaultRegistryFacade facadeFor(Set<String> paths) {
        return new DefaultRegistryFacade(backend, new RegistrationPathGuard(paths), new HeartbeatPolicy(10, 30),
                new RouteHandleIssuer("unit-test-route-handle-secret-0001"));
    }

    private static RegistryBackend.BackendInstance instance(String serviceId, String instanceId, String routeKey,
            String contractVersion, String capabilityVersion) {
        return new RegistryBackend.BackendInstance(instanceId, serviceId, routeKey, 100, 10, null, null,
                contractVersion, capabilityVersion, "agent-1");
    }

    @Test
    void d1_without_card_answers_agent_not_found_even_with_rows() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.card = Optional.empty();
        backend.candidates.add(new RegistryBackend.BackendInstance(
                "i-abc", "svc-1", "rk", 100, 10, null, "JIUWEN", "1.0.0", "2.0.0", "agent-1"));

        assertThatThrownBy(() -> facade.listCandidates(new CandidateQuery("tenant-A", "agent-1", null, null)))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.AGENT_NOT_FOUND);
    }

    @Test
    void d1_with_card_and_no_rows_answers_upgrade_window_empty_page() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.card = Optional.of(new RegistryBackend.CardSnapshot("agent-1", "agent-1", CARD_JSON));

        CandidatePage page = facade.listCandidates(new CandidateQuery("tenant-A", "agent-1", null, null));

        assertThat(page.agentId()).isEqualTo("agent-1");
        assertThat(page.instances()).isEmpty();
    }

    @Test
    void d1_with_card_and_rows_projects_candidates_with_handles() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.card = Optional.of(new RegistryBackend.CardSnapshot("agent-1", "agent-1", CARD_JSON));
        backend.candidates.add(new RegistryBackend.BackendInstance(
                "i-abc", "svc-1", "rk", 100, 10, "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", "agent-1"));

        CandidatePage page = facade.listCandidates(new CandidateQuery("tenant-A", "agent-1", null, null));

        assertThat(page.instances()).hasSize(1);
        assertThat(page.instances().get(0).health()).isEqualTo(CandidateEntry.ONLINE);
        assertThat(page.instances().get(0).routeHandle()).startsWith("rh1:");
    }

    @Test
    void d1_region_filter_drops_foreign_region_rows() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.card = Optional.of(new RegistryBackend.CardSnapshot("agent-1", "agent-1", CARD_JSON));
        backend.candidates.add(new RegistryBackend.BackendInstance(
                "i-east", "svc-1", "rk", 100, 10, "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", "agent-1"));
        backend.candidates.add(new RegistryBackend.BackendInstance(
                "i-north", "svc-1", "rk", 100, 10, "cn-north-1", "JIUWEN", "1.0.0", "2.0.0", "agent-1"));

        CandidatePage page = facade.listCandidates(new CandidateQuery("tenant-A", "agent-1", null, "cn-north-1"));

        assertThat(page.instances()).hasSize(1);
        assertThat(page.instances().get(0).instanceId()).isEqualTo("i-north");
    }

    @Test
    void heartbeat_on_unknown_instance_answers_instance_not_found() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));

        assertThatThrownBy(() -> facade.heartbeat(new TenantAgentInstanceRef("tenant-A", "agent-1", "i-gone")))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.INSTANCE_NOT_FOUND);
    }

    @Test
    void reconciliation_mode_rejects_push_registration_with_410() {
        DefaultRegistryFacade facade = facadeFor(Set.of("reconciliation"));

        assertThatThrownBy(() -> facade.register(command(2)))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.REGISTRATION_DISABLED);
    }

    @Test
    void registration_validation_rejects_bad_parameters_with_400() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));

        assertThatThrownBy(() -> facade.register(command(1))).isInstanceOf(RegistryApiException.class);
        assertThatThrownBy(() -> facade.register(command(3))).isInstanceOf(RegistryApiException.class);
        assertThatThrownBy(() -> facade.register(command(4))).isInstanceOf(RegistryApiException.class);
    }

    @Test
    void registration_applies_server_defaults_and_reaches_backend() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));

        RegisterResult result = facade.register(new RegistrationCommand("tenant-A", "agent-1", "10.0.0.1", 8080,
                null, null, 0, 0, null, null, null, null, CARD_JSON));

        RegistrationCommand received = backend.registered.get(0);
        assertThat(received.endpointPath()).isEqualTo(RegistrationCommand.DEFAULT_ENDPOINT_PATH);
        assertThat(received.serviceId()).isEqualTo("agent-1");
        assertThat(received.contractVersion()).isEqualTo(RegistrationCommand.DEFAULT_VERSION);
        assertThat(result.instanceId()).isEqualTo("i-derived");
        assertThat(result.heartbeat().intervalSeconds()).isEqualTo(10);
        assertThat(result.heartbeat().ttlSeconds()).isEqualTo(30);
    }

    @Test
    void resolve_with_foreign_tenant_handle_answers_403_tenant_mismatch() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        RouteHandleIssuer issuer = new RouteHandleIssuer("unit-test-route-handle-secret-0001");
        String foreignHandle = issuer.issue("tenant-B", "agent-1",
                instance("svc-1", "i-abc", "rk", "1.0.0", "2.0.0"));

        assertThatThrownBy(() -> facade.resolve("tenant-A", foreignHandle))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.TENANT_MISMATCH);
    }

    @Test
    void resolve_with_malformed_handle_answers_400() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));

        assertThatThrownBy(() -> facade.resolve("tenant-A", "v2:legacy-handle"))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.INVALID_ARGUMENT);
    }

    @Test
    void resolve_with_valid_handle_returns_backend_routing_facts() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        RouteHandleIssuer issuer = new RouteHandleIssuer("unit-test-route-handle-secret-0001");
        String handle = issuer.issue("tenant-A", "agent-1", instance("svc-1", "i-abc", "rk", "1.0.0", "2.0.0"));
        backend.resolution = Optional.of(new RegistryBackend.RouteResolution(
                "http://10.0.0.1:8080/a2a", "rk", "1.0.0", "2.0.0"));

        ResolveResult result = facade.resolve("tenant-A", handle);

        assertThat(result.endpointUrl()).isEqualTo("http://10.0.0.1:8080/a2a");
        assertThat(result.instanceId()).isEqualTo("i-abc");
        assertThat(result.routeKey()).isEqualTo("rk");
    }

    @Test
    void resolve_unresolvable_instance_answers_not_found() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        RouteHandleIssuer issuer = new RouteHandleIssuer("unit-test-route-handle-secret-0001");
        String handle = issuer.issue("tenant-A", "agent-1", instance("svc-1", "i-abc", "rk", "1.0.0", "2.0.0"));
        backend.resolution = Optional.empty();

        assertThatThrownBy(() -> facade.resolve("tenant-A", handle))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.INSTANCE_NOT_FOUND);
    }

    @Test
    void list_cards_pages_through_backend_snapshots() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.snapshots = List.of(
                new RegistryBackend.CardSnapshot("agent-1", "agent-1", CARD_JSON),
                new RegistryBackend.CardSnapshot("agent-2", "agent-2", "{\"name\":\"agent-2\"}"));

        AgentListPage page = facade.listCards(new CardPageQuery("tenant-A", null, null));

        assertThat(page.agents()).hasSize(2);
        assertThat(page.agents().get(0).agentId()).isEqualTo("agent-1");
        assertThat(page.agents().get(0).card().name()).isEqualTo("agent-1");
    }

    @Test
    void get_card_on_unknown_agent_answers_agent_not_found() {
        DefaultRegistryFacade facade = facadeFor(Set.of("push"));
        backend.card = Optional.empty();

        assertThatThrownBy(() -> facade.getCard(new TenantCardRef("tenant-A", "agent-1", null)))
                .isInstanceOf(RegistryApiException.class)
                .extracting(e -> e instanceof RegistryApiException apiException ? apiException.code() : null)
                .isEqualTo(RegistryApiException.Code.AGENT_NOT_FOUND);
    }

    private static RegistrationCommand command(int flag) {
        switch (flag) {
            case 1:
                return new RegistrationCommand("tenant-A", "agent-1", "10.0.0.1", 70000, "/a2a", "svc-1", 100, 10,
                        null, "JIUWEN", "1.0.0", "1.0.0", CARD_JSON);
            case 3:
                return new RegistrationCommand("tenant-A", "agent-1", "10.0.0.1", 8080, "/a2a", "svc-1", -1, 10,
                        null, "JIUWEN", "1.0.0", "1.0.0", CARD_JSON);
            case 4:
                return new RegistrationCommand("tenant-A", "", "10.0.0.1", 8080, "/a2a", "svc-1", 100, 10,
                        null, "JIUWEN", "1.0.0", "1.0.0", CARD_JSON);
            default:
                return new RegistrationCommand("tenant-A", "agent-1", "10.0.0.1", 8080, "/a2a", "svc-1", 100, 10,
                        null, "JIUWEN", "1.0.0", "1.0.0", CARD_JSON);
        }
    }

    /**
     * Fake backend recording interactions and serving canned answers.
     */
    private static class RecordingBackend implements RegistryBackend {
        final List<RegistrationCommand> registered = new ArrayList<>();

        final List<RegistryBackend.BackendInstance> candidates = new ArrayList<>();

        Optional<RegistryBackend.CardSnapshot> card = Optional.empty();

        Optional<RegistryBackend.RouteResolution> resolution = Optional.empty();

        List<RegistryBackend.CardSnapshot> snapshots = List.of();

        @Override
        public String type() {
            return "fake";
        }

        @Override
        public RegisterOutcome register(RegistrationCommand command) {
            registered.add(command);
            return new RegisterOutcome(command.agentId(), command.serviceId(), "i-derived");
        }

        @Override
        public Optional<HeartbeatOutcome> heartbeat(TenantAgentInstanceRef ref) {
            return Optional.empty();
        }

        @Override
        public void deregister(TenantAgentInstanceRef ref) {
            // nothing to release in the fake
        }

        @Override
        public List<BackendInstance> listCandidates(CandidateQuery query) {
            return candidates;
        }

        @Override
        public Optional<CardSnapshot> getCard(TenantCardRef ref) {
            return card;
        }

        @Override
        public CardSnapshotPage listCards(CardPageQuery query) {
            return new CardSnapshotPage(snapshots, null);
        }

        @Override
        public Optional<RouteResolution> resolve(ResolvedRouteRef ref) {
            return resolution;
        }

        @Override
        public void close() {
            // nothing to release in the fake
        }
    }
}
