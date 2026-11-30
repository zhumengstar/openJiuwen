/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.directregistry.config.RegistryProperties;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.a2aproject.sdk.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discovery-face client of the unified registry service: plain HTTP against
 * the FEAT-048 unified API v2 (D3 list cards, D1 instance candidates, D2 card
 * fallback, D4 route-handle resolution), with zero registry SDK dependency.
 *
 * <p>Error mapping (FEAT-062 L2 §4.8): 503/network failures and exhausted 429
 * backoffs mark the service unavailable and the query returns the last cached
 * entries (the arbiter then degrades without an exception); other 4xx answers
 * count the affected agent as having no dynamic value. Card facts are
 * deserialized from the embedded {@code rawJson} so the card semantics stay
 * faithful (no field fabrication).</p>
 *
 * @since 0.1.4
 */
public class UnifiedRegistryDynamicSource implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(UnifiedRegistryDynamicSource.class);

    private static final Pattern TRAILING_SLASH = Pattern.compile("/$");

    private static final Pattern HOSTED_PATH_STYLE = Pattern.compile("^(.*/a2a/agents/)[^/]+/?$");

    private static final Pattern TRAILING_A2A = Pattern.compile("^(.+)/a2a/?$");

    private static final String AGENTS_PATH = "/v2/agents";

    private static final String ROUTE_HANDLE_RESOLVE_PATH = "/v2/route-handle:resolve";

    private static final int PAGE_LIMIT = 100;

    private static final int RATE_LIMIT_RETRY_ATTEMPTS = 2;

    private static final long RATE_LIMIT_BACKOFF_BASE_MS = 200L;

    private static final int CONNECT_TIMEOUT_SECONDS = 3;

    private static final int REQUEST_TIMEOUT_SECONDS = 5;

    private static final int DEFAULT_TIMEOUT_SECONDS = 300;

    /**
     * Card JSON members the A2A SDK {@link AgentCard} record hard-requires
     * (spec 1.0.0.Final leaves them without {@code @Nullable}); a registry
     * card missing any of them would make the gson record adapter throw a
     * bare {@code RuntimeException} that is not a
     * {@link JsonProcessingException}, so malformed cards are rejected before
     * deserialization.
     */
    private static final List<String> REQUIRED_CARD_FIELDS = List.of("name", "description", "version",
            "capabilities", "defaultInputModes", "defaultOutputModes", "skills", "supportedInterfaces");

    private final RegistryProperties properties;

    private final String authorizationToken;

    private final CallAddressPolicy policy;

    private final String baseUrl;

    private final RestClient restClient;

    private final Map<String, String> resolveCache = new ConcurrentHashMap<>();

    private volatile List<AgentDynamicState> cache = List.of();

    /**
     * Constructs the discovery client with bounded HTTP timeouts so a hanging
     * registry cannot wedge the catalog refresher.
     *
     * @param properties the registry access configuration
     * @param policy the candidate call-address policy (validated upstream)
     * @param authorizationToken the resolved plaintext access token; the
     *        configured {@code registry.token} is ciphertext (FEAT-062 L2
     *        §6.1) and is resolved by the assembly layer through the
     *        {@code CredentialDecryptor} SPI, never re-entering the
     *        configuration object
     */
    public UnifiedRegistryDynamicSource(RegistryProperties properties, CallAddressPolicy policy,
            String authorizationToken) {
        this.properties = properties;
        this.authorizationToken = requiredToken(authorizationToken);
        this.policy = policy;
        this.baseUrl = TRAILING_SLASH.matcher(requiredBaseUrl(properties.getBaseUrl())).replaceAll("");
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_SECONDS * 1000);
        factory.setReadTimeout(REQUEST_TIMEOUT_SECONDS * 1000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * Runs one full discovery round: D3 pagination lists the registered
     * agents, then every agentId is resolved through D1 (with D2 as the card
     * fallback and D4 as the handle resolver). Any unavailability is expressed
     * in the result, never as an exception.
     *
     * @return the query result carrying the fresh states, or the last cached
     *         states marked unavailable
     */
    public DynamicQueryResult query() {
        try {
            List<AgentDynamicState> states = queryAgents();
            cache = List.copyOf(states);
            return new DynamicQueryResult(true, cache);
        } catch (RegistryUnreachableException | RateLimitedException e) {
            log.warn("Unified registry service unavailable, serving last known dynamic entries: {}", e.getMessage());
            return new DynamicQueryResult(false, cache);
        }
    }

    /**
     * Clears the route-handle resolution cache; there is no owned scheduler.
     */
    @Override
    public void close() {
        resolveCache.clear();
    }

    private List<AgentDynamicState> queryAgents() {
        List<AgentDynamicState> states = new ArrayList<>();
        for (AgentListItem agent : listAgents()) {
            states.add(queryAgent(agent.agentId(), agent.card(), false));
        }
        return states;
    }

    private AgentDynamicState queryAgent(String agentId, CardObject fallbackCard, boolean requery) {
        Optional<CandidatesResponse> fetched = fetchCandidates(agentId);
        if (fetched.isEmpty()) {
            return new AgentDynamicState(agentId, State.NOT_FOUND, null);
        }
        List<CandidateItem> items = fetched.orElseThrow().instances();
        if (items == null || items.isEmpty()) {
            return upgradeWindowState(agentId, fallbackCard);
        }
        CandidateBuild build = toCandidates(agentId, items);
        if (!build.staleHandles().isEmpty() && !requery) {
            log.warn("Agent '{}' returned stale route handles {}, re-querying instances once", agentId,
                    build.staleHandles());
            return queryAgent(agentId, fallbackCard, true);
        }
        if (!build.staleHandles().isEmpty()) {
            log.warn("Agent '{}' dropped {} stale instance candidate(s) after re-query", agentId,
                    build.staleHandles().size());
        }
        return presentState(agentId, items, fallbackCard, build.candidates());
    }

    private AgentDynamicState presentState(String agentId, List<CandidateItem> items, CardObject fallbackCard,
            List<RemoteInstanceCandidate> candidates) {
        Optional<AgentCard> card = parseCard(items.isEmpty() ? fallbackCard : items.get(0).card());
        if (card.isEmpty()) {
            return new AgentDynamicState(agentId, State.NOT_FOUND, null);
        }
        AgentCard selectedCard = card.orElseThrow();
        RemoteCatalogEntry entry = new RemoteCatalogEntry(agentId, selectedCard, DEFAULT_TIMEOUT_SECONDS,
                supportsStreaming(selectedCard), candidates, null);
        return new AgentDynamicState(agentId, State.PRESENT, entry);
    }

    private AgentDynamicState upgradeWindowState(String agentId, CardObject fallbackCard) {
        CardObject cardObject = fallbackCard;
        if (cardObject == null) {
            Optional<CardObject> fetched = fetchCard(agentId);
            if (fetched.isEmpty()) {
                return new AgentDynamicState(agentId, State.NOT_FOUND, null);
            }
            cardObject = fetched.orElseThrow();
        }
        Optional<AgentCard> card = parseCard(cardObject);
        if (card.isEmpty()) {
            return new AgentDynamicState(agentId, State.NOT_FOUND, null);
        }
        AgentCard selectedCard = card.orElseThrow();
        RemoteCatalogEntry entry = new RemoteCatalogEntry(agentId, selectedCard, DEFAULT_TIMEOUT_SECONDS,
                supportsStreaming(selectedCard), List.of(), null);
        return new AgentDynamicState(agentId, State.UPGRADE_WINDOW, entry);
    }

    /**
     * Reads the streaming capability off the final selected card (FEAT-062 L2
     * §5.1.1: the card decides the invocation parameters, so the dynamic source
     * must not flatten it to a fixed default). Cards without declared
     * capabilities stay non-streaming.
     *
     * @param card the selected agent card
     * @return whether the card declares streaming support
     */
    private static boolean supportsStreaming(AgentCard card) {
        return card.capabilities() != null && Boolean.TRUE.equals(card.capabilities().streaming());
    }

    private CandidateBuild toCandidates(String agentId, List<CandidateItem> items) {
        if (policy == CallAddressPolicy.DECLARED) {
            return new CandidateBuild(declaredCandidates(agentId, items), List.of());
        }
        List<RemoteInstanceCandidate> candidates = new ArrayList<>();
        Set<String> stale = new LinkedHashSet<>();
        for (CandidateItem item : items) {
            Optional<String> url = resolveEndpoint(item);
            if (url.isEmpty()) {
                stale.add(item.instanceId());
                continue;
            }
            candidates.add(new RemoteInstanceCandidate(item.instanceId(), url.orElseThrow(), item.weight()));
        }
        return new CandidateBuild(List.copyOf(candidates), List.copyOf(stale));
    }

    private List<RemoteInstanceCandidate> declaredCandidates(String agentId, List<CandidateItem> items) {
        Map<String, RemoteInstanceCandidate> collapsed = new LinkedHashMap<>();
        for (CandidateItem item : items) {
            Optional<String> url = declaredUrl(agentId, item.card());
            if (url.isEmpty()) {
                log.warn("Candidate '{}' carries no declared JSON-RPC interface address, skipped", item.instanceId());
                continue;
            }
            collapsed.putIfAbsent(url.orElseThrow(),
                    new RemoteInstanceCandidate(item.instanceId(), url.orElseThrow(), 0));
        }
        return List.copyOf(collapsed.values());
    }

    private Optional<String> resolveEndpoint(CandidateItem item) {
        String cachedUrl = resolveCache.get(item.routeHandle());
        if (cachedUrl != null) {
            return Optional.of(cachedUrl);
        }
        String url;
        try {
            url = resolveHandle(item.routeHandle());
        } catch (NoDynamicValueException e) {
            if (e.status() == 404) {
                return Optional.empty();
            }
            throw new RegistryUnreachableException("Route-handle resolve rejected with status " + e.status(), e);
        }
        resolveCache.put(item.routeHandle(), url);
        return Optional.of(url);
    }

    private String resolveHandle(String routeHandle) {
        ResolveRequest request = new ResolveRequest(routeHandle);
        ResolveResponse response = withRateLimitRetry(
                () -> parse(httpPost(baseUrl + ROUTE_HANDLE_RESOLVE_PATH, toJson(request)), ResolveResponse.class));
        return response.endpointUrl();
    }

    private List<AgentListItem> listAgents() {
        List<AgentListItem> agents = new ArrayList<>();
        String continuationToken = null;
        do {
            String url = agentsUrl(continuationToken);
            AgentListPage page;
            try {
                page = withRateLimitRetry(() -> parse(httpGet(url), AgentListPage.class));
            } catch (NoDynamicValueException e) {
                log.warn("Unified registry agent listing returned status {}; no dynamic values this round",
                        e.status());
                return List.of();
            }
            if (page.agents() != null) {
                agents.addAll(page.agents());
            }
            continuationToken = page.continuationToken();
        } while (continuationToken != null && !continuationToken.isBlank());
        return agents;
    }

    private Optional<CandidatesResponse> fetchCandidates(String agentId) {
        try {
            return Optional.of(
                    withRateLimitRetry(() -> parse(httpGet(instancesUrl(agentId)), CandidatesResponse.class)));
        } catch (NoDynamicValueException e) {
            logNoDynamicValue(agentId, e);
            return Optional.empty();
        }
    }

    private Optional<CardObject> fetchCard(String agentId) {
        try {
            return Optional.of(withRateLimitRetry(() -> parse(httpGet(cardUrl(agentId)), CardObject.class)));
        } catch (NoDynamicValueException e) {
            logNoDynamicValue(agentId, e);
            return Optional.empty();
        }
    }

    private void logNoDynamicValue(String agentId, NoDynamicValueException e) {
        if (e.status() == 404) {
            log.debug("Agent '{}' has no dynamic value in the unified registry (404)", agentId);
            return;
        }
        log.warn("Agent '{}' query returned status {}; treated as no dynamic value: {}", agentId, e.status(),
                e.getMessage());
    }

    private String httpGet(String url) {
        try {
            return restClient.get().uri(url).headers(this::applyHeaders).accept(MediaType.APPLICATION_JSON)
                    .retrieve().body(String.class);
        } catch (HttpStatusCodeException e) {
            throw translate(url, e);
        } catch (RestClientException e) {
            throw new RegistryUnreachableException("GET " + url + " failed: " + e.getMessage(), e);
        }
    }

    private String httpPost(String url, String body) {
        try {
            return restClient.post().uri(url).headers(this::applyHeaders).contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(String.class);
        } catch (HttpStatusCodeException e) {
            throw translate(url, e);
        } catch (RestClientException e) {
            throw new RegistryUnreachableException("POST " + url + " failed: " + e.getMessage(), e);
        }
    }

    private void applyHeaders(HttpHeaders headers) {
        headers.set("X-Tenant-ID", properties.getTenantId());
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + authorizationToken);
    }

    private static String requiredToken(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Unified registry access token must not be null or blank");
        }
        return value;
    }

    private RuntimeException translate(String url, HttpStatusCodeException e) {
        int status = e.getStatusCode().value();
        if (status == 429) {
            return new RateLimitedException("Unified registry rate-limited the call to " + url);
        }
        if (status == 503) {
            return new RegistryUnreachableException("Unified registry backend unavailable (503) for " + url, e);
        }
        if (status >= 400 && status < 500) {
            return new NoDynamicValueException(status, "Unified registry call to " + url + " answered " + status
                    + ": " + e.getResponseBodyAsString());
        }
        return new RegistryUnreachableException("Unified registry call to " + url + " answered " + status, e);
    }

    private <T> T withRateLimitRetry(RateLimitRetryCall<T> call) {
        RateLimitedException last = null;
        for (int attempt = 1; attempt <= RATE_LIMIT_RETRY_ATTEMPTS; attempt++) {
            try {
                return call.call();
            } catch (RateLimitedException e) {
                last = e;
                log.warn("Unified registry rate-limited (429), backing off {}ms before retry {}/{}",
                        RATE_LIMIT_BACKOFF_BASE_MS * attempt, attempt, RATE_LIMIT_RETRY_ATTEMPTS);
                sleepBeforeRetry(RATE_LIMIT_BACKOFF_BASE_MS * attempt);
            }
        }
        throw last;
    }

    private void sleepBeforeRetry(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new RegistryUnreachableException("Interrupted while backing off from rate-limited registry calls",
                    e);
        }
    }

    private static <T> T parse(String body, Class<T> type) {
        try {
            return JsonUtil.fromJson(body, type);
        } catch (JsonProcessingException e) {
            throw new RegistryUnreachableException("Unexpected response payload from unified registry: "
                    + e.getMessage(), e);
        }
    }

    private static String toJson(Object value) {
        try {
            return JsonUtil.toJson(value);
        } catch (JsonProcessingException e) {
            throw new RegistryUnreachableException("Failed to serialize the unified registry request: "
                    + e.getMessage(), e);
        }
    }

    private static Optional<AgentCard> parseCard(CardObject cardObject) {
        if (cardObject == null || cardObject.rawJson() == null || cardObject.rawJson().isBlank()) {
            return Optional.empty();
        }
        if (!hasRequiredCardFields(cardObject)) {
            log.warn("Skipping malformed agent card '{}' missing required fields", cardObject.name());
            return Optional.empty();
        }
        try {
            return Optional.of(JsonUtil.fromJson(cardObject.rawJson(), AgentCard.class));
        } catch (JsonProcessingException e) {
            log.error("Failed to deserialize the embedded agent card '{}': {}", cardObject.name(), e.getMessage());
            return Optional.empty();
        }
    }

    private static boolean hasRequiredCardFields(CardObject cardObject) {
        try {
            JsonObject tree = JsonParser.parseString(cardObject.rawJson()).getAsJsonObject();
            for (String field : REQUIRED_CARD_FIELDS) {
                JsonElement value = tree.get(field);
                if (value == null || value.isJsonNull()) {
                    return false;
                }
            }
            return true;
        } catch (JsonParseException | IllegalStateException e) {
            return false;
        }
    }

    private static Optional<String> declaredUrl(String agentId, CardObject cardObject) {
        return parseCard(cardObject).flatMap(card -> firstJsonRpcUrl(card)
                .map(url -> normalizeDeclaredUrl(url, agentId)));
    }

    /**
     * Normalizes a card's declared JSON-RPC base address onto the gateway path
     * entry (FEAT-011 L2 §3.8, D7=b): {@code {base}/a2a/agents/{agentId}}. An
     * already path-style hosted address is rewritten in place (idempotent); a
     * trailing {@code /a2a} root-path convention is stripped first; anything
     * else is treated as the bare declared base. A naive append would yield
     * {@code /a2a/a2a/...}, which the gateway does not serve.
     *
     * @param declaredUrl declared JSON-RPC base address of the card
     * @param agentId the entry's logical agent id
     * @return the normalized gateway path-entry address
     */
    private static String normalizeDeclaredUrl(String declaredUrl, String agentId) {
        Matcher hosted = HOSTED_PATH_STYLE.matcher(declaredUrl);
        if (hosted.matches()) {
            return hosted.group(1) + agentId;
        }
        Matcher trailingA2a = TRAILING_A2A.matcher(declaredUrl);
        String base = trailingA2a.matches() ? trailingA2a.group(1) : declaredUrl;
        return TRAILING_SLASH.matcher(base).replaceAll("") + "/a2a/agents/" + agentId;
    }

    private static Optional<String> firstJsonRpcUrl(AgentCard card) {
        if (card == null || card.supportedInterfaces() == null) {
            return Optional.empty();
        }
        return card.supportedInterfaces().stream()
                .filter(iface -> TransportProtocol.JSONRPC.asString().equals(iface.protocolBinding()))
                .findFirst()
                .map(iface -> Utils.buildBaseUrl(iface, null));
    }

    private static String requiredBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Unified registry base URL must not be null or blank");
        }
        return value;
    }

    private String agentsUrl(String continuationToken) {
        String url = baseUrl + AGENTS_PATH + "?limit=" + PAGE_LIMIT;
        if (continuationToken != null && !continuationToken.isBlank()) {
            url = url + "&continuationToken=" + URLEncoder.encode(continuationToken, StandardCharsets.UTF_8);
        }
        return url;
    }

    private String instancesUrl(String agentId) {
        return baseUrl + AGENTS_PATH + "/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/instances";
    }

    private String cardUrl(String agentId) {
        return baseUrl + AGENTS_PATH + "/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/card";
    }

    /**
     * One per-agentId dynamic query state handed to the arbiter.
     */
    public enum State {
        /** Registered with candidates (possibly collapsed in gateway mode). */
        PRESENT,

        /** Card known but zero live instances: the upgrade window. */
        UPGRADE_WINDOW,

        /** No dynamic value (404 or another 4xx answer); the arbiter falls back to static. */
        NOT_FOUND
    }

    /**
     * One agent's dynamic state; the entry is null only for NOT_FOUND.
     *
     * @param agentId target agent identifier
     * @param state the dynamic state of the agent
     * @param entry the catalog entry for PRESENT/UPGRADE_WINDOW states
     */
    public record AgentDynamicState(String agentId, State state, RemoteCatalogEntry entry) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * One dynamic query outcome: availability plus the per-agentId states; on
     * an unavailable service the states are the last cached ones.
     *
     * @param available whether the unified registry service answered this query
     * @param states per-agentId states, possibly empty
     */
    public record DynamicQueryResult(boolean available, List<AgentDynamicState> states) {

        /**
         * Creates an immutable result with a defensively copied state list.
         */
        public DynamicQueryResult {
            states = states == null ? List.of() : List.copyOf(states);
        }
    }

    /**
     * D3 response page: one chunk of registered agents with their cards.
     *
     * @param agents the listed agents of this page
     * @param continuationToken the token to pass through, or null when exhausted
     */
    public record AgentListPage(List<AgentListItem> agents, String continuationToken) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * One D3 list item.
     *
     * @param agentId the registered agent identifier
     * @param card the embedded card object, or null when the server omits it
     */
    public record AgentListItem(String agentId, CardObject card) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * Wire view of the embedded CardObject: only the raw-JSON fallback is
     * consumed, the flat intersection fields stay server-side surface.
     *
     * @param name the card identifier (equals the agentId)
     * @param rawJson the original agent card JSON, guaranteed by the contract
     */
    public record CardObject(String name, String rawJson) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * D1 response envelope.
     *
     * @param agentId the queried agent identifier
     * @param instances the live candidates; empty means the upgrade window
     */
    public record CandidatesResponse(String agentId, List<CandidateItem> instances) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * One D1 candidate entry; the physical endpoint is never carried, only the
     * opaque routeHandle.
     *
     * @param instanceId registry-side instance identifier
     * @param serviceId service grouping identifier
     * @param routeHandle opaque short-lived route reference
     * @param health instance health (always ONLINE on the API surface)
     * @param weight routing weight, zero or below means equal weight
     * @param maxConcurrency per-instance concurrency ceiling
     * @param region deployment region
     * @param frameworkType framework identifier
     * @param contractVersion contract version
     * @param capabilityVersion capability version
     * @param agentName the card display name
     * @param card the embedded card object
     */
    public record CandidateItem(String instanceId, String serviceId, String routeHandle, String health, int weight,
            int maxConcurrency, String region, String frameworkType, String contractVersion,
            String capabilityVersion, String agentName, CardObject card) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * D4 request body.
     *
     * @param routeHandle the opaque route reference to resolve
     */
    public record ResolveRequest(String routeHandle) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * D4 response body.
     *
     * @param instanceId the resolved instance identifier
     * @param endpointUrl the resolved physical JSON-RPC endpoint
     * @param routeKey the server-side route key
     * @param contractVersion the contract version of the instance
     * @param capabilityVersion the capability version of the instance
     */
    public record ResolveResponse(String instanceId, String endpointUrl, String routeKey, String contractVersion,
            String capabilityVersion) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * Internal build outcome of the candidate conversion: the converted
     * candidates plus the instanceIds whose route handles went stale.
     *
     * @param candidates the converted candidates
     * @param staleHandles the instanceIds with stale route handles
     */
    private record CandidateBuild(List<RemoteInstanceCandidate> candidates, List<String> staleHandles) {
        // 兼容形态：仅规范构造器，无额外成员。
    }

    /**
     * 429 answer after the backoff budget is exhausted.
     */
    private static class RateLimitedException extends RuntimeException {
        private RateLimitedException(String message) {
            super(message);
        }
    }

    /**
     * 503/network/other-5xx failure: the service is unavailable this round.
     */
    private static class RegistryUnreachableException extends RuntimeException {
        private RegistryUnreachableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Any 4xx answer: the affected agent carries no dynamic value.
     */
    private static class NoDynamicValueException extends RuntimeException {
        private final int status;

        private NoDynamicValueException(int status, String message) {
            super(message);
            this.status = status;
        }

        private int status() {
            return status;
        }
    }

    /**
     * Minimal call abstraction for the 429 backoff loop.
     *
     * @param <T> the call result type
     */
    @FunctionalInterface
    private interface RateLimitRetryCall<T extends Object> {
        /**
         * Executes the call.
         *
         * @return the call result
         */
        T call();
    }
}
