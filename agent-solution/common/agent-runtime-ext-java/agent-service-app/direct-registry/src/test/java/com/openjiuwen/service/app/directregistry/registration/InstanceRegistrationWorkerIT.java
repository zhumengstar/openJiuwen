/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.registration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.openjiuwen.service.app.directregistry.config.RegistryProperties;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.HeartbeatPolicy;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.HeartbeatResponse;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient.RegistrationResponse;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.InstanceCatalog;
import com.openjiuwen.service.app.hosting.InstanceDescriptor;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Wire-level tests of the instance registration worker (FEAT-062 L2
 * {@literal §}4.9) against a local HTTP stub of the unified API registration
 * face: A1 per published instance (standard single-card and hosted
 * multi-instance shapes), A1 body contract, A2 heartbeats with the
 * server-issued policy, the 404 self-healing re-registration, A3 on graceful
 * shutdown, and the startup fail-fast paths.
 *
 * @since 0.1.4
 */
class InstanceRegistrationWorkerIT {
    @Test
    void registersKeepsHeartbeatsAndDeregistersOnShutdown() throws Exception {
        try (RegistrationStub stub = new RegistrationStub()) {
            InstanceRegistrationWorker worker = worker(stub, List.of(
                    new InstanceDescriptor("weather-agent", "/a2a", card("weather-agent")),
                    new InstanceDescriptor("travel-agent", "/a2a/agents/travel", card("travel-agent"))));
            try {
                worker.start();

                assertThat(stub.registrations()).isEqualTo(2);
                List<String> endpointPaths = new ArrayList<>();
                List<String> cardNames = new ArrayList<>();
                for (String body : stub.registrationBodies()) {
                    JsonObject command = JsonParser.parseString(body).getAsJsonObject();
                    assertThat(command.get("address").getAsString()).isEqualTo("10.1.2.3");
                    assertThat(command.get("port").getAsInt()).isEqualTo(8080);
                    endpointPaths.add(command.get("endpointPath").getAsString());
                    cardNames.add(JsonParser.parseString(command.get("agentCardJson").getAsString())
                            .getAsJsonObject().get("name").getAsString());
                }
                assertThat(endpointPaths).containsExactlyInAnyOrder("/a2a", "/a2a/agents/travel");
                assertThat(cardNames).containsExactlyInAnyOrder("weather-agent", "travel-agent");

                await("heartbeats of both registered agents", () -> stub.successfulHeartbeats() >= 2);

                worker.stop();

                assertThat(stub.deregistrationPaths()).hasSize(2);
                assertThat(stub.deregistrationPaths().stream().anyMatch(path ->
                        path.startsWith("/v2/agents/weather-agent/instances/inst-weather-agent"))).isTrue();
                assertThat(stub.deregistrationPaths().stream().anyMatch(path ->
                        path.startsWith("/v2/agents/travel-agent/instances/inst-travel-agent"))).isTrue();
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void heartbeatGoneAnswerSelfHealsByReRegistering() throws Exception {
        try (RegistrationStub stub = new RegistrationStub()) {
            stub.instanceGone().set(true);
            InstanceRegistrationWorker worker = worker(stub,
                    List.of(new InstanceDescriptor("weather-agent", "/a2a", card("weather-agent"))));
            try {
                worker.start();

                assertThat(stub.registrations()).isEqualTo(1);
                await("the self-healing re-registration", () -> stub.registrations() >= 2);
                assertThat(stub.deregistrationPaths()).isEmpty();

                stub.instanceGone().set(false);
                await("the recovered heartbeat", () -> stub.successfulHeartbeats() >= 1);

                worker.stop();

                assertThat(stub.deregistrationPaths()).hasSize(1);
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void rejectedRegistrationFailsTheStartupFast() throws Exception {
        try (RegistrationStub stub = new RegistrationStub()) {
            stub.rejectRegistration().set(true);
            InstanceRegistrationWorker worker = worker(stub,
                    List.of(new InstanceDescriptor("weather-agent", "/a2a", card("weather-agent"))));
            try {
                assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("status 500")
                        .hasMessageContaining("check openjiuwen.service.a2a.registry.base-url");

                worker.stop();
                assertThat(stub.deregistrationPaths()).isEmpty();
                assertThat(stub.successfulHeartbeats()).isZero();
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void emptyCatalogFailsTheStartupFast() throws Exception {
        try (RegistrationStub stub = new RegistrationStub()) {
            InstanceRegistrationWorker worker = worker(stub, List.of());
            try {
                assertThatThrownBy(worker::start).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("No registrable instance is exposed");
                assertThat(stub.registrations()).isZero();
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void hostedReadinessWindowIsWaitedBeforeRegistering() throws Exception {
        try (RegistrationStub stub = new RegistrationStub()) {
            InstanceCatalog catalog = mock(InstanceCatalog.class);
            AtomicInteger catalogCalls = new AtomicInteger();
            when(catalog.instances()).thenAnswer(invocation -> {
                if (catalogCalls.incrementAndGet() == 1) {
                    throw new HostedIngressResolver.SelectionException(503, "AGENT_NOT_READY",
                            "Agent is not ready");
                }
                return List.of(new InstanceDescriptor("weather-agent", "/a2a", card("weather-agent")));
            });
            InstanceRegistrationWorker worker = worker(stub, catalog);
            try {
                worker.start();

                assertThat(stub.registrations()).isEqualTo(1);

                worker.stop();
            } finally {
                worker.stop();
            }
        }
    }

    @Test
    void registrationHeadersCarryResolvedTokenNotConfiguredCiphertext() throws Exception {
        // FEAT-062 problem 4: the configured registry.token is ciphertext; the
        // assembly layer resolves it through the CredentialDecryptor SPI and
        // the wire must only ever see the resolved plaintext.
        try (RegistrationStub stub = new RegistrationStub()) {
            RegistryProperties properties = properties(stub.base());
            properties.setToken("ENC(test-ciphertext)");
            InstanceCatalog catalog = mock(InstanceCatalog.class);
            when(catalog.instances()).thenReturn(List.of(
                    new InstanceDescriptor("weather-agent", "/a2a", card("weather-agent"))));
            InstanceRegistrationWorker worker = new InstanceRegistrationWorker(catalog,
                    new UnifiedRegistryRegistrationClient(properties, "test-plaintext"), properties);
            try {
                worker.start();

                assertThat(stub.registrations()).isEqualTo(1);
                assertThat(stub.authorizations()).containsOnly("Bearer test-plaintext");

                worker.stop();
            } finally {
                worker.stop();
            }
        }
    }

    private static InstanceRegistrationWorker worker(RegistrationStub stub, List<InstanceDescriptor> descriptors) {
        InstanceCatalog catalog = mock(InstanceCatalog.class);
        when(catalog.instances()).thenReturn(descriptors);
        return worker(stub, catalog);
    }

    private static InstanceRegistrationWorker worker(RegistrationStub stub, InstanceCatalog catalog) {
        RegistryProperties properties = properties(stub.base());
        return new InstanceRegistrationWorker(catalog,
                new UnifiedRegistryRegistrationClient(properties, properties.getToken()), properties);
    }

    private static RegistryProperties properties(String baseUrl) {
        RegistryProperties properties = new RegistryProperties();
        properties.setBaseUrl(baseUrl);
        properties.setToken("tok-1");
        properties.setTenantId("tenant-1");
        properties.getRegistration().setEnabled(true);
        properties.getRegistration().setAddress("10.1.2.3");
        properties.getRegistration().setPort(8080);
        return properties;
    }

    private static void await(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new IllegalStateException("Timed out waiting for " + description);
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

    private static AgentCard card(String name) {
        AgentInterface iface = new AgentInterface("JSONRPC", "http://127.0.0.1:6501", null, "1.0");
        return AgentCard.builder().name(name).description(name).version("1.0")
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(iface)).url("http://127.0.0.1:6501")
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    /**
     * Local HTTP stub of the unified API registration face (A1/A2/A3) with
     * per-test mode flags for the fail-fast and self-healing scenarios.
     */
    private static final class RegistrationStub implements AutoCloseable {
        private final HttpServer server;

        private final String base;

        private final List<String> registrationBodies = new CopyOnWriteArrayList<>();

        private final List<String> deregistrationPaths = new CopyOnWriteArrayList<>();

        private final List<String> authorizations = new CopyOnWriteArrayList<>();

        private final AtomicInteger registrations = new AtomicInteger();

        private final AtomicInteger successfulHeartbeats = new AtomicInteger();

        private final AtomicBoolean instanceGone = new AtomicBoolean(false);

        private final AtomicBoolean rejectRegistration = new AtomicBoolean(false);

        private RegistrationStub() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.base = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", exchange -> handle(exchange));
            server.start();
        }

        private void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            try (exchange) {
                if ("POST".equals(method) && path.matches("/v2/agents/.+/instances")) {
                    handleRegistration(exchange, path, body);
                    return;
                }
                if ("PUT".equals(method) && path.endsWith("/heartbeat")) {
                    if (instanceGone.get()) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    successfulHeartbeats.incrementAndGet();
                    reply(exchange, 200, json(new HeartbeatResponse(path.split("/")[5],
                            new HeartbeatPolicy(1, 30), "2026-10-21T10:00:01Z")));
                    return;
                }
                if ("DELETE".equals(method) && path.contains("/instances/")) {
                    deregistrationPaths.add(path);
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                exchange.sendResponseHeaders(404, -1);
            }
        }

        private void handleRegistration(HttpExchange exchange, String path, String body) throws IOException {
            registrationBodies.add(body);
            if (rejectRegistration.get()) {
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            String agentId = path.substring("/v2/agents/".length(), path.length() - "/instances".length());
            registrations.incrementAndGet();
            reply(exchange, 200, json(new RegistrationResponse(agentId, agentId, "inst-" + agentId,
                    new HeartbeatPolicy(1, 30), "2026-10-21T10:00:00Z")));
        }

        private String base() {
            return base;
        }

        private List<String> registrationBodies() {
            return registrationBodies;
        }

        private List<String> authorizations() {
            return authorizations;
        }

        private List<String> deregistrationPaths() {
            return deregistrationPaths;
        }

        private int registrations() {
            return registrations.get();
        }

        private int successfulHeartbeats() {
            return successfulHeartbeats.get();
        }

        private AtomicBoolean instanceGone() {
            return instanceGone;
        }

        private AtomicBoolean rejectRegistration() {
            return rejectRegistration;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
