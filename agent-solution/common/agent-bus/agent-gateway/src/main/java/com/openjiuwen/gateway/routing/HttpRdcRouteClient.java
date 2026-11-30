/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Default {@link RdcRouteClient}. A deliberately self-contained HTTP client for
 * the RDC unified API v2 discovery face (FEAT-048 v2): D1
 * {@code GET /v2/agents/{agentId}/instances} for candidate search, D4
 * {@code POST /v2/route-handle:resolve} for handle resolution, D2
 * {@code GET /v2/agents/{agentId}/card} for the agent-card read. The gateway
 * owns this client outright — no registry SPI artifact is involved — and every
 * call carries the RDC global headers ({@code X-Tenant-ID} + {@code Authorization:
 * Bearer}). Base url comes from {@code gateway.rdc.v2-base-url} (legacy
 * {@code gateway.rdc.base-url} still resolves); {@code gateway.rdc.token} and
 * {@code gateway.rdc.tenant-id} feed the bearer credential and the tenant scope
 * of the card read (D1/D4 use the request-scoped tenant). An unconfigured base
 * url fails the call (503 RDC_UNAVAILABLE). Successful card reads are cached
 * in-process for {@code gateway.discovery.card-cache-ttl-ms} (default 5s, cap
 * 30s); 404 misses are not cached so a card published later is visible at once.
 *
 * <p>Exception projection (FEAT-048 L2 §2.4): D1 404 normalizes to an empty
 * list (→ 503 ROUTE_NO_CANDIDATES, anti-enumeration semantics); D4 400 maps to
 * {@link MalformedRouteHandleException} (→ 400 ROUTE_HANDLE_INVALID) and D4 403
 * to {@link TenantScopeViolationException} (→ 400 TENANT_SCOPE_VIOLATION,
 * audited); every other non-2xx or transport fault collapses into
 * {@link RouteResolutionException} (→ 503 RDC_UNAVAILABLE / ROUTE_RESOLVE_FAILED).
 *
 * @since 0.1.0
 */
@Component
public class HttpRdcRouteClient implements RdcRouteClient {
    private static final Pattern TRAILING_SLASH = Pattern.compile("/$");

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private static final long MAX_CARD_CACHE_TTL_MS = 30000L;

    private final String baseUrl;

    private final String token;

    private final String cardReadTenantId;

    private final long cardCacheTtlMillis;

    private final HttpClient http;

    private final ObjectMapper mapper = new ObjectMapper();

    private final Map<String, CardCacheEntry> cardCache = new ConcurrentHashMap<>();

    /**
     * Construct.
     *
     * @param v2BaseUrl RDC unified API v2 base url ({@code gateway.rdc.v2-base-url},
     *                  falling back to the legacy {@code gateway.rdc.base-url})
     * @param token bearer credential for the unified API face
     *              ({@code gateway.rdc.token})
     * @param cardReadTenantId tenant scope of the agent-card read
     *                         ({@code gateway.rdc.tenant-id})
     * @param cardCacheTtlMillis card cache TTL in millis
     *                           ({@code gateway.discovery.card-cache-ttl-ms}, default 5000;
     *                           clamped to [0, 30000], zero disables caching)
     */
    @Autowired
    public HttpRdcRouteClient(
            @Value("${gateway.rdc.v2-base-url:${gateway.rdc.base-url:}}") String v2BaseUrl,
            @Value("${gateway.rdc.token:}") String token,
            @Value("${gateway.rdc.tenant-id:}") String cardReadTenantId,
            @Value("${gateway.discovery.card-cache-ttl-ms:5000}") long cardCacheTtlMillis) {
        this.baseUrl = v2BaseUrl == null ? "" : TRAILING_SLASH.matcher(v2BaseUrl.trim()).replaceAll("");
        this.token = token == null ? "" : token.trim();
        this.cardReadTenantId = cardReadTenantId == null ? "" : cardReadTenantId.trim();
        this.cardCacheTtlMillis = clampCardCacheTtl(cardCacheTtlMillis);
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public List<AgentCardRoute> searchInstancesByAgentId(String tenantId, String agentId) {
        requireText(tenantId, "tenant");
        requireText(agentId, "agentId");
        JsonNode instances = call(requestInstances(agentId, tenantId), tenantId, "agent discovery", true).body()
                .path("instances");
        List<AgentCardRoute> out = new ArrayList<>();
        if (instances.isArray()) {
            for (JsonNode entry : instances) {
                out.add(toRoute(entry));
            }
        }
        return out;
    }

    @Override
    public ResolvedRoute resolveRouteHandle(String routeHandle, String tenantId) {
        requireText(tenantId, "tenant");
        requireText(routeHandle, "routeHandle");
        String payload = "{\"routeHandle\":\"" + escape(routeHandle) + "\"}";
        HttpRequest request = requestBuilder(baseUrl + "/v2/route-handle:resolve", tenantId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        JsonNode body = call(request, tenantId, "route handle resolution", false).body();
        // routeKey = the Agent-Card-derived A2A interface path (e.g. /a2a/v1); may be
        // absent, in which case the runtime client falls back to /a2a (issue #218).
        return new ResolvedRoute(requireEndpointUrl(body), body.path("routeKey").asText(null));
    }

    /**
     * Read the registered AgentCard by direct v2 HTTP (FEAT-011 L2 §2.9).
     * {@link AgentCardNotFoundException} propagates untouched (→ same-shape
     * 404); any other fault (non-2xx, network, unconfigured base url, missing
     * token or tenant) collapses into {@link RouteResolutionException} (→ 503
     * RDC_UNAVAILABLE).
     *
     * @param agentId logical agent id
     * @return the registered AgentCard JSON body
     * @throws AgentCardNotFoundException when no card is registered for the agent
     */
    @Override
    public String getAgentCard(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            throw new MalformedRouteHandleException("Invalid agent card target: agentId must not be blank");
        }
        CardCacheEntry cached = cardCache.get(agentId);
        if (cached != null && System.currentTimeMillis() - cached.cachedAtMs() < cardCacheTtlMillis) {
            return cached.body();
        }
        String body = httpReadCard(agentId);
        if (cardCacheTtlMillis > 0) {
            cardCache.put(agentId, new CardCacheEntry(body, System.currentTimeMillis()));
        }
        return body;
    }

    private HttpRequest requestInstances(String agentId, String tenantId) {
        String url = baseUrl + "/v2/agents/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/instances";
        return requestBuilder(url, tenantId).GET().build();
    }

    private String httpReadCard(String agentId) {
        String cardUrl = baseUrl + "/v2/agents/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/card";
        HttpRequest request = requestBuilder(cardUrl, cardReadTenantId).GET().build();
        HttpResponse<String> response = dispatch(request, "agent card read");
        int code = response.statusCode();
        if (code == 404) {
            // No existence hint: 404 means "no card registered" and nothing more.
            throw new AgentCardNotFoundException("No agent card registered for " + agentId);
        }
        if (code < 200 || code >= 300) {
            throw new RouteResolutionException("RDC card read failed for " + agentId + ": HTTP " + code);
        }
        return unwrapCard(response.body());
    }

    /**
     * Unwraps the v2 D2 read-card reply: the unified API returns the registered
     * card wrapped as {@code {"name":..., "rawJson":"<card json>"}} while the
     * discovery face serves the card body itself. A reply that is already the
     * bare card JSON (no rawJson envelope) is returned untouched, keeping
     * forward compatibility with registry dialects that reply without the
     * envelope.
     *
     * @param body the RDC read-card reply body
     * @return the card JSON body
     * @throws RouteResolutionException when the reply is not valid JSON
     */
    private String unwrapCard(String body) {
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (JsonProcessingException ex) {
            throw new RouteResolutionException("RDC card read returned invalid JSON", ex);
        }
        JsonNode raw = root == null ? null : root.get("rawJson");
        if (root != null && root.isObject() && raw != null && raw.isTextual() && !raw.asText().isBlank()) {
            return raw.asText();
        }
        return body;
    }

    /**
     * Sends the request and applies the shared status projection: 404 on the
     * discovery face is the caller's business answer (empty), 400/403 are
     * request-scoped violations, everything else non-2xx is an availability
     * fault.
     *
     * @param request request to send
     * @param tenantId tenant scope for diagnostics
     * @param action action label for failure messages
     * @param treat404AsEmpty whether a 404 normalizes to an empty business
     *                           answer (D1) instead of an availability fault (D4)
     * @return the parsed reply with the 404 shape already normalized
     */
    private Reply call(HttpRequest request, String tenantId, String action, boolean treat404AsEmpty) {
        HttpResponse<String> response = dispatch(request, action);
        int code = response.statusCode();
        if (code == 404 && treat404AsEmpty) {
            return new Reply(mapper.createObjectNode());
        }
        if (code == 400) {
            throw new MalformedRouteHandleException(action + " rejected the target of tenant " + tenantId
                    + ": HTTP 400");
        }
        if (code == 403) {
            throw new TenantScopeViolationException(action + " denied for tenant " + tenantId + ": HTTP 403");
        }
        if (code < 200 || code >= 300) {
            throw new RouteResolutionException(action + " failed: HTTP " + code);
        }
        return new Reply(parse(response.body(), action));
    }

    private HttpResponse<String> dispatch(HttpRequest request, String action) {
        if (baseUrl.isBlank()) {
            throw new RouteResolutionException("RDC v2 base url is not configured for the " + action);
        }
        if (token.isBlank()) {
            throw new RouteResolutionException("gateway.rdc.token is not configured for the " + action);
        }
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new RouteResolutionException(action + " transport failure", ex);
        } catch (InterruptedException ex) {
            // No cooperative-stop loop depends on the interrupt marker here — dropping
            // the flag keeps the G.CON.10-compliant path; the interruption is reported
            // through the thrown exception.
            throw new RouteResolutionException(action + " interrupted", ex);
        }
    }

    private AgentCardRoute toRoute(JsonNode entry) {
        String routeHandle = entry.path("routeHandle").asText(null);
        if (routeHandle == null) {
            throw new RouteResolutionException("RDC discovery reply entry is missing routeHandle");
        }
        String serviceId = entry.path("serviceId").asText(null);
        int weight = entry.path("weight").asInt(1);
        return new AgentCardRoute(routeHandle, serviceId, weight);
    }

    private String requireEndpointUrl(JsonNode body) {
        String endpointUrl = body.path("endpointUrl").asText(null);
        if (endpointUrl == null || endpointUrl.isBlank()) {
            throw new RouteResolutionException("RDC resolution reply is missing endpointUrl");
        }
        return endpointUrl;
    }

    private HttpRequest.Builder requestBuilder(String url, String tenantId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token);
        if (tenantId != null) {
            builder.header("X-Tenant-ID", tenantId);
        }
        return builder;
    }

    private JsonNode parse(String body, String action) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException ex) {
            throw new RouteResolutionException(action + " received a non-JSON reply", ex);
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new MalformedRouteHandleException("Invalid route target: " + name + " must not be blank");
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Clamps the configured card cache TTL into [0, 30000] — the same bounds as
     * the registry implementations' discovery cache.
     *
     * @param cardCacheTtlMillis configured TTL in millis
     * @return clamped TTL (zero disables caching)
     */
    private static long clampCardCacheTtl(long cardCacheTtlMillis) {
        if (cardCacheTtlMillis < 0) {
            return 0L;
        }
        return Math.min(cardCacheTtlMillis, MAX_CARD_CACHE_TTL_MS);
    }

    /**
     * Parsed reply body; a normalized 404 carries an empty object.
     *
     * @param body reply JSON body
     */
    private record Reply(JsonNode body) {
    }

    /**
     * Cached card body entry.
     *
     * @param body registered card JSON body
     * @param cachedAtMs cache write timestamp in millis
     */
    private record CardCacheEntry(String body, long cachedAtMs) {
    }
}
