/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.alibaba.nacos.api.ai.constant.AiConstants;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import com.alibaba.nacos.api.config.listener.Listener;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.CardPageQuery;
import com.openjiuwen.rdc.core.CardPageTokenCodec;
import com.openjiuwen.rdc.core.InstanceIdDeriver;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;
import com.openjiuwen.rdc.core.TenantCardRef;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Nacos backend data-placement verification (FEAT-048 L2 §3.5/§5.3, §7.4):
 * card → AI-service config semantics, instance → endpoint registry, meta
 * dataIds {@code rdc-meta:{tenantId}:{agentId}:{instanceId}} in group
 * {@code OPENJIWEN_RDC_META} with the meta-before-naming write order,
 * subscription-backed local snapshots, and derived identifiers never stored
 * outside the meta payload.
 *
 * @since 0.1.0 (2026)
 */
class NacosBackendDataPlacementTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TENANT = "tenant-a";

    private static final String AGENT = "agent-1";

    private static final String CARD_JSON =
            "{\"name\":\"agent-1\",\"version\":\"2.0.0\",\"description\":\"demo\","
                    + "\"url\":\"http://10.0.0.9:8099/a2a\"}";

    private static final String BASE_INSTANCE =
            InstanceIdDeriver.derive(TENANT, AGENT, "10.0.0.9", 8099, "");

    private InMemoryNacos nacos;

    private RdcMetaConfigStore metaStore;

    private NacosBackendAdapter adapter;

    @BeforeEach
    void setUp() {
        nacos = InMemoryNacos.create();
        NacosNamespaceClients clients = nacos.clients();
        metaStore = new RdcMetaConfigStore(clients, "rdc-meta", "OPENJIWEN_RDC_META");
        adapter = new NacosBackendAdapter(clients, metaStore, new NacosCardConfigPublisher(clients),
                new NacosInstanceNamingRegistrar(clients));
    }

    @Test
    void a1_writes_meta_data_before_naming_registration() throws Exception {
        adapter.register(command());

        InOrder order = inOrder(nacos.configService, nacos.aiService);
        order.verify(nacos.configService).publishConfig(contains("rdc-meta:" + TENANT + ":" + AGENT + ":"),
                eq("OPENJIWEN_RDC_META"), anyString());
        order.verify(nacos.aiService).registerAgentEndpoint(eq(AGENT), anyAgentEndpointBatch());
    }

    @Test
    void a1_places_the_meta_payload_at_the_l2_dataid() {
        adapter.register(command());

        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":" + BASE_INSTANCE);
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":_card");
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":_directory");
    }

    @Test
    void a1_meta_payload_carries_every_routing_fact() throws Exception {
        adapter.register(command());

        JsonNode payload = MAPPER.readTree(nacos.configs.get("rdc-meta:" + TENANT + ":" + AGENT + ":"
                + BASE_INSTANCE));
        assertThat(payload.get("instanceId").asText()).isEqualTo(BASE_INSTANCE);
        assertThat(payload.get("endpointUrl").asText()).isEqualTo("http://10.0.0.9:8099/a2a");
        assertThat(payload.get("address").asText()).isEqualTo("10.0.0.9");
        assertThat(payload.get("port").asInt()).isEqualTo(8099);
        assertThat(payload.get("routeKey").asText()).isEqualTo(BASE_INSTANCE);
        assertThat(payload.get("weight").asInt()).isEqualTo(120);
        assertThat(payload.get("maxConcurrency").asInt()).isEqualTo(7);
        assertThat(payload.get("region").asText()).isEqualTo("cn-east-1");
        assertThat(payload.get("frameworkType").asText()).isEqualTo("JIUWEN");
        assertThat(payload.get("contractVersion").asText()).isEqualTo("1.0.0");
        assertThat(payload.get("capabilityVersion").asText()).isEqualTo("2.0.0");
    }

    @Test
    void a1_releases_the_card_through_the_ai_service_face() throws Exception {
        adapter.register(command());

        ArgumentCaptor<AgentCard> captor = ArgumentCaptor.forClass(AgentCard.class);
        verify(nacos.aiService).releaseAgentCard(captor.capture(),
                eq(AiConstants.A2a.A2A_ENDPOINT_TYPE_SERVICE), eq(true));
        assertThat(captor.getValue().getName()).isEqualTo(AGENT);
        // instance-bound URLs are scrubbed before release
        assertThat(String.valueOf(captor.getValue().getUrl()))
                .contains(NacosCardRouting.NON_ROUTABLE_URL);
        // url-only cards gain one synthesized interface so the server accepts the release
        assertThat(captor.getValue().getSupportedInterfaces()).hasSize(1);
        assertThat(captor.getValue().getSupportedInterfaces().get(0).getUrl())
                .isEqualTo(NacosCardRouting.NON_ROUTABLE_URL);
        assertThat(captor.getValue().getSupportedInterfaces().get(0).getProtocolBinding()).isEqualTo("JSONRPC");
        assertThat(captor.getValue().getSupportedInterfaces().get(0).getProtocolVersion()).isEqualTo("1.0");
    }

    @Test
    void a1_card_snapshot_is_byte_exact() {
        adapter.register(command());

        assertThat(nacos.configs.get("rdc-meta:" + TENANT + ":" + AGENT + ":_card")).isEqualTo(CARD_JSON);
    }

    @Test
    void a1_reregistration_is_idempotent_on_the_derived_identity() {
        RegistryBackend.RegisterOutcome first = adapter.register(command());
        RegistryBackend.RegisterOutcome second = adapter.register(command());

        assertThat(second.instanceId()).isEqualTo(first.instanceId()).isEqualTo(BASE_INSTANCE);
        assertThat(nacos.registeredEndpoints.get(AGENT)).hasSize(2);
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":" + BASE_INSTANCE);
    }

    @Test
    void a1_salt_rederivation_avoids_the_address_collision() {
        // occupy the base id with a different address:port
        metaStore.publishInstanceMeta(new RdcMetaConfigStore.InstanceMeta(TENANT, AGENT, AGENT, AGENT,
                BASE_INSTANCE, "http://10.9.9.9:9999/a2a", "10.9.9.9", 9999, "/a2a", BASE_INSTANCE, 100, 10,
                null, null, "1.0.0", "2.0.0", "2026-10-21T00:00:00Z"));

        RegistryBackend.RegisterOutcome outcome = adapter.register(command());

        String salted = InstanceIdDeriver.derive(TENANT, AGENT, "10.0.0.9", 8099, "1");
        assertThat(outcome.instanceId()).isEqualTo(salted);
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":" + salted);
    }

    @Test
    void a2_heartbeat_answers_from_the_meta_payload() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        assertThat(adapter.heartbeat(new TenantAgentInstanceRef(TENANT, AGENT,
                outcome.instanceId()))).isPresent();
        assertThat(adapter.heartbeat(new TenantAgentInstanceRef(TENANT, AGENT,
                "i-ghost"))).isEmpty();
    }

    @Test
    void a2_heartbeat_goes_absent_when_held_endpoint_is_gone() throws Exception {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        assertThat(adapter.heartbeat(new TenantAgentInstanceRef(TENANT, AGENT,
                outcome.instanceId()))).isPresent();

        // the endpoint disappears server-side (e.g. RDC restart removed the
        // connection-held instances): the meta payload survives, but the
        // heartbeat must answer absent so the runtime re-registers. The push
        // only schedules a scoped re-read (the payload is never trusted), so
        // wait for the re-read to land before judging the guard.
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0"));
        nacos.pushCard(AGENT);

        await(() -> adapter.heartbeat(new TenantAgentInstanceRef(TENANT, AGENT,
                outcome.instanceId())).isEmpty());
    }

    @Test
    void a3_deregisters_naming_then_removes_the_meta_payload() throws Exception {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        String metaId = "rdc-meta:" + TENANT + ":" + AGENT + ":" + outcome.instanceId();

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT,
                outcome.instanceId()));

        InOrder order = inOrder(nacos.aiService, nacos.configService);
        order.verify(nacos.aiService).deregisterAgentEndpoint(eq(AGENT), anyAgentEndpoint());
        order.verify(nacos.configService).removeConfig(eq(metaId), eq("OPENJIWEN_RDC_META"));
        assertThat(nacos.configs).doesNotContainKey(metaId);
        // the card face and directory survive the instance removal
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":_card");
        assertThat(nacos.configs.get("rdc-meta:" + TENANT + ":_directory")).contains(AGENT);
    }

    @Test
    void a3_deregister_carries_the_released_registration_version() throws Exception {
        // the server validates endpoint.version non-blank and keys the removal under
        // agentName::version, so a deregister built from the meta's caller-supplied
        // capabilityVersion (null on minimal A1 commands) would never match
        adapter.register(command());
        Mockito.clearInvocations(nacos.aiService);

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT, BASE_INSTANCE));

        ArgumentCaptor<AgentEndpoint> removed = ArgumentCaptor.forClass(AgentEndpoint.class);
        Mockito.verify(nacos.aiService).deregisterAgentEndpoint(eq(AGENT), removed.capture());
        assertThat(removed.getValue().getVersion()).isEqualTo("2.0.0");
    }

    @Test
    void d1_merges_live_endpoints_with_the_meta_attributes() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        List<RegistryBackend.BackendInstance> rows = adapter.listCandidates(
                new CandidateQuery(TENANT, AGENT, null, null));

        assertThat(rows).hasSize(1);
        RegistryBackend.BackendInstance row = rows.get(0);
        assertThat(row.instanceId()).isEqualTo(outcome.instanceId());
        assertThat(row.serviceId()).isEqualTo(AGENT);
        assertThat(row.routeKey()).isEqualTo(outcome.instanceId());
        assertThat(row.weight()).isEqualTo(120);
        assertThat(row.maxConcurrency()).isEqualTo(7);
        assertThat(row.region()).isEqualTo("cn-east-1");
        assertThat(row.contractVersion()).isEqualTo("1.0.0");
        assertThat(row.capabilityVersion()).isEqualTo("2.0.0");
        assertThat(row.agentName()).isEqualTo(AGENT);
    }

    @Test
    void d1_meta_absent_endpoint_is_not_routed() {
        // a subscribed endpoint without a meta payload is a lagging snapshot
        // of an already-deregistered or ghost-evicted instance: the candidate
        // face must not re-fabricate it with default attributes
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).isEmpty();
    }

    @Test
    void d1_filters_candidates_by_contract_version() {
        adapter.register(command());
        adapter.register(otherContractCommand());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0",
                "http://10.0.0.9:8099/a2a", "http://10.0.0.10:8099/a2a"));

        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, "1.0.0", null))).hasSize(1);
        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).hasSize(2);
    }

    @Test
    void d2_serves_the_byte_exact_card_snapshot() {
        adapter.register(command());

        Optional<RegistryBackend.CardSnapshot> card =
                adapter.getCard(new TenantCardRef(TENANT, AGENT, null));

        assertThat(card).hasValueSatisfying(snapshot -> {
            assertThat(snapshot.agentId()).isEqualTo(AGENT);
            assertThat(snapshot.agentName()).isEqualTo(AGENT);
            assertThat(snapshot.rawJson()).isEqualTo(CARD_JSON);
        });
    }

    @Test
    void d3_keyset_pagination_walks_the_tenant_directory() {
        registerAgents("agent-1", "agent-2", "agent-3");

        RegistryBackend.CardSnapshotPage page1 = adapter.listCards(new CardPageQuery(TENANT, 2, null));
        assertThat(page1.snapshots()).extracting(RegistryBackend.CardSnapshot::agentId)
                .containsExactly("agent-1", "agent-2");
        assertThat(page1.nextToken()).isNotNull();
        String lastAgentId = CardPageTokenCodec.decode(page1.nextToken(), TENANT);
        assertThat(lastAgentId).isEqualTo("agent-2");

        RegistryBackend.CardSnapshotPage page2 =
                adapter.listCards(new CardPageQuery(TENANT, 2, page1.nextToken()));
        assertThat(page2.snapshots()).extracting(RegistryBackend.CardSnapshot::agentId).containsExactly("agent-3");
        assertThat(page2.nextToken()).isNull();
    }

    @Test
    void d4_resolves_the_handle_through_the_meta_payload() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        Optional<RegistryBackend.RouteResolution> resolution = adapter.resolve(
                new RegistryBackend.ResolvedRouteRef(TENANT, AGENT, AGENT, outcome.instanceId(), outcome.instanceId(),
                        "1.0.0", "2.0.0", null));

        assertThat(resolution).hasValueSatisfying(route -> {
            assertThat(route.endpointUrl()).isEqualTo("http://10.0.0.9:8099/a2a");
            assertThat(route.routeKey()).isEqualTo(outcome.instanceId());
            assertThat(route.contractVersion()).isEqualTo("1.0.0");
            assertThat(route.capabilityVersion()).isEqualTo("2.0.0");
        });
    }

    @Test
    void reads_are_served_from_the_write_through_snapshot() throws Exception {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        String metaId = "rdc-meta:" + TENANT + ":" + AGENT + ":" + outcome.instanceId();
        // the derivation scan legitimately probes occupancy before publishing
        Mockito.clearInvocations(nacos.configService);

        assertThat(metaStore.readInstanceMeta(TENANT, AGENT, outcome.instanceId())).isPresent();
        assertThat(metaStore.readInstanceMeta(TENANT, AGENT, outcome.instanceId())).isPresent();
        // the publish already populated the local snapshot — no Nacos round trip
        verify(nacos.configService, never()).getConfig(eq(metaId), anyString(), anyLong());

        // a Nacos push updates the local snapshot without a new read
        Listener listener = nacos.listeners.get(metaId).get(0);
        listener.receiveConfigInfo("{\"weight\":55}");
        assertThat(metaStore.readInstanceMeta(TENANT, AGENT, outcome.instanceId()))
                .hasValueSatisfying(meta -> assertThat(meta.weight()).isEqualTo(55));
    }

    @Test
    void reads_not_in_store_fall_through_to_nacos_then_cache() throws Exception {
        String metaId = "rdc-meta:" + TENANT + ":" + AGENT + ":" + BASE_INSTANCE;
        nacos.configs.put(metaId, MAPPER.writeValueAsString(new RdcMetaConfigStore.InstanceMeta(TENANT, AGENT,
                AGENT, AGENT, BASE_INSTANCE, "http://10.0.0.9:8099/a2a", "10.0.0.9", 8099, "/a2a", BASE_INSTANCE,
                100, 10, null, null, "1.0.0", "2.0.0", "2026-10-21T00:00:00Z")));

        assertThat(metaStore.readInstanceMeta(TENANT, AGENT, BASE_INSTANCE)).isPresent();
        assertThat(metaStore.readInstanceMeta(TENANT, AGENT, BASE_INSTANCE)).isPresent();
        verify(nacos.configService, times(1)).getConfig(eq(metaId), anyString(), anyLong());
        assertThat(nacos.listeners.get(metaId)).isNotEmpty();
    }

    @Test
    void a2_heartbeat_never_writes_to_nacos() throws Exception {
        adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        adapter.heartbeat(new TenantAgentInstanceRef(TENANT, AGENT, BASE_INSTANCE));

        // register published meta + card snapshot + directory — heartbeat adds nothing
        verify(nacos.configService, times(3)).publishConfig(anyString(), anyString(), anyString());
    }

    @Test
    void a1_endpoint_version_tracks_the_released_card_version() throws Exception {
        // the caller omits nothing but sends a stale capabilityVersion; the
        // endpoint face must follow the card version the release face keeps
        adapter.register(new RegistrationCommand(TENANT, AGENT, "10.0.0.9", 8099, "/a2a", AGENT, 120, 7,
                "cn-east-1", "JIUWEN", "1.0.0", "1.0.0", CARD_JSON));

        ArgumentCaptor<Collection<AgentEndpoint>> batch = ArgumentCaptor.forClass(Collection.class);
        verify(nacos.aiService).registerAgentEndpoint(eq(AGENT), batch.capture());
        assertThat(batch.getValue()).hasSize(1);
        assertThat(batch.getValue().iterator().next().getVersion()).isEqualTo("2.0.0");
    }

    @Test
    void a1_multi_instance_registration_reissues_the_full_endpoint_set() throws Exception {
        adapter.register(command());
        adapter.register(otherContractCommand());

        // the second registration re-issues both endpoints in one batch — the
        // connection-held client keeps a single instance slot per service, so
        // per-endpoint registrations would overwrite each other
        ArgumentCaptor<Collection<AgentEndpoint>> batch = ArgumentCaptor.forClass(Collection.class);
        verify(nacos.aiService, times(2)).registerAgentEndpoint(eq(AGENT), batch.capture());
        assertThat(batch.getAllValues().get(1)).hasSize(2);
        verify(nacos.aiService, never()).deregisterAgentEndpoint(eq(AGENT), anyAgentEndpoint());
    }

    @Test
    void a3_multi_instance_deregister_reissues_the_remaining_set() throws Exception {
        RegistryBackend.RegisterOutcome first = adapter.register(command());
        RegistryBackend.RegisterOutcome second = adapter.register(otherContractCommand());

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT, first.instanceId()));

        // one endpoint remains: the remaining set is re-issued, the single
        // deregister is never used (the server would drop the whole slot)
        ArgumentCaptor<Collection<AgentEndpoint>> batch = ArgumentCaptor.forClass(Collection.class);
        verify(nacos.aiService, times(3)).registerAgentEndpoint(eq(AGENT), batch.capture());
        assertThat(batch.getAllValues().get(2)).hasSize(1);
        verify(nacos.aiService, never()).deregisterAgentEndpoint(eq(AGENT), anyAgentEndpoint());

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT, second.instanceId()));

        // the last endpoint leaves: the single deregister drops the slot
        verify(nacos.aiService).deregisterAgentEndpoint(eq(AGENT), anyAgentEndpoint());
    }

    @Test
    void unknown_agents_answer_absent_on_every_face() throws Exception {
        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, "ghost-agent", null, null))).isEmpty();
        assertThat(adapter.getCard(new TenantCardRef(TENANT, "ghost-agent", null)))
                .isEmpty();
        assertThat(adapter.listCards(new CardPageQuery(TENANT, 10, null)).snapshots()).isEmpty();
        assertThat(adapter.resolve(new RegistryBackend.ResolvedRouteRef(TENANT, "ghost-agent", "ghost-agent",
                "i-ghost", "i-ghost", null, null, null))).isEmpty();
        adapter.deregister(new TenantAgentInstanceRef(TENANT, "ghost-agent", "i-ghost"));
        verify(nacos.aiService, never()).deregisterAgentEndpoint(eq("ghost-agent"), anyAgentEndpoint());
    }

    private RegistrationCommand command() {
        return new RegistrationCommand(TENANT, AGENT, "10.0.0.9", 8099, "/a2a", AGENT, 120, 7,
                "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", CARD_JSON);
    }

    private RegistrationCommand otherContractCommand() {
        return new RegistrationCommand(TENANT, AGENT, "10.0.0.10", 8099, "/a2a", AGENT, 120, 7,
                "cn-east-1", "JIUWEN", "2.0.0", "2.0.0", CARD_JSON);
    }

    private void registerAgents(String... agentIds) {
        for (String agentId : agentIds) {
            adapter.register(new RegistrationCommand(TENANT, agentId, "10.0.0.9", 8099, "/a2a", agentId, 100, 10,
                    null, null, "1.0.0", "2.0.0",
                    "{\"name\":\"" + agentId + "\",\"version\":\"2.0.0\",\"description\":\"demo\","
                            + "\"url\":\"http://10.0.0.9:8099/a2a\"}"));
        }
    }

    private static AgentEndpoint anyAgentEndpoint() {
        return Mockito.any();
    }

    private static Collection<AgentEndpoint> anyAgentEndpointBatch() {
        return Mockito.anyCollection();
    }

    /**
     * Waits until the condition holds, retrying on the registrar's asynchronous
     * scoped re-read.
     *
     * @param condition the awaited condition
     * @throws Exception when the waiting is interrupted or the condition never holds
     */
    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        fail("condition did not hold within the await budget");
    }
}
