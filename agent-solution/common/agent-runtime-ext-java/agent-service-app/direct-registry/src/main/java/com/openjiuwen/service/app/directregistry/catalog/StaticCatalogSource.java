/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteInstanceCandidate;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;
import com.openjiuwen.service.spec.paths.A2AServicePaths;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Static catalog source: the extension-replica of the runtime built-in static
 * discovery with frozen semantics (FEAT-062 L2 §4.8). Reads only the global
 * {@code openjiuwen.service.a2a.remote-agents} list (the instance-level keys
 * stay owned by the runtime hosted mechanism), validates with index-based
 * errors, fetches each card once, caches successes permanently, and retries
 * failures every 30s on a single daemon scheduler.
 *
 * <p>Behavior parity with {@code A2AAgentCardDiscovery} is locked by the
 * consistency IT: same validation messages, same fetch URL rule, same retry
 * cadence, and the same configured static candidate per entry (Feature
 * FEAT-062 §6: the candidate URL comes from the static configuration, the
 * card-declared address never becomes the routing target).</p>
 *
 * @since 0.1.4
 */
public class StaticCatalogSource implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(StaticCatalogSource.class);

    private static final String REMOTE_AGENTS_PROPERTY = "openjiuwen.service.a2a.remote-agents";

    private static final long RETRY_INTERVAL_SECONDS = 30L;

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5L;

    private static final Pattern TRAILING_SLASH = Pattern.compile("/$");

    private static final Pattern TRAILING_SLASHES = Pattern.compile("/+$");

    private final A2AProperties properties;

    private final RestClient restClient;

    private final ScheduledExecutorService retryExecutor;

    private final Map<String, RemoteCatalogEntry> cached = new ConcurrentHashMap<>();

    private final Map<String, ScheduledFuture<?>> retryFutures = new ConcurrentHashMap<>();

    /**
     * Constructs the static source and performs the initial fetch of every
     * configured remote agent, mirroring the baseline startup discovery.
     *
     * @param properties the A2A configuration properties carrying the static remotes
     */
    public StaticCatalogSource(A2AProperties properties) {
        this.properties = properties;
        this.restClient = RestClient.create();
        this.retryExecutor = new ScheduledThreadPoolExecutor(1, retryThreadFactory());
        validateRemoteAgents(properties.getRemoteAgents(), REMOTE_AGENTS_PROPERTY);
        for (RemoteAgentProperties remote : properties.getRemoteAgents()) {
            tryDiscover(remote);
        }
    }

    /**
     * Returns the discovered static entries; successfully fetched entries are
     * held permanently and entries with a failed fetch are absent until a
     * retry succeeds.
     *
     * @return the static entries, sorted by agentId
     */
    public List<RemoteCatalogEntry> entries() {
        return cached.values().stream()
                .sorted(Comparator.comparing(RemoteCatalogEntry::agentId))
                .toList();
    }

    /**
     * Cancels pending retries and shuts the retry scheduler down gracefully.
     */
    @Override
    public void close() {
        retryFutures.values().forEach(future -> future.cancel(false));
        retryFutures.clear();
        retryExecutor.shutdown();
        try {
            if (!retryExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                retryExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            retryExecutor.shutdownNow();
        }
    }

    private void tryDiscover(RemoteAgentProperties remote) {
        String key = remote.getName();
        try {
            discoverAndCache(remote);
        } catch (RestClientException e) {
            log.warn("Failed to discover static remote agent '{}', retry every {}s: {}", remote.getName(),
                    RETRY_INTERVAL_SECONDS, e.getMessage());
            retryFutures.put(key, retryExecutor.scheduleWithFixedDelay(retryTask(remote, key),
                    RETRY_INTERVAL_SECONDS, RETRY_INTERVAL_SECONDS, TimeUnit.SECONDS));
        }
    }

    Runnable retryTask(RemoteAgentProperties remote, String key) {
        return () -> {
            try {
                discoverAndCache(remote);
                log.info("Retry successful, discovered static remote agent '{}'", remote.getName());
                cancelRetry(key);
            } catch (RestClientException ex) {
                log.warn("Retry for static remote agent '{}' failed, will retry in {}s: {}", remote.getName(),
                        RETRY_INTERVAL_SECONDS, ex.getMessage());
            }
        };
    }

    private void discoverAndCache(RemoteAgentProperties remote) {
        AgentCard card = fetchCard(remote.getUrl());
        cached.put(remote.getName(), new RemoteCatalogEntry(remote.getName(), card, remote.getTimeoutSeconds(),
                remote.isStreaming(), staticCandidates(remote, card), remote.getTls()));
        log.info("Discovered static remote agent '{}'", remote.getName());
    }

    private void cancelRetry(String key) {
        ScheduledFuture<?> future = retryFutures.remove(key);
        if (future != null) {
            future.cancel(false);
        }
    }

    AgentCard fetchCard(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be null or blank");
        }
        String cardUrl = TRAILING_SLASH.matcher(baseUrl).replaceAll("") + "/.well-known/agent-card.json";
        return restClient.get().uri(cardUrl).accept(MediaType.APPLICATION_JSON).retrieve().body(AgentCard.class);
    }

    private static void validateRemoteAgents(List<RemoteAgentProperties> remotes, String prefix) {
        for (int index = 0; index < remotes.size(); index++) {
            RemoteAgentProperties remote = remotes.get(index);
            String propertyPrefix = prefix + "[" + index + "]";
            if (remote.getName() == null || remote.getName().isBlank()) {
                throw new IllegalStateException("Invalid A2A remote agent configuration: " + propertyPrefix
                        + ".name must not be null or blank");
            }
            if (remote.getUrl() == null || remote.getUrl().isBlank()) {
                throw new IllegalStateException("Invalid A2A remote agent configuration: " + propertyPrefix
                        + ".url must not be null or blank");
            }
        }
    }

    /**
     * Builds the explicit static candidate list from the configured remote
     * address (Feature FEAT-062 §6: the routing address comes only from the
     * static configuration — a card-declared address never becomes the
     * routing target). The configured URL is the card base URL (the same
     * address {@link #fetchCard} hangs the well-known card path off); the
     * card only gates transport compatibility or completes the JSON-RPC
     * mount path of that same address.
     *
     * @param remote the configured static remote agent
     * @param card the discovered agent card
     * @return the one-element candidate list, or empty when the card carries
     *         no JSON-RPC interface
     */
    private static List<RemoteInstanceCandidate> staticCandidates(RemoteAgentProperties remote, AgentCard card) {
        boolean jsonRpcCompatible = card != null && card.supportedInterfaces() != null
                && card.supportedInterfaces().stream().anyMatch(iface ->
                        TransportProtocol.JSONRPC.asString().equals(iface.protocolBinding()));
        if (!jsonRpcCompatible) {
            return List.of();
        }
        return List.of(new RemoteInstanceCandidate("", jsonRpcEndpoint(remote.getUrl(), card), 0));
    }

    /**
     * Derives the JSON-RPC endpoint of a static remote from its configured
     * card base URL. When the card's JSON-RPC interface URL points back at
     * the configured origin it corroborates the configuration and only
     * completes the JSON-RPC mount path — that keeps path-prefixed bases and
     * remotes with a non-default {@code json-rpc-path} routable, while a
     * configured path that already carries the mount path (e.g. a hosted
     * agent path) stays verbatim. A card declaring a foreign address is
     * ignored and the configured address is kept as-is (a bare root gains
     * the default mount path).
     *
     * @param configuredUrl the configured card base URL of the remote
     * @param card the discovered agent card
     * @return the JSON-RPC endpoint URL used as the static routing target
     */
    static String jsonRpcEndpoint(String configuredUrl, AgentCard card) {
        String configured = TRAILING_SLASHES.matcher(configuredUrl).replaceAll("");
        URI configuredUri = URI.create(configured);
        String configuredPath = configuredUri.getRawPath() == null ? "" : configuredUri.getRawPath();
        String cardPath = corroboratedMountPath(card, configuredUri);
        if (hasTrailingSegment(configuredPath, cardPath)) {
            return configured;
        }
        if (hasLeadingSegment(cardPath, configuredPath)) {
            return configured + cardPath.substring(configuredPath.length());
        }
        return configuredPath.isEmpty()
                ? configured + A2AServicePaths.A2A_JSONRPC_NO_SLASH
                : configured;
    }

    /**
     * Returns the mount path of the card's first JSON-RPC interface URL whose
     * origin equals the configured origin, or an empty string when no
     * JSON-RPC interface URL corroborates the configuration.
     *
     * @param card the discovered agent card
     * @param configuredUri the parsed configured card base URL
     * @return the corroborated mount path, or an empty string
     */
    private static String corroboratedMountPath(AgentCard card, URI configuredUri) {
        return card.supportedInterfaces().stream()
                .filter(iface -> TransportProtocol.JSONRPC.asString().equals(iface.protocolBinding()))
                .map(AgentInterface::url)
                .filter(url -> url != null && !url.isBlank())
                .map(url -> mountPathOf(url, configuredUri))
                .filter(path -> !path.isEmpty())
                .findFirst()
                .orElse("");
    }

    /**
     * Returns the trailing-slash-stripped path of the given card URL when it
     * points at the configured origin, or an empty string otherwise.
     *
     * @param url the card-declared interface URL
     * @param configuredUri the parsed configured card base URL
     * @return the card mount path, or an empty string
     */
    private static String mountPathOf(String url, URI configuredUri) {
        try {
            URI uri = URI.create(url);
            if (!sameOrigin(uri, configuredUri)) {
                return "";
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            while (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            return "/".equals(path) ? "" : path;
        } catch (IllegalArgumentException malformedCardUrl) {
            return "";
        }
    }

    /**
     * Checks whether both URLs share scheme, host, and effective port.
     *
     * @param left one parsed URL
     * @param right the other parsed URL
     * @return true when both point at the same origin
     */
    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme() != null && left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost() != null && left.getHost().equalsIgnoreCase(right.getHost())
                && effectivePort(left) == effectivePort(right);
    }

    /**
     * Resolves the effective port of a URL, defaulting per scheme when absent.
     *
     * @param uri the parsed URL
     * @return the explicit or scheme-default port
     */
    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * Checks whether the path ends with the segment on a path-segment
     * boundary.
     *
     * @param path the path to inspect
     * @param segment the trailing segment to look for
     * @return true when the path carries the segment as its tail
     */
    private static boolean hasTrailingSegment(String path, String segment) {
        return !segment.isEmpty() && path.endsWith(segment)
                && (path.length() == segment.length()
                    || path.charAt(path.length() - segment.length() - 1) == '/');
    }

    /**
     * Checks whether the path extends the prefix on a path-segment boundary.
     *
     * @param path the path to inspect
     * @param prefix the leading prefix to look for
     * @return true when the path starts with the prefix segment
     */
    private static boolean hasLeadingSegment(String path, String prefix) {
        return !path.isEmpty() && path.startsWith(prefix)
                && (prefix.isEmpty() || path.length() == prefix.length()
                    || path.charAt(prefix.length()) == '/');
    }

    private static ThreadFactory retryThreadFactory() {
        ThreadFactory defaultFactory = Executors.defaultThreadFactory();
        return runnable -> {
            Thread thread = defaultFactory.newThread(runnable);
            thread.setName("a2a-static-catalog-retry");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler(
                    (t, ex) -> log.error("Uncaught exception in static catalog retry thread", ex));
            return thread;
        };
    }
}
