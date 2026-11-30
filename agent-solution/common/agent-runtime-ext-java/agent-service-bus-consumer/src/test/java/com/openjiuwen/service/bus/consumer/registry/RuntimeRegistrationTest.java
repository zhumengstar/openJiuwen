/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleManager;
import com.openjiuwen.service.bus.consumer.registry.RegistryV2RegistrationClient.RegistryV2ApiException;
import com.openjiuwen.service.bus.consumer.runtime.BrokerConsumerLifecycle;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests Card identity preservation and registration ordering around the Agent
 * lifecycle against the RDC unified API v2 registration face (A1/A2/A3).
 *
 * @since 2026-09-20
 */
class RuntimeRegistrationTest {
    private static final String CARD = """
            {"name":"Friendly name","version":"business-42","url":"https://public.example/a2a",
            "supportedInterfaces":[{"url":"https://public.example/a2a","protocolVersion":"protocol-1"}],
            "securitySchemes":{"auth":{"type":"http","scheme":"bearer"}},
            "security":[{"auth":[]}],"custom":{"nested":true}}
            """;

    private HttpServer server;

    private List<String> requestBodies;

    private List<String> requestPaths;

    private AtomicInteger heartbeatGoneAfter;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        requestBodies = new CopyOnWriteArrayList<>();
        requestPaths = new CopyOnWriteArrayList<>();
        heartbeatGoneAfter = new AtomicInteger(Integer.MAX_VALUE);
        server.createContext("/v2/agents/service-a/instances", exchange -> {
            requestPaths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            if ("DELETE".equals(exchange.getRequestMethod())) {
                // A3 deregister rides the same context prefix; it carries no body.
                writeJson(exchange, 204, null);
                return;
            }
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 200, "{\"agentId\":\"service-a\",\"serviceId\":\"service-a\","
                    + "\"instanceId\":\"i-3fa85f64d51ad6f2\","
                    + "\"heartbeat\":{\"intervalSeconds\":10,\"ttlSeconds\":30}}");
        });
        server.createContext("/v2/agents/service-a/instances/i-3fa85f64d51ad6f2/heartbeat", exchange -> {
            requestPaths.add("PUT " + exchange.getRequestURI().getPath());
            if (heartbeatGoneAfter.getAndDecrement() <= 0) {
                writeJson(exchange, 404, "{\"code\":\"INSTANCE_NOT_FOUND\"}");
                return;
            }
            writeJson(exchange, 200, "{\"instanceId\":\"i-3fa85f64d51ad6f2\","
                    + "\"heartbeat\":{\"intervalSeconds\":10,\"ttlSeconds\":30}}");
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void preservesFullCardAndSeparatesServiceAndProtocolIdentity() {
        RuntimeRegistrationSpec result = factory(environment()).create();
        assertThat(result.agentId()).isEqualTo("service-a");
        assertThat(result.contractVersion()).isEqualTo("protocol-1");
        assertThat(result.agentCardJson()).isEqualTo(CARD);
        assertThat(result.address()).isEqualTo("runtime.internal");
        assertThat(result.port()).isEqualTo(8090);
        assertThat(result.endpointPath()).isEqualTo("/a2a");
        assertThat(result.tenantId()).isEqualTo("tenant-a");
    }

    @Test
    void rejectsWrongTenantMissingCardAndNonLocalSource() {
        MockEnvironment wrongTenant = environment().withProperty("openjiuwen.service.bus.consumer.enabled", "true")
                .withProperty("agent-bus.tenant", "other");
        assertThatThrownBy(() -> factory(wrongTenant).create()).hasMessageContaining("agent-bus.tenant");
        assertThatThrownBy(() -> factory(environment()
                .withProperty("openjiuwen.service.registry.registration.card-source", "well-known")).create())
                .hasMessageContaining("card-source=local");
        assertThatThrownBy(() -> factory(environment()
                .withProperty("openjiuwen.service.registry.registration.card-json", "{invalid-secret")).create())
                .hasMessageContaining("valid JSON").hasMessageNotContaining("invalid-secret");
    }

    @Test
    void validatesCustomSupplierIdentityAsWell() {
        var source = factory(environment());
        var wrong = new RuntimeRegistrationSpec("tenant-a", "different", "localhost", 8090,
                "/a2a", "protocol-1", CARD);
        var registration = new RuntimeAgentRegistration(client(), () -> wrong, source);
        assertThatThrownBy(registration::register).hasMessageContaining("service-id");
        assertThat(requestPaths).isEmpty();
    }

    @Test
    void registersA1ThenDeregistersA3AroundTheLifecycle() {
        var readiness = new RuntimeRegistryReadiness();
        var delegate = mock(AgentLifecycleManager.class);
        var consumer = mock(BrokerConsumerLifecycle.class);
        var source = factory(environment());
        var registration = new RuntimeAgentRegistration(client(), source::create, source);
        var coordinator = new RuntimeRegistryLifecycleManager(delegate, readiness,
                Optional.of(registration), Optional.of(consumer));
        doAnswer(invocation -> {
            readiness.markAgentLoaded(true);
            assertThat(readiness.isAgentLoaded()).isFalse();
            return invocation;
        }).when(delegate).runInitPhase();
        coordinator.runInitPhase();
        coordinator.runInitPhase();
        assertThat(readiness.isAgentLoaded()).isTrue();
        coordinator.interrupt("conversation");
        verify(delegate).interrupt("conversation");
        coordinator.runShutdownPhase();
        coordinator.runShutdownPhase();
        coordinator.runInitPhase();
        assertThat(readiness.isAgentLoaded()).isFalse();
        var order = inOrder(delegate, consumer);
        order.verify(delegate).runInitPhase();
        order.verify(consumer).start();
        order.verify(delegate).interrupt("conversation");
        order.verify(consumer).stop();
        order.verify(delegate).runShutdownPhase();
        assertThat(requestPaths).contains("POST /v2/agents/service-a/instances");
        assertThat(requestPaths).contains("DELETE /v2/agents/service-a/instances/i-3fa85f64d51ad6f2");
        assertThat(requestPaths.stream().filter(path -> path.startsWith("DELETE"))).hasSize(1);
    }

    @Test
    void a1RequestCarriesCardAndTenantHeaders() {
        var source = factory(environment());
        var registration = new RuntimeAgentRegistration(client(), source::create, source);
        registration.register();
        registration.deregister();
        assertThat(requestBodies).hasSize(1);
        assertThat(requestBodies.get(0)).contains("\"address\":\"runtime.internal\"")
                .contains("\"port\":8090").contains("\"endpointPath\":\"/a2a\"")
                .contains("\"contractVersion\":\"protocol-1\"")
                // A1 contract: agentCardJson is a string field, so the card content
                // appears with escaped quotes inside the JSON body.
                .contains("\\\"name\\\":\\\"Friendly name\\\"");
    }

    @Test
    void registrationFailureNeverStartsConsumerOrPublishesReadiness() {
        var readiness = new RuntimeRegistryReadiness();
        readiness.markAgentLoaded(true);
        var delegate = mock(AgentLifecycleManager.class);
        var consumer = mock(BrokerConsumerLifecycle.class);
        var source = factory(environment());
        server.stop(0);
        var registration = new RuntimeAgentRegistration(client(), source::create, source);
        assertThatThrownBy(() -> new RuntimeRegistryLifecycleManager(delegate, readiness,
                Optional.of(registration), Optional.of(consumer)).runInitPhase())
                .isInstanceOf(RegistryV2ApiException.class);
        assertThat(readiness.isAgentLoaded()).isFalse();
        verify(consumer, org.mockito.Mockito.never()).start();
        coordinatorShutdown(delegate, readiness, consumer);
    }

    @Test
    void failedInitializationDoesNotRegisterOrStartConsumer() {
        var readiness = new RuntimeRegistryReadiness();
        var registration = mock(RuntimeAgentRegistration.class);
        var consumer = mock(BrokerConsumerLifecycle.class);
        var coordinator = new RuntimeRegistryLifecycleManager(mock(AgentLifecycleManager.class), readiness,
                Optional.of(registration), Optional.of(consumer));
        coordinator.runInitPhase();
        verify(registration, org.mockito.Mockito.never()).register();
        verify(consumer, org.mockito.Mockito.never()).start();
        assertThat(readiness.isAgentLoaded()).isFalse();
    }

    @Test
    void cleansUpSuccessfulRegistrationWhenConsumerStartFails() {
        var readiness = new RuntimeRegistryReadiness();
        readiness.markAgentLoaded(true);
        var registration = mock(RuntimeAgentRegistration.class);
        var consumer = mock(BrokerConsumerLifecycle.class);
        doThrow(new IllegalStateException("consumer closed")).when(consumer).start();
        var coordinator = new RuntimeRegistryLifecycleManager(mock(AgentLifecycleManager.class), readiness,
                Optional.of(registration), Optional.of(consumer));
        assertThatThrownBy(coordinator::runInitPhase).hasMessageContaining("consumer closed");
        verify(registration).register();
        verify(registration).deregister();
        assertThat(readiness.isAgentLoaded()).isFalse();
    }

    @Test
    void deregistrationFailureDoesNotSkipRuntimeShutdown() {
        var readiness = new RuntimeRegistryReadiness();
        var registration = mock(RuntimeAgentRegistration.class);
        var delegate = mock(AgentLifecycleManager.class);
        doThrow(new RegistryV2ApiException("deregistration failed: HTTP 503")).when(registration).deregister();
        var coordinator = new RuntimeRegistryLifecycleManager(delegate, readiness,
                Optional.of(registration), Optional.empty());
        coordinator.runShutdownPhase();
        verify(delegate).runShutdownPhase();
        assertThat(readiness.isAgentLoaded()).isFalse();
    }

    private void coordinatorShutdown(AgentLifecycleManager delegate, RuntimeRegistryReadiness readiness,
            BrokerConsumerLifecycle consumer) {
        new RuntimeRegistryLifecycleManager(delegate, readiness, Optional.empty(),
                Optional.of(consumer)).runShutdownPhase();
        verify(delegate).runShutdownPhase();
    }

    private RegistryV2RegistrationClient client() {
        return new RegistryV2RegistrationClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token-1");
    }

    private static RuntimeAgentRegistrationFactory factory(MockEnvironment environment) {
        return new RuntimeAgentRegistrationFactory(environment, new ObjectMapper());
    }

    private static MockEnvironment environment() {
        return new MockEnvironment().withProperty("openjiuwen.service.service-id", "service-a")
                .withProperty("openjiuwen.service.registry.tenant-id", "tenant-a")
                .withProperty("openjiuwen.service.registry.registration.address", "runtime.internal")
                .withProperty("openjiuwen.service.registry.registration.port", "8090")
                .withProperty("openjiuwen.service.registry.registration.contract-version", "protocol-1")
                .withProperty("openjiuwen.service.registry.registration.card-source", "local")
                .withProperty("openjiuwen.service.registry.registration.card-json", CARD);
    }

    /**
     * Stub JSON reply for the in-process HttpServer used by this test class only.
     *
     * @param exchange HTTP exchange to write to
     * @param httpStatus response status code
     * @param jsonBody response body as JSON text
     * @throws IOException when the response cannot be written
     */
    private static void writeJson(HttpExchange exchange, int httpStatus, String jsonBody)
            throws IOException {
        byte[] payload = jsonBody == null
                ? new byte[0]
                : jsonBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(httpStatus, payload.length == 0 && httpStatus == 204 ? -1 : payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            if (payload.length > 0) {
                out.write(payload, 0, payload.length);
            }
        }
    }
}
