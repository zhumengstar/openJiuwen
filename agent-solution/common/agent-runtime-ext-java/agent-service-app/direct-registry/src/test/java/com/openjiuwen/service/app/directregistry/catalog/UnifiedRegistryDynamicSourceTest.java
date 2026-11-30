/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonParser;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentDynamicState;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentListItem;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.AgentListPage;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CardObject;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CandidateItem;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.CandidatesResponse;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.DynamicQueryResult;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.ResolveResponse;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource.State;
import com.openjiuwen.service.app.directregistry.config.RegistryProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wire-level tests of the unified-registry discovery client against a local
 * HTTP stub (FEAT-062 L2 {@literal §}4.8): D3 pagination, the D1 three-state
 * mapping, D4 resolution with its cache, the 503/429 error mapping, the
 * tenant/bearer headers, and the gateway-mode candidate collapse.
 *
 * @since 0.1.4
 */
class UnifiedRegistryDynamicSourceTest {
    @Test
    void queryListsAgentsThroughPaginationAndResolvesCandidates() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        AgentListPage page1 = new AgentListPage(List.of(new AgentListItem("weather-agent", weatherCard)), "tok-1");
        AgentListPage page2 = new AgentListPage(List.of(new AgentListItem("travel-agent", null)), null);
        AtomicInteger resolveCalls = new AtomicInteger();
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(request.query().contains("continuationToken=tok-1") ? page2 : page1));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, weatherCard)))));
                return;
            }
            if ("/v2/agents/travel-agent/instances".equals(request.path())) {
                replyEmpty(exchange, 404);
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                resolveCalls.incrementAndGet();
                assertThat(JsonParser.parseString(request.body()).getAsJsonObject().get("routeHandle")
                        .getAsString()).isEqualTo("rh-1");
                reply(exchange, 200, json(new ResolveResponse("i-1", "http://10.0.0.1:8080/a2a", "route-key",
                        null, null)));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                assertThat(result.available()).isTrue();
                assertThat(result.states()).hasSize(2);
                AgentDynamicState weather = stateOf(result, "weather-agent");
                assertThat(weather.state()).isEqualTo(State.PRESENT);
                assertThat(weather.entry().instances()).containsExactly(
                        new RemoteInstanceCandidate("i-1", "http://10.0.0.1:8080/a2a", 100));
                assertThat(weather.entry().timeoutSeconds()).isEqualTo(300);
                // the stub card declares capabilities.streaming=true; the entry
                // must preserve the card fact, not flatten it to a fixed default
                assertThat(weather.entry().isStreaming()).isTrue();
                assertThat(weather.entry().card().name()).isEqualTo("weather-agent");
                AgentDynamicState travel = stateOf(result, "travel-agent");
                assertThat(travel.state()).isEqualTo(State.NOT_FOUND);
                assertThat(travel.entry()).isNull();
                assertThat(resolveCalls.get()).isEqualTo(1);
                assertThat(stub.requestPaths()).contains("/v2/agents?limit=100",
                        "/v2/agents?limit=100&continuationToken=tok-1", "/v2/route-handle:resolve");
            } finally {
                source.close();
            }
        }
    }

    @Test
    void cardStreamingCapabilityDrivesTheEntryGate() throws IOException {
        // FEAT-062 L2 §5.1.1: the card decides the invocation parameters, so the
        // dynamic source must not flatten streaming to a fixed default: a
        // streaming-capable card keeps the gate on, a card without the
        // capability keeps it off.
        CardObject streamingCard = cardObject("weather-agent", "http://declared:9000/a2a");
        CardObject plainCard = cardObject(
                cardWithoutStreaming("plain-agent", "http://declared:9001/a2a"));
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(new AgentListPage(List.of(
                        new AgentListItem("weather-agent", streamingCard),
                        new AgentListItem("plain-agent", plainCard)), null)));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, streamingCard)))));
                return;
            }
            if ("/v2/agents/plain-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("plain-agent",
                        List.of(item("i-2", "rh-2", 100, plainCard)))));
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                String handle = JsonParser.parseString(request.body()).getAsJsonObject().get("routeHandle")
                        .getAsString();
                reply(exchange, 200, json(new ResolveResponse(handle,
                        "rh-1".equals(handle) ? "http://10.0.0.1:8080/a2a" : "http://10.0.0.2:8080/a2a",
                        "route-key", null, null)));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                assertThat(stateOf(result, "weather-agent").entry().isStreaming()).isTrue();
                assertThat(stateOf(result, "plain-agent").entry().isStreaming()).isFalse();
            } finally {
                source.close();
            }
        }
    }

    @Test
    void resolvedRouteHandlesAreCachedAcrossQueries() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        AtomicInteger resolveCalls = new AtomicInteger();
        try (RegistryStub stub = new RegistryStub(singleAgentHandler(weatherCard, resolveCalls))) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                source.query();
                DynamicQueryResult second = source.query();

                assertThat(resolveCalls.get()).isEqualTo(1);
                assertThat(stateOf(second, "weather-agent").state()).isEqualTo(State.PRESENT);
            } finally {
                source.close();
            }
        }
    }

    @Test
    void upgradeWindowServesTheListedCardWithoutCandidates() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        AgentListPage page = new AgentListPage(List.of(new AgentListItem("weather-agent", weatherCard)), null);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent", List.of())));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                AgentDynamicState weather = stateOf(result, "weather-agent");
                assertThat(weather.state()).isEqualTo(State.UPGRADE_WINDOW);
                assertThat(weather.entry().instances()).isEmpty();
                assertThat(weather.entry().card().name()).isEqualTo("weather-agent");
                assertThat(stub.requestPaths()).noneMatch(path -> path.endsWith("/card"));
            } finally {
                source.close();
            }
        }
    }

    @Test
    void malformedListedCardIsSkippedInsteadOfFailingTheRefresh() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        CardObject degenerate = new CardObject("smoke-nopg",
                "{\"name\":\"smoke-nopg\",\"description\":\"smoke\",\"version\":\"1.0.0\","
                        + "\"url\":\"http://127.0.0.1:19999/a2a\"}");
        AgentListPage page = new AgentListPage(
                List.of(new AgentListItem("weather-agent", weatherCard), new AgentListItem("smoke-nopg", degenerate)),
                null);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, weatherCard)))));
                return;
            }
            if ("/v2/agents/smoke-nopg/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("smoke-nopg", List.of())));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                assertThat(stateOf(result, "weather-agent").state()).isEqualTo(State.PRESENT);
                assertThat(stateOf(result, "smoke-nopg").state()).isEqualTo(State.NOT_FOUND);
            } finally {
                source.close();
            }
        }
    }

    @Test
    void upgradeWindowFallsBackToTheCardFaceWhenTheListOmitsTheCard() throws IOException {
        CardObject cardFace = cardObject("weather-agent", "http://declared:9000/a2a");
        AgentListPage page = new AgentListPage(List.of(new AgentListItem("weather-agent", null)), null);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent", List.of())));
                return;
            }
            if ("/v2/agents/weather-agent/card".equals(request.path())) {
                reply(exchange, 200, json(cardFace));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                AgentDynamicState weather = stateOf(result, "weather-agent");
                assertThat(weather.state()).isEqualTo(State.UPGRADE_WINDOW);
                assertThat(stub.requestPaths()).anyMatch(path -> path.endsWith("/weather-agent/card"));
            } finally {
                source.close();
            }
        }
    }

    @Test
    void unavailableServiceServesTheLastCachedStates() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        AtomicBoolean healthy = new AtomicBoolean(true);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if (!healthy.get()) {
                replyEmpty(exchange, 503);
                return;
            }
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(new AgentListPage(
                        List.of(new AgentListItem("weather-agent", weatherCard)), null)));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, weatherCard)))));
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                reply(exchange, 200, json(new ResolveResponse("i-1", "http://10.0.0.1:8080/a2a", "route-key",
                        null, null)));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult first = source.query();
                healthy.set(false);
                DynamicQueryResult second = source.query();

                assertThat(first.available()).isTrue();
                assertThat(second.available()).isFalse();
                assertThat(second.states()).isEqualTo(first.states());
            } finally {
                source.close();
            }
        }
    }

    @Test
    void requestsCarryTheTenantAndBearerHeaders() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        try (RegistryStub stub = new RegistryStub(singleAgentHandler(weatherCard, new AtomicInteger()))) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                source.query();

                assertThat(stub.tenants()).isNotEmpty();
                assertThat(stub.tenants()).containsOnly("tenant-1");
                assertThat(stub.authorizations()).containsOnly("Bearer tok-7");
            } finally {
                source.close();
            }
        }
    }

    @Test
    void discoveryHeadersCarryResolvedTokenNotConfiguredCiphertext() throws IOException {
        // FEAT-062 problem 4: the configured registry.token is ciphertext; the
        // assembly layer resolves it through the CredentialDecryptor SPI and
        // the wire must only ever see the resolved plaintext.
        try (RegistryStub stub = new RegistryStub((request, exchange) ->
                reply(exchange, 200, json(new AgentListPage(List.of(), null))))) {
            RegistryProperties properties = new RegistryProperties();
            properties.setBaseUrl(stub.base());
            properties.setToken("ENC(test-ciphertext)");
            properties.setTenantId("tenant-1");
            UnifiedRegistryDynamicSource source = new UnifiedRegistryDynamicSource(properties,
                    CallAddressPolicy.RESOLVE, "test-plaintext");
            try {
                source.query();

                assertThat(stub.authorizations()).containsOnly("Bearer test-plaintext");
                assertThat(stub.tenants()).containsOnly("tenant-1");
            } finally {
                source.close();
            }
        }
    }

    @Test
    void declaredPolicyCollapsesAndNormalizesToGatewayPathEntry() throws IOException {
        CardObject firstCard = cardObject("weather-agent", "http://gateway:9000/a2a");
        CardObject secondCard = cardObject("weather-agent", "http://gateway:9000/a2a");
        AtomicInteger resolveCalls = new AtomicInteger();
        AgentListPage page = new AgentListPage(List.of(new AgentListItem("weather-agent", firstCard)), null);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent", List.of(
                        item("i-1", "rh-1", 100, firstCard), item("i-2", "rh-2", 100, secondCard)))));
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                resolveCalls.incrementAndGet();
                replyEmpty(exchange, 200);
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.DECLARED);
            try {
                DynamicQueryResult result = source.query();

                AgentDynamicState weather = stateOf(result, "weather-agent");
                assertThat(weather.state()).isEqualTo(State.PRESENT);
                assertThat(weather.entry().instances()).hasSize(1);
                assertThat(weather.entry().instances().get(0).url())
                        .isEqualTo("http://gateway:9000/a2a/agents/weather-agent");
                assertThat(weather.entry().instances().get(0).instanceId()).isEqualTo("i-1");
                assertThat(weather.entry().instances().get(0).weight()).isZero();
                assertThat(resolveCalls.get()).isZero();
            } finally {
                source.close();
            }
        }
    }

    @Test
    void declaredPolicyNormalizesHostedAndBareDeclaredAddresses() throws IOException {
        // D7=b three-stage normalization: a hosted path-style address (even one
        // declaring another entry's path) rewrites in place by this entry's
        // agentId; a bare base with a trailing slash appends the path entry.
        CardObject hostedCard = cardObject("hosted-agent", "http://gateway:9000/a2a/agents/someone-else");
        CardObject bareCard = cardObject("bare-agent", "http://gateway:9000/");
        AgentListPage page = new AgentListPage(List.of(
                new AgentListItem("hosted-agent", hostedCard),
                new AgentListItem("bare-agent", bareCard)), null);
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/hosted-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("hosted-agent",
                        List.of(item("i-1", "rh-1", 100, hostedCard)))));
                return;
            }
            if ("/v2/agents/bare-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("bare-agent",
                        List.of(item("i-2", "rh-2", 100, bareCard)))));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.DECLARED);
            try {
                DynamicQueryResult result = source.query();

                assertThat(stateOf(result, "hosted-agent").entry().instances().get(0).url())
                        .isEqualTo("http://gateway:9000/a2a/agents/hosted-agent");
                assertThat(stateOf(result, "bare-agent").entry().instances().get(0).url())
                        .isEqualTo("http://gateway:9000/a2a/agents/bare-agent");
            } finally {
                source.close();
            }
        }
    }

    @Test
    void rateLimitedAnswersBackOffAndThenSucceed() throws IOException {
        CardObject weatherCard = cardObject("weather-agent", "http://declared:9000/a2a");
        AgentListPage page = new AgentListPage(List.of(new AgentListItem("weather-agent", weatherCard)), null);
        AtomicInteger instanceCalls = new AtomicInteger();
        try (RegistryStub stub = new RegistryStub((request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(page));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                if (instanceCalls.incrementAndGet() <= 1) {
                    replyEmpty(exchange, 429);
                    return;
                }
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, weatherCard)))));
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                reply(exchange, 200, json(new ResolveResponse("i-1", "http://10.0.0.1:8080/a2a", "route-key",
                        null, null)));
                return;
            }
            replyEmpty(exchange, 404);
        })) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                assertThat(result.available()).isTrue();
                assertThat(stateOf(result, "weather-agent").state()).isEqualTo(State.PRESENT);
                assertThat(instanceCalls.get()).isEqualTo(2);
            } finally {
                source.close();
            }
        }
    }

    @Test
    void malformedPayloadCountsAsUnavailable() throws IOException {
        try (RegistryStub stub = new RegistryStub((request, exchange) -> reply(exchange, 200, "not-json"))) {
            UnifiedRegistryDynamicSource source = source(stub.base(), CallAddressPolicy.RESOLVE);
            try {
                DynamicQueryResult result = source.query();

                assertThat(result.available()).isFalse();
                assertThat(result.states()).isEmpty();
            } finally {
                source.close();
            }
        }
    }

    private static RegistryStub.Handler singleAgentHandler(CardObject weatherCard, AtomicInteger resolveCalls) {
        return (request, exchange) -> {
            if ("/v2/agents".equals(request.path())) {
                reply(exchange, 200, json(new AgentListPage(
                        List.of(new AgentListItem("weather-agent", weatherCard)), null)));
                return;
            }
            if ("/v2/agents/weather-agent/instances".equals(request.path())) {
                reply(exchange, 200, json(new CandidatesResponse("weather-agent",
                        List.of(item("i-1", "rh-1", 100, weatherCard)))));
                return;
            }
            if ("/v2/route-handle:resolve".equals(request.path())) {
                resolveCalls.incrementAndGet();
                reply(exchange, 200, json(new ResolveResponse("i-1", "http://10.0.0.1:8080/a2a", "route-key",
                        null, null)));
                return;
            }
            replyEmpty(exchange, 404);
        };
    }

    private static AgentDynamicState stateOf(DynamicQueryResult result, String agentId) {
        return result.states().stream()
                .filter(state -> state.agentId().equals(agentId))
                .findFirst()
                .orElseThrow();
    }

    private static CandidateItem item(String instanceId, String routeHandle, int weight, CardObject card) {
        return new CandidateItem(instanceId, "svc", routeHandle, "ONLINE", weight, 10, null, null, null, null,
                "Agent", card);
    }

    private static CardObject cardObject(String name, String endpoint) {
        return new CardObject(name, json(card(name, endpoint)));
    }

    private static CardObject cardObject(AgentCard card) {
        return new CardObject(card.name(), json(card));
    }

    private static AgentCard cardWithoutStreaming(String name, String endpoint) {
        AgentInterface iface = new AgentInterface("JSONRPC", endpoint, null, "1.0");
        return AgentCard.builder().name(name).description(name).version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(iface)).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    private static UnifiedRegistryDynamicSource source(String baseUrl, CallAddressPolicy policy) {
        RegistryProperties properties = new RegistryProperties();
        properties.setBaseUrl(baseUrl);
        properties.setToken("tok-7");
        properties.setTenantId("tenant-1");
        return new UnifiedRegistryDynamicSource(properties, policy, properties.getToken());
    }

    private static String json(Object value) {
        try {
            return JsonUtil.toJson(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Test JSON serialization failed: " + e.getMessage(), e);
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void replyEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, -1);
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

    /**
     * Local HTTP stub of the unified registry API v2 dispatching on the
     * request line, recording paths and auth headers for assertions.
     */
    private static final class RegistryStub implements AutoCloseable {
        private final HttpServer server;

        private final String base;

        private final List<String> requestPaths = new CopyOnWriteArrayList<>();

        private final List<String> requestBodies = new CopyOnWriteArrayList<>();

        private final List<String> tenants = new CopyOnWriteArrayList<>();

        private final List<String> authorizations = new CopyOnWriteArrayList<>();

        private RegistryStub(Handler handler) throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.base = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    String query = exchange.getRequestURI().getRawQuery();
                    requestPaths.add(path + (query == null ? "" : "?" + query));
                    tenants.add(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
                    authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    requestBodies.add(body);
                    handler.handle(new Request(exchange.getRequestMethod(), path, query == null ? "" : query, body),
                            exchange);
                }
            });
            server.start();
        }

        private String base() {
            return base;
        }

        private List<String> requestPaths() {
            return requestPaths;
        }

        private List<String> tenants() {
            return tenants;
        }

        private List<String> authorizations() {
            return authorizations;
        }

        @Override
        public void close() {
            server.stop(0);
        }

        /**
         * One recorded request line handed to the test routing lambda.
         *
         * @param method the HTTP method
         * @param path the request path
         * @param query the raw query string, empty when absent
         * @param body the request body, empty when absent
         */
        private record Request(String method, String path, String query, String body) {
            // 兼容形态：仅规范构造器，无额外成员。
        }

        /**
         * Test routing lambda deciding the stub answer for one request.
         */
        @FunctionalInterface
        private interface Handler {
            /**
             * Answers one stub request.
             *
             * @param request the recorded request line
             * @param exchange the server exchange to answer on
             * @throws IOException when the answer cannot be written
             */
            void handle(Request request, HttpExchange exchange) throws IOException;
        }
    }
}
