/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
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
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Row-by-row tests of the entry-level arbitration matrix (FEAT-062 L2
 * {@literal §}4.1): dynamic shadows static, the upgrade window never falls
 * back, 404 falls back, and unavailability serves the cache.
 *
 * @since 0.1.4
 */
class CatalogArbiterMatrixTest {
    private final CatalogArbiter arbiter = new CatalogArbiter();

    @Test
    void absentDynamicSourceKeepsThePureStaticView() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticEntry), null);

        assertThat(merged).containsExactly(staticEntry);
    }

    @Test
    void presentDynamicStateShadowsTheStaticEntry() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        DynamicQueryResult dynamic = result(state("weather-agent", State.PRESENT,
                entry("weather-agent", "http://dynamic:9000")));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticEntry), dynamic);

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).instances().get(0).url()).isEqualTo("http://dynamic:9000");
    }

    @Test
    void upgradeWindowShadowsStaticWithoutFallback() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        DynamicQueryResult dynamic = result(state("weather-agent", State.UPGRADE_WINDOW,
                upgradeEntry("weather-agent", "http://static:8080")));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticEntry), dynamic);

        assertThat(merged).hasSize(1);
        assertThat(merged.get(0).instances()).isEmpty();
    }

    @Test
    void notFoundStateFallsBackToTheStaticEntry() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        DynamicQueryResult dynamic = result(new AgentDynamicState("weather-agent", State.NOT_FOUND, null));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticEntry), dynamic);

        assertThat(merged).containsExactly(staticEntry);
    }

    @Test
    void unavailableRoundServesCachedStatesAndStaticForUnknownAgents() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        RemoteCatalogEntry cachedEntry = entry("cached-agent", "http://cached:9000");
        DynamicQueryResult dynamic = new DynamicQueryResult(false, List.of(
                state("cached-agent", State.PRESENT, cachedEntry),
                new AgentDynamicState("weather-agent", State.NOT_FOUND, null)));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticEntry), dynamic);

        assertThat(byId(merged).get("cached-agent").instances().get(0).url()).isEqualTo("http://cached:9000");
        assertThat(byId(merged).get("weather-agent")).isSameAs(staticEntry);
    }

    @Test
    void unknownAgentStaysAbsentWhenNoSourceKnowsIt() {
        DynamicQueryResult dynamic = result(state("ghost-agent", State.NOT_FOUND, null));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(), dynamic);

        assertThat(merged).isEmpty();
    }

    @Test
    void mixedRoundResolvesEveryAgentByItsOwnMatrixRow() {
        RemoteCatalogEntry staticA = entry("agent-a", "http://static-a:8080");
        RemoteCatalogEntry staticB = entry("agent-b", "http://static-b:8080");
        RemoteCatalogEntry staticC = entry("agent-c", "http://static-c:8080");
        RemoteCatalogEntry dynamicA = entry("agent-a", "http://dynamic-a:9000");
        RemoteCatalogEntry upgradeC = upgradeEntry("agent-c", "http://static-c:8080");
        RemoteCatalogEntry dynamicD = entry("agent-d", "http://dynamic-d:9000");
        DynamicQueryResult dynamic = new DynamicQueryResult(true, List.of(
                state("agent-a", State.PRESENT, dynamicA),
                new AgentDynamicState("agent-b", State.NOT_FOUND, null),
                state("agent-c", State.UPGRADE_WINDOW, upgradeC),
                state("agent-d", State.PRESENT, dynamicD),
                new AgentDynamicState("agent-e", State.NOT_FOUND, null)));

        List<RemoteCatalogEntry> merged = arbiter.merge(List.of(staticA, staticB, staticC), dynamic);

        Map<String, RemoteCatalogEntry> byId = byId(merged);
        assertThat(merged).extracting(RemoteCatalogEntry::agentId)
                .containsExactly("agent-a", "agent-b", "agent-c", "agent-d");
        assertThat(byId.get("agent-a").instances().get(0).url()).isEqualTo("http://dynamic-a:9000");
        assertThat(byId.get("agent-b")).isSameAs(staticB);
        assertThat(byId.get("agent-c").instances()).isEmpty();
        assertThat(byId.get("agent-d").instances().get(0).url()).isEqualTo("http://dynamic-d:9000");
    }

    @Test
    void staticEntriesAreNotMutatedByTheMerge() {
        RemoteCatalogEntry staticEntry = entry("weather-agent", "http://static:8080");
        List<RemoteCatalogEntry> staticEntries = List.of(staticEntry);

        arbiter.merge(staticEntries, result(state("weather-agent", State.PRESENT,
                entry("weather-agent", "http://dynamic:9000"))));

        assertThat(staticEntries).containsExactly(staticEntry);
    }

    private static DynamicQueryResult result(AgentDynamicState... states) {
        return new DynamicQueryResult(true, List.of(states));
    }

    private static AgentDynamicState state(String agentId, State state, RemoteCatalogEntry entry) {
        return new AgentDynamicState(agentId, state, entry);
    }

    private static Map<String, RemoteCatalogEntry> byId(List<RemoteCatalogEntry> entries) {
        return entries.stream().collect(Collectors.toMap(RemoteCatalogEntry::agentId, Function.identity()));
    }

    private static RemoteCatalogEntry entry(String agentId, String url) {
        AgentCard card = card(agentId, url);
        return new RemoteCatalogEntry(agentId, card, 300, false,
                List.of(new RemoteInstanceCandidate("i-1", url, 100)), null);
    }

    private static RemoteCatalogEntry upgradeEntry(String agentId, String url) {
        return new RemoteCatalogEntry(agentId, card(agentId, url), 300, false, List.of(), null);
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
