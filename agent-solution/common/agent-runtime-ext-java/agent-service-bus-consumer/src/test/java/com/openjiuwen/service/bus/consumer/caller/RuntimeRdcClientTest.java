/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.caller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.bus.consumer.caller.RuntimeRdcClient.RouteCandidate;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests the bus consumer's own RDC unified API v2 discovery contract (D1/D4)
 * including the degraded cache behavior.
 *
 * @since 2026-08-04
 */
class RuntimeRdcClientTest {
    private static final String TENANT = "tenant-a";

    private HttpServer server;

    private RuntimeRdcClient client;

    private AtomicReference<String> lastAuthorization;

    private AtomicReference<String> lastTenantHeader;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        lastAuthorization = new AtomicReference<>();
        lastTenantHeader = new AtomicReference<>();
        client = new RuntimeRdcClient(baseUrl(), "token-1");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void returnsRegistryOrderedCandidatesWithUnifiedHeaders() {
        AtomicReference<String> path = new AtomicReference<>();
        server.createContext("/v2/agents/agent-a/instances", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastTenantHeader.set(exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
            writeJson(exchange, 200,
                    "{\"agentId\":\"agent-a\",\"instances\":["
                            + "{\"serviceId\":\"runtime-1\",\"routeHandle\":\"route-1\"},"
                            + "{\"serviceId\":\"runtime-2\",\"routeHandle\":\"route-2\"}]}");
        });

        assertThat(client.findCandidates(TENANT, "agent-a"))
                .containsExactly(new RouteCandidate("runtime-1", "route-1"),
                        new RouteCandidate("runtime-2", "route-2"));
        assertThat(path.get()).isEqualTo("/v2/agents/agent-a/instances");
        assertThat(lastAuthorization.get()).isEqualTo("Bearer token-1");
        assertThat(lastTenantHeader.get()).isEqualTo(TENANT);
    }

    @Test
    void resolvesRouteHandleThroughD4() {
        AtomicReference<String> requestBody = new AtomicReference<>();
        server.createContext("/v2/route-handle:resolve", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 200, "{\"endpointUrl\":\"http://runtime-a:8080/a2a\","
                    + "\"instanceId\":\"instance-a\",\"routeKey\":\"route-key-a\","
                    + "\"contractVersion\":\"1\"}");
        });

        RuntimeRdcClient.ResolvedRoute route = client.resolve(TENANT, "route-1");

        assertThat(route.endpointUrl()).isEqualTo("http://runtime-a:8080/a2a");
        assertThat(route.instanceId()).isEqualTo("instance-a");
        assertThat(requestBody.get()).contains("\"routeHandle\":\"route-1\"");
    }

    @Test
    void rejectsMissingAgentAndMalformedReply() {
        server.createContext("/v2/agents/missing/instances",
                exchange -> writeJson(exchange, 404, "{\"code\":\"AGENT_NOT_FOUND\"}"));
        server.createContext("/v2/agents/malformed/instances",
                exchange -> writeJson(exchange, 200, "{\"agentId\":\"malformed\","
                        + "\"instances\":[{\"serviceId\":\"runtime-1\"}]}"));

        assertThatThrownBy(() -> client.findCandidates(TENANT, "missing"))
                .isInstanceOf(RuntimeRdcClient.RouteDiscoveryException.class)
                .hasMessageContaining("HTTP 404");
        assertThatThrownBy(() -> client.findCandidates(TENANT, "malformed"))
                .isInstanceOf(RuntimeRdcClient.RouteDiscoveryException.class)
                .hasMessageContaining("routeHandle");
    }

    @Test
    void findCandidatesUsesCachedRouteWhenRdcReturns503() {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v2/agents/agent-a/instances", exchange -> {
            if (hits.getAndIncrement() == 0) {
                writeJson(exchange, 200,
                        "{\"agentId\":\"agent-a\",\"instances\":"
                                + "[{\"serviceId\":\"runtime-1\",\"routeHandle\":\"route-1\"}]}");
            } else {
                writeJson(exchange, 503, "{\"code\":\"BACKEND_UNAVAILABLE\"}");
            }
        });

        assertThat(client.findCandidates(TENANT, "agent-a"))
                .containsExactly(new RouteCandidate("runtime-1", "route-1"));
        assertThat(client.findCandidates(TENANT, "agent-a"))
                .containsExactly(new RouteCandidate("runtime-1", "route-1"));
        assertThat(hits.get()).isEqualTo(2);
    }

    @Test
    void resolveUsesCachedEndpointWhenRdcReturns503() {
        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v2/route-handle:resolve", exchange -> {
            if (hits.getAndIncrement() == 0) {
                writeJson(exchange, 200, "{\"endpointUrl\":\"http://runtime-a:8080/a2a\","
                        + "\"instanceId\":\"instance-a\",\"routeKey\":\"route-key-a\","
                        + "\"contractVersion\":\"1\"}");
            } else {
                writeJson(exchange, 503, "{\"code\":\"BACKEND_UNAVAILABLE\"}");
            }
        });

        RuntimeRdcClient.ResolvedRoute first = client.resolve(TENANT, "route-1");
        RuntimeRdcClient.ResolvedRoute second = client.resolve(TENANT, "route-1");
        assertThat(first.endpointUrl()).isEqualTo("http://runtime-a:8080/a2a");
        assertThat(second.endpointUrl()).isEqualTo("http://runtime-a:8080/a2a");
        assertThat(hits.get()).isEqualTo(2);
    }

    @Test
    void cachedRouteExpiresAfterTtl() throws Exception {
        server.stop(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new RuntimeRdcClient(baseUrl(), "token-1", Duration.ofMillis(50));

        java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v2/agents/agent-a/instances", exchange -> {
            if (hits.getAndIncrement() == 0) {
                writeJson(exchange, 200,
                        "{\"agentId\":\"agent-a\",\"instances\":"
                                + "[{\"serviceId\":\"runtime-1\",\"routeHandle\":\"route-1\"}]}");
            } else {
                writeJson(exchange, 503, "{\"code\":\"BACKEND_UNAVAILABLE\"}");
            }
        });

        assertThat(client.findCandidates(TENANT, "agent-a")).hasSize(1);
        Thread.sleep(60L);
        assertThatThrownBy(() -> client.findCandidates(TENANT, "agent-a"))
                .isInstanceOf(RuntimeRdcClient.RouteDiscoveryException.class)
                .hasMessageContaining("no cached route");
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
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
        exchange.sendResponseHeaders(httpStatus, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            if (payload.length > 0) {
                out.write(payload, 0, payload.length);
            }
        }
    }
}
