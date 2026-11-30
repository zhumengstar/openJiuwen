/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSnapshot;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentDynamicState;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.DynamicQueryResult;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.State;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Tests of the composite catalog source (FEAT-062 L2 {@literal §}4.8): merge
 * semantics, monotonic content-stable versions, degradation without
 * exceptions, and the graceful shutdown of both wrapped sources.
 *
 * @since 0.1.4
 */
class CompositeRemoteCatalogSourceTest {
    private final StaticCatalogSource staticSource = mock(StaticCatalogSource.class);

    private final UnifiedRegistryDynamicSource dynamicSource = mock(UnifiedRegistryDynamicSource.class);

    private final CompositeRemoteCatalogSource composite = new CompositeRemoteCatalogSource(staticSource,
            dynamicSource, new CatalogArbiter());

    @Test
    void firstLoadMergesStaticAndDynamicAndAssignsVersionOne() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        RemoteCatalogEntry dynamicEntry = entry("travel-agent", "http://dynamic:9000");
        when(staticSource.entries()).thenReturn(List.of(staticEntry));
        when(dynamicSource.query()).thenReturn(new DynamicQueryResult(true, List.of(
                new AgentDynamicState("travel-agent", State.PRESENT, dynamicEntry))));

        RemoteCatalogSnapshot snapshot = composite.load();

        assertThat(snapshot.version()).isEqualTo(1L);
        assertThat(snapshot.entries()).containsExactlyInAnyOrder(staticEntry, dynamicEntry);
    }

    @Test
    void unchangedContentKeepsTheSnapshotVersionStable() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        AgentDynamicState state = new AgentDynamicState("weather-agent", State.PRESENT,
                entry("weather-agent", "http://dynamic:9000"));
        when(staticSource.entries()).thenReturn(List.of(staticEntry));
        when(dynamicSource.query()).thenReturn(new DynamicQueryResult(true, List.of(state)));

        long first = composite.load().version();
        long second = composite.load().version();

        assertThat(first).isEqualTo(1L);
        assertThat(second).isEqualTo(1L);
    }

    @Test
    void changedContentIncrementsTheSnapshotVersion() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        when(staticSource.entries()).thenReturn(List.of(staticEntry));
        when(dynamicSource.query()).thenReturn(
                new DynamicQueryResult(true, List.of(state("weather-agent", "http://dynamic:9000"))),
                new DynamicQueryResult(true, List.of(state("weather-agent", "http://moved:9001"))));

        long first = composite.load().version();
        long second = composite.load().version();

        assertThat(first).isEqualTo(1L);
        assertThat(second).isEqualTo(2L);
    }

    @Test
    void unavailableDynamicRoundDegradesWithoutException() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        when(staticSource.entries()).thenReturn(List.of(staticEntry));
        when(dynamicSource.query()).thenReturn(new DynamicQueryResult(false, List.of(
                new AgentDynamicState("weather-agent", State.NOT_FOUND, null))));

        RemoteCatalogSnapshot snapshot = composite.load();

        assertThat(snapshot.version()).isEqualTo(1L);
        assertThat(snapshot.entries()).containsExactly(staticEntry);
    }

    @Test
    void absentDynamicSourceKeepsThePureStaticCatalog() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        when(staticSource.entries()).thenReturn(List.of(staticEntry));
        CompositeRemoteCatalogSource pureStatic = new CompositeRemoteCatalogSource(staticSource, null,
                new CatalogArbiter());

        RemoteCatalogSnapshot snapshot = pureStatic.load();

        assertThat(snapshot.version()).isEqualTo(1L);
        assertThat(snapshot.entries()).containsExactly(staticEntry);
        verify(staticSource).entries();
    }

    @Test
    void closeShutsDownBothWrappedSources() {
        composite.close();

        verify(staticSource).close();
        verify(dynamicSource).close();
    }

    @Test
    void closeWithAbsentDynamicSourceOnlyClosesTheStaticSource() {
        CompositeRemoteCatalogSource pureStatic = new CompositeRemoteCatalogSource(staticSource, null,
                new CatalogArbiter());

        pureStatic.close();

        verify(staticSource).close();
    }

    private static AgentDynamicState state(String agentId, String url) {
        return new AgentDynamicState(agentId, State.PRESENT, entry(agentId, url));
    }

    private static RemoteCatalogEntry entry(String agentId, String url) {
        AgentCard card = card(agentId, url);
        return new RemoteCatalogEntry(agentId, card, 300, false,
                List.of(new RemoteInstanceCandidate("i-1", url, 100)), null);
    }

    private static AgentCard card(String name, String endpoint) {
        AgentInterface iface = new AgentInterface("JSONRPC", endpoint, null, "1.0");
        return AgentCard.builder().name(name).description(name).version("1.0")
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(iface)).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }
}
