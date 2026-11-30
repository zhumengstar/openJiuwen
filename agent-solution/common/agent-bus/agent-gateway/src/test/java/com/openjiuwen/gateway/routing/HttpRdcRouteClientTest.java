/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

/**
 * Tests the {@link HttpRdcRouteClient} against the RDC unified API v2 face
 * (FEAT-048 v2) over {@link MockWebServer}: D1 instance search, D4 route-handle
 * resolve and D2 agent-card read, including the global headers, the exception
 * projection of L2 §2.4 (404→empty / 400→malformed / 403→tenant violation /
 * everything else→availability) and the card cache semantics.
 *
 * @since 0.1.0
 */
class HttpRdcRouteClientTest {
    private static final String V2_BASE_URL = "http://rdc-v2.invalid";

    private MockWebServer rdc;

    private HttpRdcRouteClient client;

    @BeforeEach
    void setUp() throws IOException {
        rdc = new MockWebServer();
        rdc.start();
        client = newWireClient(rdc, "token-1", "card-tenant");
    }

    @AfterEach
    void tearDown() throws IOException {
        rdc.shutdown();
    }

    /**
     * Search maps each D1 instance entry onto a route candidate: handle,
     * serviceId (the BUS envelope's targetServiceId) and weight pass through;
     * a missing weight defaults to 1.
     *
     * @throws InterruptedException if waiting for the recorded request is interrupted
     */
    @Test
    void searchMapsInstanceEntriesToRoutes() throws InterruptedException {
        rdc.enqueue(new MockResponse().setBody("{\"agentId\":\"agent-9\",\"instances\":["
                + "{\"instanceId\":\"i-1\",\"serviceId\":\"svc-1\",\"routeHandle\":\"h1\",\"weight\":3},"
                + "{\"instanceId\":\"i-2\",\"serviceId\":\"svc-2\",\"routeHandle\":\"h2\"}]}")
                .addHeader("Content-Type", "application/json"));
        List<AgentCardRoute> routes = client.searchInstancesByAgentId("tenant-1", "agent-9");
        assertThat(routes).hasSize(2);
        assertThat(routes.get(0).routeHandle()).isEqualTo("h1");
        assertThat(routes.get(0).targetServiceId()).isEqualTo("svc-1");
        assertThat(routes.get(0).weight()).isEqualTo(3);
        assertThat(routes.get(1).routeHandle()).isEqualTo("h2");
        assertThat(routes.get(1).weight()).isEqualTo(1);
        assertV2Globals(rdc.takeRequest(), "GET", "/v2/agents/agent-9/instances", "tenant-1");
    }

    /**
     * D1 404 (no card in this tenant) normalizes to an empty candidate list —
     * the anti-enumeration semantics the Router maps to 503 ROUTE_NO_CANDIDATES.
     */
    @Test
    void search404YieldsEmptyCandidates() {
        rdc.enqueue(new MockResponse().setResponseCode(404));
        assertThat(client.searchInstancesByAgentId("tenant-1", "agent-9")).isEmpty();
    }

    /**
     * D1 5xx is an availability fault: {@link RouteResolutionException}
     * (Router maps to 503 RDC_UNAVAILABLE), never an empty business answer.
     */
    @Test
    void search5xxWrapsAsRouteResolutionException() {
        rdc.enqueue(new MockResponse().setResponseCode(503));
        assertThat(catchThrowable(() -> client.searchInstancesByAgentId("tenant-1", "agent-9")))
                .isInstanceOf(RouteResolutionException.class);
    }

    /**
     * A D1 entry without a routeHandle is a reply-contract violation, surfaced
     * as an availability fault rather than a silently unroutable candidate.
     */
    @Test
    void searchEntryWithoutHandleFailsAsRouteResolution() {
        rdc.enqueue(new MockResponse().setBody(
                "{\"instances\":[{\"serviceId\":\"svc-1\"}]}")
                .addHeader("Content-Type", "application/json"));
        assertThat(catchThrowable(() -> client.searchInstancesByAgentId("tenant-1", "agent-9")))
                .isInstanceOf(RouteResolutionException.class);
    }

    /**
     * A blank tenant or agentId is a request-scoped invalid target, rejected
     * before any HTTP call.
     */
    @Test
    void searchBlankTargetRejectedAsMalformed() {
        assertThat(catchThrowable(() -> client.searchInstancesByAgentId(" ", "agent-9")))
                .isInstanceOf(MalformedRouteHandleException.class);
        assertThat(catchThrowable(() -> client.searchInstancesByAgentId("tenant-1", " ")))
                .isInstanceOf(MalformedRouteHandleException.class);
        assertThat(rdc.getRequestCount()).isZero();
    }

    /**
     * D4 maps the resolved fields onto the gateway route: endpoint URL and the
     * Agent-Card-derived routeKey survive (issue #218); the request posts the
     * handle with the caller's tenant scope.
     *
     * @throws InterruptedException if waiting for the recorded request is interrupted
     */
    @Test
    void resolvePostsHandleAndReturnsEndpointAndRouteKey() throws InterruptedException {
        rdc.enqueue(new MockResponse().setBody("{\"endpointUrl\":\"http://runtime-1:8000\","
                + "\"instanceId\":\"i-1\",\"routeKey\":\"/a2a/v1\"}")
                .addHeader("Content-Type", "application/json"));
        ResolvedRoute resolved = client.resolveRouteHandle("v2:abc", "tenant-1");
        assertThat(resolved.endpointUrl()).isEqualTo("http://runtime-1:8000");
        assertThat(resolved.routeKey()).isEqualTo("/a2a/v1");
        RecordedRequest req = rdc.takeRequest();
        assertV2Globals(req, "POST", "/v2/route-handle:resolve", "tenant-1");
        assertThat(req.getBody().readUtf8()).contains("\"routeHandle\":\"v2:abc\"");
    }

    /**
     * A resolution without a routeKey yields {@code null} so the runtime client
     * falls back to the default /a2a path (issue #218).
     */
    @Test
    void resolveWithoutRouteKeyYieldsNull() {
        rdc.enqueue(new MockResponse().setBody("{\"endpointUrl\":\"http://runtime-1:8000\"}")
                .addHeader("Content-Type", "application/json"));
        assertThat(client.resolveRouteHandle("h", "t").routeKey()).isNull();
    }

    /**
     * D4 400 (malformed handle) projects to {@link MalformedRouteHandleException}
     * for the global 400 ROUTE_HANDLE_INVALID face; D4 403 (tenant mismatch)
     * projects to {@link TenantScopeViolationException} for the audited
     * TENANT_SCOPE_VIOLATION face.
     */
    @Test
    void resolveRequestScopedViolationsProjectTo400Face() {
        rdc.enqueue(new MockResponse().setResponseCode(400));
        assertThat(catchThrowable(() -> client.resolveRouteHandle("broken", "tenant-1")))
                .isInstanceOf(MalformedRouteHandleException.class);
        rdc.enqueue(new MockResponse().setResponseCode(403));
        assertThat(catchThrowable(() -> client.resolveRouteHandle("foreign-handle", "tenant-1")))
                .isInstanceOf(TenantScopeViolationException.class);
    }

    /**
     * D4 404 (stale handle) and 5xx are availability faults: the Router maps
     * them to 503 ROUTE_RESOLVE_FAILED, not to a 400 face.
     */
    @Test
    void resolveStaleHandleAndServerFaultsAreAvailabilityFailures() {
        rdc.enqueue(new MockResponse().setResponseCode(404));
        assertThat(catchThrowable(() -> client.resolveRouteHandle("stale", "tenant-1")))
                .isInstanceOf(RouteResolutionException.class);
        rdc.enqueue(new MockResponse().setResponseCode(500));
        assertThat(catchThrowable(() -> client.resolveRouteHandle("h", "tenant-1")))
                .isInstanceOf(RouteResolutionException.class);
    }

    /**
     * A blank handle or tenant is a request-scoped invalid target, rejected
     * before any HTTP call.
     */
    @Test
    void resolveBlankTargetRejectedAsMalformed() {
        assertThat(catchThrowable(() -> client.resolveRouteHandle(" ", "t")))
                .isInstanceOf(MalformedRouteHandleException.class);
        assertThat(catchThrowable(() -> client.resolveRouteHandle("h", " ")))
                .isInstanceOf(MalformedRouteHandleException.class);
        assertThat(rdc.getRequestCount()).isZero();
    }

    /**
     * A blank agent id is a request-scoped invalid target (malformed-handle
     * projection), rejected before any HTTP call or cache access.
     */
    @Test
    void cardBlankAgentIdRejectedAsMalformed() {
        assertThat(catchThrowable(() -> client.getAgentCard(" ")))
                .isInstanceOf(MalformedRouteHandleException.class);
        assertThat(rdc.getRequestCount()).isZero();
    }

    /**
     * The card read hits the D2 face and returns the body verbatim, carrying
     * the gateway's configured read tenant (not a request-scoped one).
     *
     * @throws InterruptedException if waiting for the recorded request is interrupted
     */
    @Test
    void cardRead200ReturnsBodyVerbatimWithReadTenant() throws InterruptedException {
        rdc.enqueue(new MockResponse().setBody("{\"name\":\"agent-9\"}")
                .addHeader("Content-Type", "application/json"));
        assertThat(client.getAgentCard("agent-9")).isEqualTo("{\"name\":\"agent-9\"}");
        assertV2Globals(rdc.takeRequest(), "GET", "/v2/agents/agent-9/card", "card-tenant");
    }

    /**
     * A card miss (404) maps to {@link AgentCardNotFoundException} with no
     * existence hint added, and is not cached — a card published right after
     * the miss is visible on the next read.
     */
    @Test
    void cardRead404ThrowsNotFoundUncached() {
        rdc.enqueue(new MockResponse().setResponseCode(404));
        assertThat(catchThrowable(() -> client.getAgentCard("agent-9")))
                .isInstanceOf(AgentCardNotFoundException.class);
        rdc.enqueue(new MockResponse().setBody("{\"name\":\"agent-9\"}")
                .addHeader("Content-Type", "application/json"));
        assertThat(client.getAgentCard("agent-9")).isEqualTo("{\"name\":\"agent-9\"}");
        assertThat(rdc.getRequestCount()).isEqualTo(2);
    }

    /**
     * Availability faults (5xx) on the card read collapse into
     * {@link RouteResolutionException} (→ 503 RDC_UNAVAILABLE).
     */
    @Test
    void cardRead500WrapsAsRouteResolution() {
        rdc.enqueue(new MockResponse().setResponseCode(500));
        assertThat(catchThrowable(() -> client.getAgentCard("agent-9")))
                .isInstanceOf(RouteResolutionException.class);
    }

    /**
     * Successful card reads are cached within the TTL: the second read is
     * served in-process, exactly one HTTP request hits the stand-in.
     */
    @Test
    void cardReadCachedWithinTtl() {
        rdc.enqueue(new MockResponse().setBody("{\"name\":\"agent-9\"}")
                .addHeader("Content-Type", "application/json"));
        assertThat(client.getAgentCard("agent-9")).isEqualTo("{\"name\":\"agent-9\"}");
        assertThat(client.getAgentCard("agent-9")).isEqualTo("{\"name\":\"agent-9\"}");
        assertThat(rdc.getRequestCount()).isEqualTo(1);
    }

    /**
     * A missing bearer credential fails the call with a configuration fault
     * (→ 503 RDC_UNAVAILABLE) instead of an anonymous request.
     */
    @Test
    void missingTokenFailsAsAvailabilityFault() {
        HttpRdcRouteClient unauthenticated = new HttpRdcRouteClient(
                V2_BASE_URL, " ", "card-tenant", 5000L);
        assertThat(catchThrowable(() -> unauthenticated.searchInstancesByAgentId("t", "a")))
                .isInstanceOf(RouteResolutionException.class)
                .hasMessageContaining("gateway.rdc.token");
        assertThat(catchThrowable(() -> unauthenticated.resolveRouteHandle("h", "t")))
                .isInstanceOf(RouteResolutionException.class);
        assertThat(catchThrowable(() -> unauthenticated.getAgentCard("a")))
                .isInstanceOf(RouteResolutionException.class);
    }

    private HttpRdcRouteClient newWireClient(MockWebServer server, String token, String cardTenant) {
        String root = server.url("/").toString();
        String baseUrl = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
        return new HttpRdcRouteClient(baseUrl, token, cardTenant, 5000L);
    }

    private static void assertV2Globals(RecordedRequest req, String method, String path, String tenantId) {
        assertThat(req.getMethod()).isEqualTo(method);
        assertThat(req.getPath()).endsWith(path);
        assertThat(req.getHeader("X-Tenant-ID")).isEqualTo(tenantId);
        assertThat(req.getHeader("Authorization")).isEqualTo("Bearer token-1");
    }
}
