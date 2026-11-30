/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.caller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bus consumer's own HTTP client for the RDC unified API v2 discovery face
 * (FEAT-048 v2 D1/D4). Deliberately self-contained — the direct-connection
 * extension ships its own client and the two must not depend on each other.
 * Successful answers are cached in-process for a small TTL; a 503 or a
 * transport failure serves the cached answer while it is fresh, and a 404
 * (agent not registered, stale handle) is always surfaced as a discovery
 * failure because the caller must not silently skip a named target.
 *
 * @since 2026-08-04
 */
public final class RuntimeRdcClient {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeRdcClient.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(5);

    private final String baseUrl;

    private final String token;

    private final Duration cacheTtl;

    private final HttpClient http;

    private final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, CachedRoute> candidateCache = new ConcurrentHashMap<>();

    private final Map<String, CachedRoute> resolveCache = new ConcurrentHashMap<>();

    /**
     * Creates the v2 discovery client with the default cache TTL.
     *
     * @param baseUrl RDC base url without a trailing slash
     * @param token bearer token required by the unified API face
     */
    public RuntimeRdcClient(String baseUrl, String token) {
        this(baseUrl, token, DEFAULT_CACHE_TTL);
    }

    /**
     * Creates the v2 discovery client with an explicit cache TTL.
     *
     * @param baseUrl RDC base url without a trailing slash
     * @param token bearer token required by the unified API face
     * @param cacheTtl in-process answer cache TTL; zero disables the cache
     */
    public RuntimeRdcClient(String baseUrl, String token, Duration cacheTtl) {
        this.baseUrl = requireText(baseUrl, "base-url");
        this.token = requireText(token, "token");
        this.cacheTtl = Objects.requireNonNull(cacheTtl);
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * Returns candidates in the order supplied by the RDC (D1). A 404 means
     * the agent has no card in this tenant and fails; a 200 with an empty
     * instance list (upgrade window) returns an empty candidate list.
     *
     * @param tenantId trusted tenant scope
     * @param agentId registered logical Agent identifier, not the Card display name
     * @return ordered candidates, possibly empty
     */
    public List<RouteCandidate> findCandidates(String tenantId, String agentId) {
        requireText(tenantId, "tenantId");
        requireText(agentId, "agentId");
        String url = baseUrl + "/v2/agents/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/instances";
        HttpRequest request = get(url, tenantId);
        Response reply = send(request, tenantId, "agent discovery", candidateCache, cacheKey(tenantId, agentId));
        JsonNode instances = reply.body().path("instances");
        List<RouteCandidate> out = new ArrayList<>();
        if (instances.isArray()) {
            for (JsonNode entry : instances) {
                String serviceId = entry.path("serviceId").asText(null);
                String routeHandle = entry.path("routeHandle").asText(null);
                if (serviceId == null || routeHandle == null) {
                    throw new RouteDiscoveryException(
                            "Agent discovery reply entry is missing serviceId or routeHandle");
                }
                out.add(new RouteCandidate(serviceId, routeHandle));
            }
        }
        return out;
    }

    /**
     * Resolves an opaque handle using the same tenant scope as discovery (D4).
     *
     * @param tenantId trusted tenant scope
     * @param routeHandle opaque registry handle
     * @return resolved HTTP subscription route
     */
    public ResolvedRoute resolve(String tenantId, String routeHandle) {
        requireText(tenantId, "tenantId");
        requireText(routeHandle, "routeHandle");
        String payload = "{\"routeHandle\":\"" + escape(routeHandle) + "\"}";
        HttpRequest request = request(baseUrl + "/v2/route-handle:resolve", tenantId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        Response reply = send(request, tenantId, "route handle resolution", resolveCache,
                cacheKey(tenantId, routeHandle));
        JsonNode body = reply.body();
        String endpointUrl = body.path("endpointUrl").asText(null);
        if (endpointUrl == null) {
            throw new RouteDiscoveryException("Route handle resolution reply is missing endpointUrl");
        }
        return new ResolvedRoute(endpointUrl, body.path("instanceId").asText(null),
                body.path("routeKey").asText(null), body.path("contractVersion").asText(null));
    }

    private HttpRequest get(String url, String tenantId) {
        return request(url, tenantId).GET().build();
    }

    private HttpRequest.Builder request(String url, String tenantId) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("X-Tenant-ID", tenantId)
                .header("Authorization", "Bearer " + token);
    }

    /**
     * Sends the request and projects the HTTP outcome: 2xx parses the JSON
     * body and refreshes the cache; 503 and transport failures serve the
     * cached answer while it is fresh; every other non-2xx (including 404)
     * fails immediately.
     *
     * @param request request to send
     * @param tenantId tenant scope for diagnostics
     * @param action action label for failure messages
     * @param cache answer cache for the fallback
     * @param cacheKey cache key of this answer
     * @return the parsed reply
     */
    private Response send(HttpRequest request, String tenantId, String action,
            Map<String, CachedRoute> cache, String cacheKey) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            return fallback(action + " failed: " + failure.getMessage(), cache, cacheKey);
        } catch (InterruptedException failure) {
            // Callers stop through cooperative flags, so the marker is not restored here.
            throw new RouteDiscoveryException(action + " interrupted");
        }
        int status = response.statusCode();
        if (status == 503) {
            return fallback(action + " failed: HTTP 503", cache, cacheKey);
        }
        if (status < 200 || status >= 300) {
            throw new RouteDiscoveryException(action + " failed: HTTP " + status);
        }
        JsonNode body = parse(response.body(), action);
        cache.put(cacheKey, new CachedRoute(body, System.currentTimeMillis()));
        return new Response(body);
    }

    /**
     * Serves the cached answer while it is fresh, else fails.
     *
     * @param message failure detail of the live call
     * @param cache answer cache for the fallback
     * @param cacheKey cache key of this answer
     * @return the cached reply
     */
    private Response fallback(String message, Map<String, CachedRoute> cache, String cacheKey) {
        CachedRoute cached = cache.get(cacheKey);
        if (cached != null && System.currentTimeMillis() - cached.cachedAtMillis() < cacheTtl.toMillis()) {
            LOG.warn("{}; serving the cached route", message);
            return new Response(cached.body());
        }
        throw new RouteDiscoveryException(message + "; no cached route is available");
    }

    private JsonNode parse(String body, String action) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException failure) {
            throw new RouteDiscoveryException(action + " received a non-JSON reply");
        }
    }

    private static String cacheKey(String tenantId, String target) {
        return tenantId + "|" + target;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private record Response(JsonNode body) {
    }

    private record CachedRoute(JsonNode body, long cachedAtMillis) {
    }

    /**
     * Registry candidate used for Agent Bus logical routing.
     *
     * @param serviceId logical target service identifier
     * @param routeHandle opaque instance route handle
     */
    public record RouteCandidate(String serviceId, String routeHandle) {
        /**
         * Validates the logical service identifier and opaque handle.
         *
         * @param serviceId logical target service identifier
         * @param routeHandle opaque registry handle
         */
        public RouteCandidate {
            requireText(serviceId, "serviceId");
            requireText(routeHandle, "routeHandle");
        }
    }

    /**
     * Route-handle resolution used by the SubscribeToTask HTTP data channel.
     *
     * @param endpointUrl target Runtime A2A endpoint
     * @param instanceId resolved Runtime instance identifier
     * @param routeKey resolved route key
     * @param contractVersion resolved contract version
     */
    public record ResolvedRoute(String endpointUrl, String instanceId, String routeKey, String contractVersion) {
        /**
         * Validates the resolved subscription endpoint.
         *
         * @param endpointUrl HTTP subscription endpoint
         * @param instanceId registry instance identity
         * @param routeKey optional route key
         * @param contractVersion optional protocol version
         */
        public ResolvedRoute {
            requireText(endpointUrl, "endpointUrl");
        }
    }

    /**
     * Signals a deterministic registry discovery or response-contract failure.
     */
    public static final class RouteDiscoveryException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        RouteDiscoveryException(String message) {
            super(message);
        }
    }
}
