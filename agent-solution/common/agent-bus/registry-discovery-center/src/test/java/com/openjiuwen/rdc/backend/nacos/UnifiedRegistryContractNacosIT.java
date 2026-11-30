/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.rdc.core.AgentListPage;
import com.openjiuwen.rdc.core.CandidatePage;
import com.openjiuwen.rdc.core.CardObject;
import com.openjiuwen.rdc.core.DefaultRegistryFacade;
import com.openjiuwen.rdc.core.HeartbeatPolicy;
import com.openjiuwen.rdc.core.RegistrationPathGuard;
import com.openjiuwen.rdc.core.RegistryFacade;
import com.openjiuwen.rdc.core.ResolveResult;
import com.openjiuwen.rdc.core.RouteHandleIssuer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.Set;

/**
 * Unified registry contract suite bound to the nacos backend (FEAT-048 L2
 * §7.4「同一契约套件双后端绑定」): walks the A1 → A2 → D1 → D2 → D3 → D4 → A3
 * journey against a real Nacos 3.2.4 cluster.
 *
 * <p>Runs only when a live cluster is provisioned
 * ({@code RDC_NACOS_SERVER_ADDR} present, optional
 * {@code RDC_NACOS_USERNAME} / {@code RDC_NACOS_PASSWORD} /
 * {@code RDC_NACOS_TENANT} — the tenant names an existing namespace,
 * default {@code public}); otherwise the suite is skipped and the contract
 * is covered by {@link NacosBackendDataPlacementTest}.
 *
 * @since 0.1.0 (2026)
 */
@EnabledIfEnvironmentVariable(named = "RDC_NACOS_SERVER_ADDR", matches = ".+")
class UnifiedRegistryContractNacosIT {
    private static final String TENANT =
            System.getenv().getOrDefault("RDC_NACOS_TENANT", "public");

    private static NacosNamespaceClients clients;

    private static RegistryFacade facade;

    private static String agentId;

    @BeforeAll
    static void bootBackend() {
        NacosBackendProperties properties = new NacosBackendProperties();
        properties.setServerAddr(System.getenv("RDC_NACOS_SERVER_ADDR"));
        properties.setUsername(System.getenv().getOrDefault("RDC_NACOS_USERNAME", ""));
        properties.setPassword(System.getenv().getOrDefault("RDC_NACOS_PASSWORD", ""));
        NacosBackendCapabilityGate.ResolvedNacosConfig resolved = NacosBackendCapabilityGate.verify(properties);
        clients = NacosNamespaceClients.sdk(resolved.serverAddr(), resolved.username(), resolved.password(),
                resolved.namespaceMapper(), properties.isRequireAiCapability());
        RdcMetaConfigStore metaStore = new RdcMetaConfigStore(clients,
                properties.getMeta().getDataIdPrefix(), properties.getMeta().getGroup());
        NacosBackendAdapter backend = new NacosBackendAdapter(clients, metaStore,
                new NacosCardConfigPublisher(clients), new NacosInstanceNamingRegistrar(clients));
        facade = new DefaultRegistryFacade(backend, new RegistrationPathGuard(Set.of("push")),
                new HeartbeatPolicy(10, 30), new RouteHandleIssuer("nacos-integration-test-secret-0001"));
        agentId = "agent-it-" + Long.toHexString(System.currentTimeMillis());
    }

    @AfterAll
    static void releaseClients() {
        if (clients instanceof NacosNamespaceClients.SdkNamespaceClients sdk) {
            sdk.close();
        }
    }

    @Test
    void walks_the_unified_registration_and_discovery_journey() throws Exception {
        String cardJson = "{\"name\":\"" + agentId + "\",\"version\":\"1.0.0\","
                + "\"description\":\"contract IT\",\"url\":\"http://10.0.0.99:8099/a2a\"}";
        try {
            // A1
            var registered = facade.register(new com.openjiuwen.rdc.core.RegistrationCommand(TENANT, agentId,
                    "127.0.0.1", 18099, "/a2a", agentId, 100, 10, null, "JIUWEN", "1.0.0", "1.0.0", cardJson));
            assertThat(registered.instanceId()).startsWith("i-");

            // A2
            assertThat(facade.heartbeat(new com.openjiuwen.rdc.core.TenantAgentInstanceRef(TENANT, agentId,
                    registered.instanceId())).instanceId()).isEqualTo(registered.instanceId());

            // D1 — the live endpoint view converges once the server materializes it
            CandidatePage candidates = pollCandidates(registered.instanceId());
            assertThat(candidates.instances()).isNotEmpty();
            String handle = candidates.instances().get(0).routeHandle();
            assertThat(handle).startsWith("rh1:");

            // D2
            CardObject card = facade.getCard(new com.openjiuwen.rdc.core.TenantCardRef(TENANT, agentId, null));
            assertThat(card.name()).isEqualTo(agentId);

            // D3
            AgentListPage page = facade.listCards(new com.openjiuwen.rdc.core.CardPageQuery(TENANT, 50, null));
            assertThat(page.agents()).anyMatch(item -> item.agentId().equals(agentId));

            // D4
            ResolveResult resolved = facade.resolve(TENANT, handle);
            assertThat(resolved.endpointUrl()).isEqualTo("http://127.0.0.1:18099/a2a");
            assertThat(resolved.instanceId()).isEqualTo(registered.instanceId());
        } finally {
            // A3 — idempotent ordered offline
            facade.deregister(new com.openjiuwen.rdc.core.TenantAgentInstanceRef(TENANT, agentId,
                    com.openjiuwen.rdc.core.InstanceIdDeriver.derive(TENANT, agentId, "127.0.0.1", 18099, "")));
        }
        // no drain grace: the candidates converge to an empty page
        assertThat(awaitCandidatesEmpty().instances()).isEmpty();
    }

    private CandidatePage pollCandidates(String expectedInstanceId) throws InterruptedException {
        CandidatePage page = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            page = facade.listCandidates(new com.openjiuwen.rdc.core.CandidateQuery(TENANT, agentId, null, null));
            boolean found = page.instances().stream()
                    .anyMatch(entry -> expectedInstanceId.equals(entry.instanceId()));
            if (found || attempt == 19) {
                break;
            }
            Thread.sleep(500);
        }
        return page;
    }

    private CandidatePage awaitCandidatesEmpty() throws InterruptedException {
        CandidatePage page = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            page = facade.listCandidates(new com.openjiuwen.rdc.core.CandidateQuery(TENANT, agentId, null, null));
            if (page.instances().isEmpty()) {
                break;
            }
            Thread.sleep(500);
        }
        return page;
    }
}
