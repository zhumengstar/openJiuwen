/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.alibaba.nacos.api.exception.NacosException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.URI;
import java.util.function.BooleanSupplier;

/**
 * Read-face visibility and scoped-subscription isolation of the nacos
 * instance registrar: an accepted registration is immediately visible without
 * waiting for the subscription push (online ≤ discovery TTL, Feature FEAT-062
 * §5.1.2), a removed registration leaves the read face even when the
 * subscription snapshot still carries the endpoint, and a card push never
 * overwrites the local snapshot directly — the listener re-reads through its
 * own tenant-scoped client (Nacos 3.2.4 pushes carry no namespace, so the
 * payload of a same-name foreign-tenant agent would otherwise pollute the
 * scoped key).
 *
 * @since 0.1.3 (2026)
 */
class NacosInstanceNamingRegistrarVisibilityTest {
    private static final String TENANT = "tenant-a";

    private static final String AGENT = "travel-trip";

    private static final String OWN_URL = "http://10.0.0.9:8099/a2a";

    private static final String FOREIGN_URL = "http://10.9.9.9:9099/a2a";

    private InMemoryNacos nacos;

    private NacosInstanceNamingRegistrar registrar;

    @BeforeEach
    void setUp() {
        nacos = InMemoryNacos.create();
        registrar = new NacosInstanceNamingRegistrar(nacos.clients());
    }

    @AfterEach
    void tearDown() {
        registrar.shutdown();
    }

    @Test
    void accepted_registration_is_immediately_visible_without_a_push() {
        registrar.register(TENANT, AGENT, spec(OWN_URL));
        // no markLive, no push: the subscription snapshot never carried the
        // endpoint, the accepted registration alone must surface it
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT))
                .extracting(NacosInstanceNamingRegistrar.LiveEndpoint::url)
                .containsExactly(OWN_URL);
    }

    @Test
    void removed_registration_is_not_served_from_the_local_face() {
        registrar.register(TENANT, AGENT, spec(OWN_URL));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT)).hasSize(1);

        registrar.deregister(TENANT, AGENT, spec(OWN_URL));

        // the local read face no longer serves the removed registration, and
        // the subscription snapshot (which never carried it here) must not be
        // re-created from stale local state
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT)).isEmpty();
    }

    @Test
    void foreign_payload_push_never_overwrites_the_scoped_snapshot() throws Exception {
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", OWN_URL));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT))
                .extracting(NacosInstanceNamingRegistrar.LiveEndpoint::url)
                .containsExactly(OWN_URL);
        // a same-name foreign-tenant agent pushes its card to this listener:
        // the payload carries the foreign URL and must not win
        nacos.pushCard(AGENT, InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", FOREIGN_URL));
        await(() -> registrar.listRoutableEndpoints(TENANT, AGENT).stream()
                .allMatch(endpoint -> OWN_URL.equals(endpoint.url())));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT))
                .extracting(NacosInstanceNamingRegistrar.LiveEndpoint::url)
                .containsExactly(OWN_URL);
    }

    @Test
    void scoped_reload_follows_the_deletion_of_the_card() throws Exception {
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", OWN_URL));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT)).hasSize(1);

        nacos.discoverableCards.remove(AGENT);
        nacos.pushCard(AGENT, InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", FOREIGN_URL));

        await(() -> registrar.listRoutableEndpoints(TENANT, AGENT).isEmpty());
    }

    @Test
    void failed_scoped_reload_keeps_the_previous_snapshot() throws Exception {
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", OWN_URL));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT)).hasSize(1);
        Mockito.doThrow(new NacosException(NacosException.SERVER_ERROR, "nacos down"))
                .when(nacos.aiService).getAgentCard(Mockito.anyString());
        try {
            nacos.pushCard(AGENT, InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", FOREIGN_URL));
            Mockito.verify(nacos.aiService, Mockito.timeout(3000L)).getAgentCard(AGENT);
        } finally {
            Mockito.doAnswer(invocation -> nacos.discoverableCards.get(invocation.getArgument(0)))
                    .when(nacos.aiService).getAgentCard(Mockito.anyString());
        }
        // the failed reload kept the previous snapshot; the next push aligns
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "3.0.0", "1.0.0", OWN_URL));
        nacos.pushCard(AGENT);
        await(() -> registrar.listRoutableEndpoints(TENANT, AGENT).stream()
                .allMatch(endpoint -> OWN_URL.equals(endpoint.url())));
        assertThat(registrar.listRoutableEndpoints(TENANT, AGENT)).hasSize(1);
    }

    private NacosInstanceNamingRegistrar.EndpointSpec spec(String url) {
        URI uri = URI.create(url);
        return new NacosInstanceNamingRegistrar.EndpointSpec(TENANT, uri.getHost(), uri.getPort(),
                uri.getRawPath(), "2.0.0", "1.0.0");
    }

    /**
     * Waits until the condition holds, retrying on the reload executor's
     * asynchronous completion.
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
