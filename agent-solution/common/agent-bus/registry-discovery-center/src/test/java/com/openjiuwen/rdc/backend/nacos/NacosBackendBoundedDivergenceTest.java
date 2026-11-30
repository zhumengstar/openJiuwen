/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import com.alibaba.nacos.api.exception.NacosException;
import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.InstanceIdDeriver;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryApiException;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Recorded divergence rows between the nacos and self backends (FEAT-048 L2
 * §3.5「有序下线：无排水宽限」 and §7.2 divergence verification): heartbeat stays
 * write-free but answers absent once the meta payload or its live endpoint is
 * gone (self heals runtimes after an RDC restart), offline is immediate, and
 * the D2 card face is served from the RDC byte-exact snapshot — never from
 * the normalized card model.
 *
 * @since 0.1.0 (2026)
 */
class NacosBackendBoundedDivergenceTest {
    private static final String TENANT = "tenant-a";

    private static final String AGENT = "agent-1";

    private static final String CARD_JSON =
            "{\"name\":\"agent-1\",\"version\":\"2.0.0\",\"description\":\"demo\","
                    + "\"url\":\"http://10.0.0.9:8099/a2a\"}";

    private static final String BASE_INSTANCE =
            InstanceIdDeriver.derive(TENANT, AGENT, "10.0.0.9", 8099, "");

    private InMemoryNacos nacos;

    private NacosBackendAdapter adapter;

    @BeforeEach
    void setUp() {
        nacos = InMemoryNacos.create();
        NacosNamespaceClients clients = nacos.clients();
        adapter = new NacosBackendAdapter(clients, new RdcMetaConfigStore(clients, "rdc-meta",
                "OPENJIWEN_RDC_META"), new NacosCardConfigPublisher(clients),
                new NacosInstanceNamingRegistrar(clients));
    }

    @Test
    void a2_heartbeat_is_an_existence_check_without_freshness_writes() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        int configsBefore = nacos.configs.size();

        Optional<RegistryBackend.HeartbeatOutcome> beat = adapter.heartbeat(
                new TenantAgentInstanceRef(TENANT, AGENT, outcome.instanceId()));

        assertThat(beat).isPresent();
        assertThat(nacos.configs).hasSize(configsBefore);
    }

    @Test
    void a3_offline_is_immediate_without_a_drain_grace_window() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        RegistryBackend.ResolvedRouteRef handle = new RegistryBackend.ResolvedRouteRef(TENANT, AGENT, AGENT,
                outcome.instanceId(), outcome.instanceId(), "1.0.0", "2.0.0", null);

        // while live the handle routes
        assertThat(adapter.resolve(handle)).isPresent();

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT, outcome.instanceId()));

        // no drain grace: the handle stops routing at once (self serves through
        // drainingGraceSeconds — recorded divergence row)
        assertThat(adapter.resolve(handle)).isEmpty();
    }

    @Test
    void d2_serves_the_raw_snapshot_not_the_released_card_model() {
        adapter.register(command());

        Optional<RegistryBackend.CardSnapshot> card = adapter.getCard(
                new com.openjiuwen.rdc.core.TenantCardRef(TENANT, AGENT, null));

        // the released AgentCard model scrubs the instance-bound url; the
        // unified face still echoes the submitted rawJson verbatim
        assertThat(nacos.releasedCards).hasSize(1);
        assertThat(String.valueOf(nacos.releasedCards.get(0).getUrl()))
                .contains(NacosCardRouting.NON_ROUTABLE_URL);
        assertThat(card.orElseThrow().rawJson()).isEqualTo(CARD_JSON);
    }

    @Test
    void d4_ghost_guard_stops_routing_when_instance_is_gone() throws Exception {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        RegistryBackend.ResolvedRouteRef handle = new RegistryBackend.ResolvedRouteRef(TENANT, AGENT, AGENT,
                outcome.instanceId(), outcome.instanceId(), "1.0.0", "2.0.0", null);
        assertThat(adapter.resolve(handle)).isPresent();

        // the endpoint disappears server-side (connection dropped): the
        // pushed SERVICE view no longer carries it, while the meta payload
        // survives — the handle must stop routing. The push only schedules a
        // scoped re-read (the payload is never trusted), so wait for the
        // re-read to land before judging the guard.
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0"));
        nacos.pushCard(AGENT);

        await(() -> adapter.resolve(handle).isEmpty());
    }

    @Test
    void d4_resolves_a_fresh_local_accept_until_the_snapshot_speaks() throws Exception {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        RegistryBackend.ResolvedRouteRef handle = new RegistryBackend.ResolvedRouteRef(TENANT, AGENT, AGENT,
                outcome.instanceId(), outcome.instanceId(), "1.0.0", "2.0.0", null);

        // the registration RPC succeeded but the subscription snapshot has not
        // spoken yet: the handle must route — the D1 candidate face already
        // lists the same endpoint, and a 404 here is the observed regression
        // where a fresh identity stayed uncallable for two discovery TTLs
        assertThat(adapter.resolve(handle)).isPresent();

        // the snapshot speaks and does not carry the endpoint (server-side
        // eviction before any push confirmed the registration): the guard
        // reverts to the pure subscription truth and stops routing
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0"));
        nacos.pushCard(AGENT);

        await(() -> adapter.resolve(handle).isEmpty());
    }

    @Test
    void a1_naming_failure_compensates_the_meta_write() throws Exception {
        doThrow(new NacosException(NacosException.SERVER_ERROR, "naming down"))
                .when(nacos.aiService).registerAgentEndpoint(anyString(), Mockito.anyCollection());

        assertThatThrownBy(() -> adapter.register(command()))
                .isInstanceOfSatisfying(RegistryApiException.class,
                        ex -> assertThat(ex.code()).isEqualTo(RegistryApiException.Code.BACKEND_UNAVAILABLE));

        assertThat(nacos.configs).doesNotContainKey(
                "rdc-meta:" + TENANT + ":" + AGENT + ":" + BASE_INSTANCE);
        // agent-level card placement survives (a card-only agent is legal)
        assertThat(nacos.configs).containsKey("rdc-meta:" + TENANT + ":" + AGENT + ":_card");
    }

    @Test
    void d1_meta_missing_endpoint_is_not_routed_as_a_candidate() {
        // a subscribed endpoint whose meta payload is gone (deregistered or
        // ghost-evicted while the subscription snapshot still carries it) is
        // not re-fabricated into a routable candidate — the same rule the
        // resolve face enforces
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));

        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).isEmpty();
    }

    @Test
    void d1_deregistered_instance_is_absent_even_when_subscription_lags() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).hasSize(1);

        adapter.deregister(new TenantAgentInstanceRef(TENANT, AGENT, outcome.instanceId()));
        // the subscription snapshot still carries the old endpoint while the
        // meta payload is already removed: D1 must converge to empty, keeping
        // the card face readable (Feature FEAT-062 §4.1 #5)
        assertThat(nacos.discoverableCards).containsKey(AGENT);
        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).isEmpty();
        assertThat(adapter.getCard(new com.openjiuwen.rdc.core.TenantCardRef(TENANT, AGENT, null))).isPresent();
    }

    private RegistrationCommand command() {
        return new RegistrationCommand(TENANT, AGENT, "10.0.0.9", 8099, "/a2a", AGENT, 120, 7,
                "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", CARD_JSON);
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
