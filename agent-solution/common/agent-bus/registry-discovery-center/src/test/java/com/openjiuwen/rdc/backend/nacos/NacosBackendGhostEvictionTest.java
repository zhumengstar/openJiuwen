/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.InstanceIdDeriver;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Ghost eviction over the nacos backend: an instance that stops heartbeating
 * is evicted from Nacos once its in-memory freshness entry lapses (naming
 * endpoint and meta payload removed together), a heartbeat renewal keeps it
 * alive, the freshness table is not persisted across an RDC restart (no entry,
 * no eviction — the conservative direction that pairs with the heartbeat ghost
 * guard), and an explicit A3 deregister drops the entry so the sweeper never
 * revisits it.
 *
 * @since 0.1.0 (2026)
 */
class NacosBackendGhostEvictionTest {
    private static final String TENANT = "tenant-a";

    private static final String AGENT = "agent-1";

    private static final String CARD_JSON =
            "{\"name\":\"agent-1\",\"version\":\"2.0.0\",\"description\":\"demo\","
                    + "\"url\":\"http://10.0.0.9:8099/a2a\"}";

    private static final String BASE_INSTANCE =
            InstanceIdDeriver.derive(TENANT, AGENT, "10.0.0.9", 8099, "");

    private static final String INSTANCE_META_ID = "rdc-meta:" + TENANT + ":" + AGENT + ":" + BASE_INSTANCE;

    private InMemoryNacos nacos;

    private NacosBackendAdapter adapter;

    @BeforeEach
    void setUp() {
        nacos = InMemoryNacos.create();
        // TTL zero = evict on the very next sweep; a non-positive sweep
        // interval disables the background sweeper so tests drive the seam.
        adapter = adapter(0L, -1);
    }

    @Test
    void ghost_is_evicted_after_ttl_silence() {
        RegistryBackend.RegisterOutcome outcome = adapter.register(command());
        assertThat(nacos.liveAddresses(AGENT)).containsExactly("10.0.0.9:8099");
        assertThat(nacos.configs).containsKey(INSTANCE_META_ID);

        adapter.sweepExpiredInstances();

        // naming endpoint and meta payload removed together: D1 candidates
        // stop returning the dead instance
        assertThat(nacos.liveAddresses(AGENT)).isEmpty();
        assertThat(nacos.configs).doesNotContainKey(INSTANCE_META_ID);
        assertThat(adapter.listCandidates(new CandidateQuery(TENANT, AGENT, null, null))).isEmpty();
        assertThat(adapter.heartbeat(ref(outcome.instanceId()))).isEmpty();
    }

    @Test
    void heartbeat_renewal_keeps_instance_alive_past_the_ttl() throws Exception {
        nacos.markLive(InMemoryNacos.serviceCard(AGENT, "2.0.0", "1.0.0", "http://10.0.0.9:8099/a2a"));
        NacosBackendAdapter shortTtl = adapter(200L, -1);
        RegistryBackend.RegisterOutcome outcome = shortTtl.register(command());
        TenantAgentInstanceRef instanceRef = ref(outcome.instanceId());

        Thread.sleep(120L);
        assertThat(shortTtl.heartbeat(instanceRef)).isPresent();
        Thread.sleep(120L);
        shortTtl.sweepExpiredInstances();
        assertThat(nacos.liveAddresses(AGENT)).containsExactly("10.0.0.9:8099");

        // silence beyond the TTL after the last renewal: the next sweep evicts
        Thread.sleep(250L);
        shortTtl.sweepExpiredInstances();
        assertThat(nacos.liveAddresses(AGENT)).isEmpty();
        assertThat(nacos.configs).doesNotContainKey(INSTANCE_META_ID);
    }

    @Test
    void freshness_table_is_not_persisted_across_a_restart() {
        adapter(3_600_000L, -1).register(command());
        NacosBackendAdapter restarted = adapter(0L, -1);

        // the restarted adapter has never seen a freshness signal for the
        // instance: no entry, no eviction (the ghost guard on the heartbeat
        // and resolve faces covers the opposite orphan shape)
        restarted.sweepExpiredInstances();

        assertThat(nacos.liveAddresses(AGENT)).containsExactly("10.0.0.9:8099");
        assertThat(nacos.configs).containsKey(INSTANCE_META_ID);
    }

    @Test
    void explicit_deregister_drops_the_freshness_entry() {
        adapter.register(command());

        adapter.deregister(ref(BASE_INSTANCE));

        assertThat(nacos.liveAddresses(AGENT)).isEmpty();
        assertThat(nacos.configs).doesNotContainKey(INSTANCE_META_ID);

        // the sweeper has nothing left to evict for this instance
        adapter.sweepExpiredInstances();
        assertThat(nacos.liveAddresses(AGENT)).isEmpty();
    }

    private NacosBackendAdapter adapter(long heartbeatTtlMillis, long sweepIntervalMillis) {
        NacosNamespaceClients clients = nacos.clients();
        return new NacosBackendAdapter(clients, new RdcMetaConfigStore(clients, "rdc-meta",
                "OPENJIWEN_RDC_META"), new NacosCardConfigPublisher(clients),
                new NacosInstanceNamingRegistrar(clients), heartbeatTtlMillis, sweepIntervalMillis);
    }

    private TenantAgentInstanceRef ref(String instanceId) {
        return new TenantAgentInstanceRef(TENANT, AGENT, instanceId);
    }

    private RegistrationCommand command() {
        return new RegistrationCommand(TENANT, AGENT, "10.0.0.9", 8099, "/a2a", AGENT, 120, 7,
                "cn-east-1", "JIUWEN", "1.0.0", "2.0.0", CARD_JSON);
    }
}
