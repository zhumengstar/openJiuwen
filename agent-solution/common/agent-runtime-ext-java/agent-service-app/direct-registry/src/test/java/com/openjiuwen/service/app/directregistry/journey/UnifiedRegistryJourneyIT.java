/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.journey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSnapshot;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.directregistry.catalog.CallAddressPolicy;
import com.openjiuwen.service.app.directregistry.catalog.CatalogArbiter;
import com.openjiuwen.service.app.directregistry.catalog.CompositeRemoteCatalogSource;
import com.openjiuwen.service.app.directregistry.catalog.StaticCatalogSource;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentDynamicState;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentListItem;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CandidatesResponse;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CardObject;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CandidateItem;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.DynamicQueryResult;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.State;
import com.openjiuwen.service.app.directregistry.config.RegistryProperties;
import com.openjiuwen.service.app.directregistry.registration.InstanceRegistrationWorker;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.RegistrationCommand;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.RegistrationResponse;
import com.openjiuwen.service.app.hosting.InstanceCatalog;
import com.openjiuwen.service.app.hosting.InstanceDescriptor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * End-to-end journey verification of the FEAT-062/FEAT-048 unified registry
 * against a live RDC process (062 L2 §7.2 scenario table, row by row). Every
 * traveller is a real extension client component — the registration worker,
 * the unified-registry dynamic source, the static source, and the arbiter —
 * with no registry SDK and no mocked server faces.
 *
 * <p>Runs only when {@code RDC_JOURNEY_BASE_URL} points at a live RDC (self
 * backend, e.g. {@code http://localhost:8092}); the bearer token defaults to
 * the documented dev value and can be overridden with
 * {@code RDC_JOURNEY_TOKEN}. Each run uses a unique tenant, so reruns never
 * observe leftovers of a previous run.</p>
 *
 * <p>Rows driven here directly: static fallback, dynamic first pull, hosted
 * multi-instance publish, byte-exact card registration, weighted candidates
 * and scale-in, graceful offline without mis-deletion, heartbeat-404
 * self-healing, resolve and declared call-address policies, dynamic shadowing
 * plus the upgrade window, unknown-target absence, service-outage degradation
 * inside the snapshot, registration startup fail-fast, and the crash-removal
 * window. Rows whose semantics live inside the runtime call path (failover
 * switching, weighted distribution, first-event pinning, zero-D4 on stable
 * handles, orthogonal client switches) keep their dedicated runtime/ext suites
 * and are cited in the §7.2 evidence mapping instead of being re-driven.</p>
 *
 * @since 0.1.4
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "RDC_JOURNEY_BASE_URL", matches = ".+")
class UnifiedRegistryJourneyIT {
    private static final long AWAIT_POLL_MS = 500L;

    private static final long AWAIT_DEADLINE_NANOS = 45_000_000_000L;

    private static final String ADDRESS = "127.0.0.1";

    private static final String RUN = Long.toString(Math.abs(System.nanoTime()) % 1_000_000L, 36);

    private static final String TENANT = "journey-tenant-" + RUN;

    private final String baseUrl = trailingSlashStripped(System.getenv("RDC_JOURNEY_BASE_URL"));

    private final String token = System.getenv().getOrDefault("RDC_JOURNEY_TOKEN", "local-dev-token");

    private final RestClient restClient = RestClient.create();

    private final UnifiedRegistryRegistrationClient registrationClient = registrationClient(baseUrl);

    private final List<InstanceRegistrationWorker> workers = new CopyOnWriteArrayList<>();

    private final List<String[]> rawRegistrations = new CopyOnWriteArrayList<>();

    @BeforeAll
    void reachTheLiveRegistry() {
        // Any connection failure here fails the suite before the journey starts.
        rawGet(agentsUrl());
    }

    @AfterAll
    void deregisterEverythingThisRunCreated() {
        for (InstanceRegistrationWorker worker : workers) {
            worker.stop();
        }
        for (String[] registration : rawRegistrations) {
            registrationClient.deregister(registration[0], registration[1]);
        }
    }

    @Test
    @Order(10)
    void staticFallbackServesBeforeAnyDynamicRegistration() {
        try (WellKnownStub stub = new WellKnownStub(agent("st"))) {
            StaticCatalogSource staticSource = new StaticCatalogSource(staticProperties(agent("st"), stub.base()));
            UnifiedRegistryDynamicSource dynamicSource =
                    new UnifiedRegistryDynamicSource(properties(baseUrl), CallAddressPolicy.RESOLVE,
                            properties(baseUrl).getToken());
            CompositeRemoteCatalogSource composite =
                    new CompositeRemoteCatalogSource(staticSource, dynamicSource, new CatalogArbiter());
            try {
                // Row 2: the dynamic first pull answers even on an empty tenant — it never gates readiness.
                DynamicQueryResult firstPull = dynamicSource.query();
                assertThat(firstPull.available()).isTrue();
                assertThat(firstPull.states()).isEmpty();

                // Row 1: the static entry is the baseline catalog before any dynamic value exists.
                RemoteCatalogSnapshot first = composite.load();
                assertThat(first.version()).isEqualTo(1L);
                assertThat(first.entries()).hasSize(1);
                assertThat(first.entries().get(0).agentId()).isEqualTo(agent("st"));
                assertThat(first.entries().get(0).instances()).hasSize(1);
                assertThat(first.entries().get(0).instances().get(0).url())
                        .isEqualTo(stub.base() + "/a2a");

                // Row 2: content-stable snapshots keep their version (nothing to re-apply downstream).
                RemoteCatalogSnapshot second = composite.load();
                assertThat(second.version()).isEqualTo(first.version());
            } finally {
                composite.close();
            }
        }
    }

    @Test
    @Order(20)
    void hostedMultiInstancePublishesIndependentAgents() throws InterruptedException {
        InstanceDescriptor first = new InstanceDescriptor(agent("h1"), "/a2a/agents/" + agent("h1"),
                card(agent("h1"), "http://127.0.0.1:18081/a2a/agents/" + agent("h1"), "1.0.0"));
        InstanceDescriptor second = new InstanceDescriptor(agent("h2"), "/a2a/agents/" + agent("h2"),
                card(agent("h2"), "http://127.0.0.1:18081/a2a/agents/" + agent("h2"), "1.0.0"));
        InstanceRegistrationWorker worker = worker(List.of(first, second), 18081);
        try {
            worker.start();

            // Row 18: every hosted instance is an independent agentId with its own endpoint path.
            await("hosted instance '" + agent("h1") + "' to become a candidate",
                    () -> !instanceIds(agent("h1")).isEmpty());
            await("hosted instance '" + agent("h2") + "' to become a candidate",
                    () -> !instanceIds(agent("h2")).isEmpty());
            assertThat(instanceIds(agent("h1"))).hasSize(1);
            assertThat(instanceIds(agent("h2"))).hasSize(1);
            assertThat(instanceIds(agent("h1")).get(0)).isNotEqualTo(instanceIds(agent("h2")).get(0));

            List<String> listedAgentIds = listedAgents().stream()
                    .map(AgentListItem::agentId)
                    .collect(Collectors.toList());
            assertThat(listedAgentIds).contains(agent("h1"), agent("h2"));
        } finally {
            worker.stop();
        }
        await("both hosted agents to leave the candidates after A3", () ->
                instanceIds(agent("h1")).isEmpty() && instanceIds(agent("h2")).isEmpty());
    }

    @Test
    @Order(30)
    void standardAgentCardRegisteredByteExact() throws InterruptedException {
        AgentCard card = card(agent("std"), "http://127.0.0.1:18083/a2a", "1.0.0");
        InstanceRegistrationWorker worker = worker(
                List.of(new InstanceDescriptor(agent("std"), "/a2a", card)), 18083);
        try {
            worker.start();

            await("the standard agent to become a candidate", () -> !instanceIds(agent("std")).isEmpty());

            // Row 19: the served card snapshot is the exact JSON the worker submitted, name equal
            // to the agentId.
            CardObject served = parseJson(rawGet(cardUrl(agent("std"))), CardObject.class);
            assertThat(served.name()).isEqualTo(agent("std"));
            assertThat(served.rawJson()).isEqualTo(toJson(card));
        } finally {
            worker.stop();
        }
        await("the standard agent to leave the candidates after A3", () -> instanceIds(agent("std")).isEmpty());
    }

    @Test
    @Order(40)
    void weightedCandidatesCarryConfiguredWeights() throws InterruptedException {
        RegistrationResponse first = registerRaw(agent("w"), 18091, 30);
        RegistrationResponse second = registerRaw(agent("w"), 18092, 10);
        RegistrationResponse zeroWeight = registerRaw(agent("w"), 18093, 0);
        try {
            await("all three weighted candidates", () -> instanceIds(agent("w")).size() >= 3);

            // Row 6: D1 publishes the routing weights as registered. A zero weight is normalized
            // server-side to the default 100 (positiveOr), which expresses equal weight through
            // uniform weights — the per-candidate equal-weight selection itself is the runtime
            // selector's contract (WeightedRandomCandidateSelectorTest).
            List<Integer> weights = candidates(agent("w")).instances().stream()
                    .map(CandidateItem::weight)
                    .sorted()
                    .collect(Collectors.toList());
            assertThat(weights).containsExactly(10, 30, 100);

            // Row 5 (scale-in face): removing one instance leaves the other two candidates intact.
            registrationClient.deregister(agent("w"), zeroWeight.instanceId());
            await("the scale-in to drop the zero-weight candidate", () -> instanceIds(agent("w")).size() == 2);
            assertThat(instanceIds(agent("w"))).containsExactlyInAnyOrder(first.instanceId(), second.instanceId());
        } finally {
            registrationClient.deregister(agent("w"), first.instanceId());
            registrationClient.deregister(agent("w"), second.instanceId());
        }
    }

    @Test
    @Order(50)
    void gracefulOfflineRemovesOnlyTheStoppedInstance() throws InterruptedException {
        InstanceRegistrationWorker stopping = worker(
                List.of(new InstanceDescriptor(agent("sc"), "/a2a",
                        card(agent("sc"), "http://127.0.0.1:18084/a2a", "1.0.0"))), 18084);
        InstanceRegistrationWorker surviving = worker(
                List.of(new InstanceDescriptor(agent("sc"), "/a2a",
                        card(agent("sc"), "http://127.0.0.1:18086/a2a", "1.0.0"))), 18086);
        try {
            stopping.start();
            surviving.start();
            await("both scale instances", () -> instanceIds(agent("sc")).size() >= 2);
            List<String> before = instanceIds(agent("sc"));
            assertThat(before).hasSize(2);

            // Row 10: A3 of the stopped process removes exactly its own instance within the TTL
            // budget...
            stopping.stop();
            await("the stopped instance to leave the candidates", () -> instanceIds(agent("sc")).size() == 1);

            // ...and row 21: the other instance of the same agentId keeps its identity untouched.
            List<String> after = instanceIds(agent("sc"));
            assertThat(after).hasSize(1);
            assertThat(before).containsAll(after);
        } finally {
            surviving.stop();
        }
        await("the surviving instance to leave after its own A3", () -> instanceIds(agent("sc")).isEmpty());
    }

    @Test
    @Order(60)
    void heartbeatGoneSelfHealsWithTheSameInstanceIdentity() throws InterruptedException {
        InstanceRegistrationWorker worker = worker(
                List.of(new InstanceDescriptor(agent("sh"), "/a2a",
                        card(agent("sh"), "http://127.0.0.1:18085/a2a", "1.0.0"))), 18085);
        try {
            worker.start();
            await("the self-heal agent to become a candidate", () -> !instanceIds(agent("sh")).isEmpty());
            String originalInstanceId = instanceIds(agent("sh")).get(0);

            // Row 20: a server-side removal (A3 behind the worker's back) turns the next heartbeat
            // into a 404, which self-heals by re-running A1 without any false liveness in between.
            registrationClient.deregister(agent("sh"), originalInstanceId);
            await("the phantom instance to disappear before the self-heal",
                    () -> instanceIds(agent("sh")).isEmpty());

            // The re-registration derives the same instance identity for the same address/port.
            await("the self-healed instance to come back", () -> !instanceIds(agent("sh")).isEmpty());
            assertThat(instanceIds(agent("sh"))).containsExactly(originalInstanceId);
        } finally {
            worker.stop();
        }
        await("the self-heal agent to leave the candidates after A3", () -> instanceIds(agent("sh")).isEmpty());
    }

    @Test
    @Order(70)
    void resolvePolicyBindsThePhysicalInstanceEndpoints() throws InterruptedException {
        RegistrationResponse first = registerRaw(agent("rp"), 18087, 100);
        RegistrationResponse second = registerRaw(agent("rp"), 18088, 100);
        UnifiedRegistryDynamicSource dynamicSource =
                new UnifiedRegistryDynamicSource(properties(baseUrl), CallAddressPolicy.RESOLVE,
                        properties(baseUrl).getToken());
        try {
            await("both resolve-policy candidates", () -> {
                DynamicQueryResult result = dynamicSource.query();
                return result.available() && stateOf(result, agent("rp"))
                        .map(state -> state.entry() != null && state.entry().instances().size() == 2)
                        .orElse(false);
            });

            // Row 8: direct-mode candidates are exactly the D4-parsed instance endpoints —
            // the declared card addresses are never used for instance-level routing.
            DynamicQueryResult result = dynamicSource.query();
            List<String> urls = stateOf(result, agent("rp")).orElseThrow().entry().instances().stream()
                    .map(RemoteInstanceCandidate::url)
                    .sorted()
                    .collect(Collectors.toList());
            assertThat(urls).containsExactly("http://127.0.0.1:18087/a2a", "http://127.0.0.1:18088/a2a");

            // Row 8: candidate URLs stay stable across query rounds (stable-handle D4 reuse).
            List<String> again = dynamicSource.query().states().stream()
                    .filter(state -> state.agentId().equals(agent("rp")))
                    .findFirst()
                    .orElseThrow()
                    .entry()
                    .instances()
                    .stream()
                    .map(RemoteInstanceCandidate::url)
                    .sorted()
                    .collect(Collectors.toList());
            assertThat(again).isEqualTo(urls);
        } finally {
            dynamicSource.close();
            registrationClient.deregister(agent("rp"), first.instanceId());
            registrationClient.deregister(agent("rp"), second.instanceId());
        }
    }

    @Test
    @Order(80)
    void declaredPolicyCollapsesToTheSingleGatewayEntry() throws InterruptedException {
        RegistrationResponse first = registerDeclared(agent("gw"), 18089);
        RegistrationResponse second = registerDeclared(agent("gw"), 18090);
        UnifiedRegistryDynamicSource dynamicSource =
                new UnifiedRegistryDynamicSource(properties(baseUrl), CallAddressPolicy.DECLARED,
                        properties(baseUrl).getToken());
        try {
            await("both gateway-mode instances to register", () -> instanceIds(agent("gw")).size() >= 2);

            // Row 9: gateway mode keeps the declared card address normalized onto
            // the gateway path entry (FEAT-011 L2 §3.8, D7=b), collapses to one
            // entry per agentId, never exposes the physical endpoints, and makes
            // no D4 call at all.
            AgentDynamicState state = stateOf(dynamicSource.query(), agent("gw")).orElseThrow();
            assertThat(state.state()).isEqualTo(State.PRESENT);
            List<RemoteInstanceCandidate> candidates = state.entry().instances();
            assertThat(candidates).hasSize(1);
            assertThat(candidates.get(0).url()).isEqualTo("http://gateway.local:8443/a2a/agents/" + agent("gw"));
            assertThat(candidates.get(0).weight()).isZero();
        } finally {
            dynamicSource.close();
            registrationClient.deregister(agent("gw"), first.instanceId());
            registrationClient.deregister(agent("gw"), second.instanceId());
        }
    }

    @Test
    @Order(90)
    void dynamicShadowsStaticAndTheUpgradeWindowKeepsTheDynamicCard() throws InterruptedException {
        try (WellKnownStub stub = new WellKnownStub(agent("duo"))) {
            StaticCatalogSource staticSource = new StaticCatalogSource(staticProperties(agent("duo"), stub.base()));
            UnifiedRegistryDynamicSource dynamicSource =
                    new UnifiedRegistryDynamicSource(properties(baseUrl), CallAddressPolicy.RESOLVE,
                            properties(baseUrl).getToken());
            CompositeRemoteCatalogSource composite =
                    new CompositeRemoteCatalogSource(staticSource, dynamicSource, new CatalogArbiter());
            RegistrationResponse registered = registerRaw(agent("duo"), 18094, 100);
            try {
                await("the duo agent to become a dynamic candidate",
                        () -> !instanceIds(agent("duo")).isEmpty());

                // Row 4: a valid dynamic value shadows the static entry of the same agentId.
                RemoteCatalogEntry duoEntry = entryOf(composite.load(), agent("duo"));
                assertThat(duoEntry.card().version()).isEqualTo("2.0.0");
                assertThat(duoEntry.instances()).hasSize(1);
                assertThat(duoEntry.instances().get(0).url()).isEqualTo("http://127.0.0.1:18094/a2a");

                // Row 12: after the last instance leaves (A3), the upgrade window keeps the dynamic
                // card with an empty candidate list — it never falls back to the static entry.
                registrationClient.deregister(agent("duo"), registered.instanceId());
                await("the upgrade window state", () -> {
                    DynamicQueryResult result = dynamicSource.query();
                    return stateOf(result, agent("duo"))
                            .map(state -> state.state() == State.UPGRADE_WINDOW)
                            .orElse(false);
                });

                // The card face stays readable during the window (200, the dynamic card).
                CardObject card = parseJson(rawGet(cardUrl(agent("duo"))), CardObject.class);
                assertThat(card.rawJson()).contains("2.0.0");

                RemoteCatalogEntry windowEntry = entryOf(composite.load(), agent("duo"));
                assertThat(windowEntry.card().version()).isEqualTo("2.0.0");
                assertThat(windowEntry.instances()).isEmpty();
            } finally {
                composite.close();
            }
        }
    }

    @Test
    @Order(100)
    void unknownTargetHasNoDynamicValue() {
        UnifiedRegistryDynamicSource dynamicSource =
                new UnifiedRegistryDynamicSource(properties(baseUrl), CallAddressPolicy.RESOLVE,
                        properties(baseUrl).getToken());
        try {
            // Row 14: an unknown target answers 404 on the candidates face...
            assertThatThrownBy(() -> rawGet(instancesUrl(agent("ghost"))))
                    .isInstanceOfSatisfying(HttpStatusCodeException.class,
                            error -> assertThat(error.getStatusCode().value()).isEqualTo(404));

            // ...and carries no dynamic state towards the arbiter (explicit absence, never a
            // silent shadow of a static entry).
            DynamicQueryResult result = dynamicSource.query();
            assertThat(result.available()).isTrue();
            assertThat(result.states().stream()
                    .noneMatch(state -> state.agentId().equals(agent("ghost")))).isTrue();
        } finally {
            dynamicSource.close();
        }
    }

    @Test
    @Order(110)
    void serviceOutageDegradesInsideTheSnapshotWithoutException() {
        try (WellKnownStub stub = new WellKnownStub(agent("out"))) {
            StaticCatalogSource staticSource = new StaticCatalogSource(staticProperties(agent("out"), stub.base()));
            UnifiedRegistryDynamicSource deadSource =
                    new UnifiedRegistryDynamicSource(properties("http://127.0.0.1:1"), CallAddressPolicy.RESOLVE,
                            properties("http://127.0.0.1:1").getToken());
            try {
                // Row 15: the unreachable service expresses degradation inside the query result —
                // available=false, no exception — and the arbiter keeps the static entries verbatim.
                DynamicQueryResult degraded = deadSource.query();
                assertThat(degraded.available()).isFalse();

                List<RemoteCatalogEntry> merged = new CatalogArbiter().merge(staticSource.entries(), degraded);
                assertThat(merged).hasSize(1);
                assertThat(merged.get(0).agentId()).isEqualTo(agent("out"));
                assertThat(merged.get(0).instances().get(0).url()).isEqualTo(stub.base() + "/a2a");
            } finally {
                deadSource.close();
                staticSource.close();
            }
        }
    }

    @Test
    @Order(120)
    void startupFailsFastWithTheActionableChecklist() {
        // Row 22: a rejected A1 fails the worker startup with the check items in the message —
        // the process never runs unregistered.
        RegistryProperties badToken = properties(baseUrl);
        badToken.setToken("wrong-token");
        InstanceRegistrationWorker worker = worker(badToken,
                List.of(new InstanceDescriptor(agent("ff"), "/a2a",
                        card(agent("ff"), "http://127.0.0.1:18096/a2a", "1.0.0"))));
        try {
            assertThatThrownBy(worker::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("status 401")
                    .hasMessageContaining("check openjiuwen.service.a2a.registry.base-url")
                    .hasMessageContaining("token");
            assertThat(instanceIds(agent("ff"))).isEmpty();
        } finally {
            worker.stop();
        }
    }

    @Test
    @Order(130)
    void crashedInstanceIsRemovedInsideTheVisibilityWindow() throws InterruptedException {
        // Row 11: a crashed process never sends A3 — the registration disappears once the
        // heartbeat freshness window closes, with no explicit offline call anywhere.
        RegistrationResponse crashed = registerRaw(agent("cr"), 18097, 100);
        assertThat(crashed.instanceId()).isNotBlank();
        await("the crashed instance to vanish", () -> instanceIds(agent("cr")).isEmpty());
        assertThat(instanceIds(agent("cr"))).isEmpty();
    }

    private static String trailingSlashStripped(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("RDC_JOURNEY_BASE_URL must be set to the live RDC base URL");
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static String agent(String stem) {
        return stem + "-" + RUN;
    }

    private static RegistryProperties properties(String base) {
        RegistryProperties properties = new RegistryProperties();
        properties.setBaseUrl(base);
        properties.setToken(System.getenv().getOrDefault("RDC_JOURNEY_TOKEN", "local-dev-token"));
        properties.setTenantId(TENANT);
        properties.getRegistration().setEnabled(true);
        properties.getRegistration().setAddress(ADDRESS);
        properties.getRegistration().setPort(18080);
        return properties;
    }

    private static UnifiedRegistryRegistrationClient registrationClient(String base) {
        RegistryProperties properties = properties(base);
        return new UnifiedRegistryRegistrationClient(properties, properties.getToken());
    }

    private static A2AProperties staticProperties(String name, String url) {
        A2AProperties properties = new A2AProperties();
        A2AProperties.RemoteAgentProperties remote = new A2AProperties.RemoteAgentProperties();
        remote.setName(name);
        remote.setUrl(url);
        properties.setRemoteAgents(List.of(remote));
        return properties;
    }

    private static AgentCard card(String name, String url, String version) {
        AgentInterface iface = new AgentInterface("JSONRPC", url, null, "1.0");
        return AgentCard.builder().name(name).description(name).version(version)
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(iface)).url(url)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    private static RemoteCatalogEntry entryOf(RemoteCatalogSnapshot snapshot, String agentId) {
        return snapshot.entries().stream()
                .filter(entry -> entry.agentId().equals(agentId))
                .findFirst()
                .orElseThrow();
    }

    private static Optional<AgentDynamicState> stateOf(DynamicQueryResult result, String agentId) {
        return result.states().stream()
                .filter(state -> state.agentId().equals(agentId))
                .findFirst();
    }

    private static <T> T parseJson(String body, Class<T> type) {
        try {
            return JsonUtil.fromJson(body, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unexpected payload from the unified registry: " + e.getMessage(), e);
        }
    }

    private static String toJson(Object value) {
        try {
            return JsonUtil.toJson(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize the journey fixture: " + e.getMessage(), e);
        }
    }

    private InstanceRegistrationWorker worker(List<InstanceDescriptor> descriptors, int port) {
        RegistryProperties properties = properties(baseUrl);
        properties.getRegistration().setPort(port);
        return worker(properties, descriptors);
    }

    private InstanceRegistrationWorker worker(RegistryProperties properties, List<InstanceDescriptor> descriptors) {
        InstanceCatalog catalog = mock(InstanceCatalog.class);
        when(catalog.instances()).thenReturn(descriptors);
        InstanceRegistrationWorker worker = new InstanceRegistrationWorker(catalog,
                new UnifiedRegistryRegistrationClient(properties, properties.getToken()), properties);
        workers.add(worker);
        return worker;
    }

    private RegistrationResponse registerRaw(String agentId, int port, int weight) {
        AgentCard instanceCard = card(agentId, "http://127.0.0.1:" + port + "/a2a", "2.0.0");
        RegistrationCommand command = new RegistrationCommand(ADDRESS, port, "/a2a", null, weight, null,
                null, null, null, null, toJson(instanceCard));
        RegistrationResponse response = registrationClient.register(agentId, command);
        rawRegistrations.add(new String[] {agentId, response.instanceId()});
        return response;
    }

    private RegistrationResponse registerDeclared(String agentId, int port) {
        AgentCard gatewayCard = card(agentId, "http://gateway.local:8443/a2a", "1.0.0");
        RegistrationCommand command = new RegistrationCommand(ADDRESS, port, "/a2a", null, null, null,
                null, null, null, null, toJson(gatewayCard));
        RegistrationResponse response = registrationClient.register(agentId, command);
        rawRegistrations.add(new String[] {agentId, response.instanceId()});
        return response;
    }

    private List<String> instanceIds(String agentId) {
        return fetchCandidatesSafe(agentId)
                .map(CandidatesResponse::instances)
                .orElseGet(List::of)
                .stream()
                .map(CandidateItem::instanceId)
                .collect(Collectors.toList());
    }

    private CandidatesResponse candidates(String agentId) {
        return parseJson(rawGet(instancesUrl(agentId)), CandidatesResponse.class);
    }

    private List<AgentListItem> listedAgents() {
        return parseJson(rawGet(agentsUrl()), UnifiedRegistryDynamicSource.AgentListPage.class).agents();
    }

    private Optional<CandidatesResponse> fetchCandidatesSafe(String agentId) {
        try {
            return Optional.of(parseJson(rawGet(instancesUrl(agentId)), CandidatesResponse.class));
        } catch (HttpStatusCodeException e) {
            return Optional.empty();
        }
    }

    private String rawGet(String url) {
        return restClient.get().uri(url).headers(this::applyHeaders)
                .accept(MediaType.APPLICATION_JSON)
                .retrieve().body(String.class);
    }

    private void applyHeaders(HttpHeaders headers) {
        headers.set("X-Tenant-ID", TENANT);
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private String instancesUrl(String agentId) {
        return baseUrl + "/v2/agents/" + agentId + "/instances";
    }

    private String cardUrl(String agentId) {
        return baseUrl + "/v2/agents/" + agentId + "/card";
    }

    private String agentsUrl() {
        return baseUrl + "/v2/agents?limit=100";
    }

    private void await(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + AWAIT_DEADLINE_NANOS;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(AWAIT_POLL_MS);
        }
        throw new IllegalStateException("Timed out waiting for " + description);
    }

    /**
     * Local well-known card endpoint for the static catalog source: one fixed
     * card per instance, served under {@code /.well-known/agent-card.json}.
     */
    private static final class WellKnownStub implements AutoCloseable {
        private final HttpServer server;

        private final String base;

        private WellKnownStub(String agentId) {
            try {
                this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to bind the well-known card stub: " + e.getMessage(), e);
            }
            this.base = "http://127.0.0.1:" + server.getAddress().getPort();
            String cardJson = toJson(card(agentId, base + "/a2a", "1.0.0"));
            server.createContext("/.well-known/agent-card.json", exchange -> reply(exchange, cardJson));
            server.start();
        }

        private static void reply(HttpExchange exchange, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        private String base() {
            return base;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
