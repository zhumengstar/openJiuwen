/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.ai.constant.AiConstants;
import com.alibaba.nacos.api.ai.listener.AbstractNacosAgentCardListener;
import com.alibaba.nacos.api.ai.listener.NacosAgentCardEvent;
import com.alibaba.nacos.api.ai.model.a2a.AgentCardDetailInfo;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import com.alibaba.nacos.api.ai.model.a2a.AgentInterface;
import com.alibaba.nacos.api.exception.NacosException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Instance registrar of the nacos backend (FEAT-048 L2 §3.5): registers and
 * deregisters endpoints through the official AI service
 * ({@code registerAgentEndpoint} / {@code deregisterAgentEndpoint}). The
 * Nacos server holds the client connection and maintains endpoint liveness
 * itself (temporary-instance semantics); on connection loss the SDK redo
 * queue replays the registrations — consumers never see connection details.
 *
 * <p>Every membership change re-issues the agent's FULL endpoint set as one
 * batch registration: the connection-held client keeps a single instance slot
 * per (connection, service), so per-endpoint registrations would overwrite
 * each other and only the last instance of an agent would survive. The redo
 * cache is keyed by agent name too — the batch wrapper carries the whole set,
 * which is exactly what a reconnect replay needs. Emptying the set falls back
 * to the single-endpoint deregister (the server drops the whole service slot).
 *
 * <p>Live endpoints are read subscription-backed: the first read subscribes
 * to the agent card (SERVICE view) and afterwards the listener keeps a local
 * snapshot current, so steady-state candidate assembly never round-trips to
 * Nacos. The candidate read face ({@link #listRoutableEndpoints}) merges the
 * endpoints this process has just registered successfully as an authoritative
 * local supplement, so a caller-side discovery never lags behind its own
 * registration inside the discovery TTL (the push update is not guaranteed to
 * land first); the ghost-guard faces ({@link #listLiveEndpoints}) keep the
 * pure subscription truth. The resolve guard honors one bounded exception: a
 * locally accepted endpoint stays trusted ({@link #isPendingLocalAccept}) until
 * the snapshot first speaks after the accept, so a route resolution never lags
 * behind this process' own successful registration either.
 *
 * <p>Card pushes carry no namespace on Nacos 3.2.4 (the change event payload
 * has no tenant field and the notifier dispatch key is agentName+version), so
 * a listener never trusts the pushed payload: every event only schedules a
 * scoped re-read through this listener's own tenant client. A read answering
 * absent means the agent card was deleted; a failed read keeps the previous
 * snapshot and the next event retries the alignment.
 *
 * @since 0.1.0 (2026)
 */
public class NacosInstanceNamingRegistrar {
    private static final Logger log = LoggerFactory.getLogger(NacosInstanceNamingRegistrar.class);

    private final NacosNamespaceClients clients;

    private final Map<String, AgentCardDetailInfo> liveCards = new ConcurrentHashMap<>();

    private final Map<String, Boolean> subscribed = new ConcurrentHashMap<>();

    // tenantId\0agentId → (endpointKey → endpoint): the source of truth for the
    // batch re-issues; a fresh RDC process starts empty, matching the connection
    // loss that removed the server-side instances.
    private final Map<String, Map<String, AgentEndpoint>> endpointSets = new ConcurrentHashMap<>();

    // tenantId\0agentId → (endpointKey → endpoint): endpoints this process has
    // successfully registered and not yet removed, exposed as the immediate
    // supplement of the subscription-backed read face.
    private final Map<String, Map<String, LiveEndpoint>> localAccepted = new ConcurrentHashMap<>();

    // tenantId\0agentId → (endpointKey → snapshot generation at accept): an
    // accept is trusted by the resolve guard only while the snapshot has not
    // spoken since — the next listener-driven update either confirms the
    // endpoint live or shows it gone, and both then read the pure truth.
    private final Map<String, Map<String, Long>> localAcceptedGenerations = new ConcurrentHashMap<>();

    // agent snapshot key → generation counter: bumped on every listener-driven
    // snapshot reload, so an accept recorded before the bump can be told apart
    // from a snapshot that has already judged the endpoint.
    private final Map<String, AtomicLong> snapshotGenerations = new ConcurrentHashMap<>();

    // reload coalescing mark per card key: one in-flight or queued re-read per
    // key, further events during that window are absorbed by the next event.
    private final Map<String, Boolean> reloadQueued = new ConcurrentHashMap<>();

    private final ThreadPoolExecutor reloadExecutor;

    /**
     * Builds the registrar over the per-tenant client supplier.
     *
     * @param clients the tenant-scoped Nacos clients
     */
    public NacosInstanceNamingRegistrar(NacosNamespaceClients clients) {
        this.clients = clients;
        this.reloadExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), reloadThreadFactory());
    }

    /**
     * Builds the daemon thread factory for the scoped card re-reads: named,
     * daemon, and logging uncaught failures instead of killing the JVM (the
     * reload task itself guards the retryable Nacos faults, so this handler
     * only fires on genuine bugs).
     *
     * @return the configured thread factory
     */
    private static ThreadFactory reloadThreadFactory() {
        ThreadFactory base = Executors.defaultThreadFactory();
        return runnable -> {
            Thread thread = base.newThread(runnable);
            thread.setName("rdc-nacos-card-reload");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) -> log
                    .error("Uncaught card reload failure on thread={}", source.getName(), error));
            return thread;
        };
    }

    /**
     * Stops the scoped re-read executor (best-effort; idempotent). Called when
     * the owning backend releases its Nacos clients.
     */
    public void shutdown() {
        reloadExecutor.shutdown();
    }

    /**
     * One endpoint registration input (the attributes carried by the unified
     * A1 command; Nacos 3.2.4 has no weight/metadata on endpoints — those
     * live in {@link RdcMetaConfigStore}).
     *
     * @param tenantId tenant annotation (transparent note, not an isolation boundary)
     * @param address registered address
     * @param port registered port
     * @param endpointPath A2A endpoint path
     * @param capabilityVersion card business version
     * @param contractVersion A2A protocol version
     */
    public record EndpointSpec(String tenantId, String address, int port, String endpointPath,
            String capabilityVersion, String contractVersion) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * One live endpoint from the subscription snapshot.
     *
     * @param address endpoint address
     * @param port endpoint port
     * @param url the routable endpoint URL from the card interface
     * @param capabilityVersion card business version
     * @param contractVersion A2A protocol version
     */
    public record LiveEndpoint(String address, int port, String url, String capabilityVersion,
            String contractVersion) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Registers one endpoint and re-issues the agent's full endpoint set as
     * one batch registration (server-side temporary instances; connection-held).
     *
     * @param tenantId tenant
     * @param agentId agent (Nacos storage key)
     * @param spec endpoint attributes
     */
    public void register(String tenantId, String agentId, EndpointSpec spec) {
        AgentEndpoint endpoint = toEndpoint(spec);
        String key = setKey(tenantId, agentId);
        Map<String, AgentEndpoint> endpoints = endpointSets.computeIfAbsent(key,
                ignored -> new ConcurrentHashMap<>());
        endpoints.put(endpointKey(endpoint), endpoint);
        try {
            clients.forTenant(tenantId).aiService().registerAgentEndpoint(agentId, endpoints.values());
        } catch (NacosException e) {
            endpoints.remove(endpointKey(endpoint), endpoint);
            throw new IllegalStateException("Nacos agent endpoint registration failed for agentId=" + agentId, e);
        }
        // Registration succeeded: the endpoint enters the immediate local read
        // face so the caller-side discovery converges without waiting for the
        // subscription push (Feature FEAT-062 §5.1.2, online ≤ discovery TTL).
        // The accept is stamped with the current snapshot generation so the
        // resolve guard can trust it exactly until the snapshot speaks.
        localAccepted.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>())
                .put(endpointKey(endpoint), toLiveEndpoint(spec));
        localAcceptedGenerations.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>())
                .put(endpointKey(endpoint), snapshotGeneration(key));
    }

    /**
     * Removes one endpoint from the agent's set; unknown endpoints are ignored
     * (idempotent). A non-empty remainder is re-issued as one batch (the
     * server drops the whole service slot on a single deregister); an emptied
     * set falls back to the single-endpoint deregister.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param spec endpoint attributes (must match the registration identity)
     */
    public void deregister(String tenantId, String agentId, EndpointSpec spec) {
        AgentEndpoint endpoint = toEndpoint(spec);
        Map<String, AgentEndpoint> endpoints = endpointSets.get(setKey(tenantId, agentId));
        if (endpoints == null || endpoints.remove(endpointKey(endpoint)) == null) {
            return;
        }
        // the local read face follows the membership set: a removed endpoint
        // stops being served even if the subscription snapshot still carries it
        Map<String, LiveEndpoint> accepted = localAccepted.get(setKey(tenantId, agentId));
        if (accepted != null) {
            accepted.remove(endpointKey(endpoint));
        }
        Map<String, Long> acceptedGenerations = localAcceptedGenerations.get(setKey(tenantId, agentId));
        if (acceptedGenerations != null) {
            acceptedGenerations.remove(endpointKey(endpoint));
        }
        try {
            if (endpoints.isEmpty()) {
                endpointSets.remove(setKey(tenantId, agentId));
                clients.forTenant(tenantId).aiService().deregisterAgentEndpoint(agentId, endpoint);
            } else {
                clients.forTenant(tenantId).aiService().registerAgentEndpoint(agentId, endpoints.values());
            }
        } catch (NacosException e) {
            throw new IllegalStateException("Nacos agent endpoint deregistration failed for agentId=" + agentId, e);
        }
    }

    /**
     * Lists the live endpoints of one agent from the subscription snapshot —
     * the server-side truth face. Ghost guards (resolve / heartbeat) must read
     * this face: an endpoint accepted locally but already gone server-side has
     * to stop routing. The resolve guard additionally honors a still-pending
     * local accept ({@link #isPendingLocalAccept}) for the window before the
     * snapshot first reflects the registration.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @return the live, routable endpoints; empty when the agent is absent
     */
    public List<LiveEndpoint> listLiveEndpoints(String tenantId, String agentId) {
        String key = setKey(tenantId, agentId);
        ensureSubscribed(tenantId, agentId, key);
        AgentCardDetailInfo card = liveCards.get(key);
        if (card == null) {
            return List.of();
        }
        return mapInterfaces(card);
    }

    /**
     * Lists the routable endpoints of one agent: the subscription snapshot
     * merged with the endpoints this process has accepted and not yet removed,
     * de-duplicated by endpoint URL (subscription first). The candidate read
     * face uses this view so a caller-side discovery converges inside the
     * discovery TTL without waiting for the subscription push.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @return the merged routable endpoints; empty when the agent is absent
     */
    public List<LiveEndpoint> listRoutableEndpoints(String tenantId, String agentId) {
        String key = setKey(tenantId, agentId);
        Map<String, LiveEndpoint> merged = new LinkedHashMap<>();
        for (LiveEndpoint endpoint : listLiveEndpoints(tenantId, agentId)) {
            merged.putIfAbsent(endpoint.url(), endpoint);
        }
        Map<String, LiveEndpoint> accepted = localAccepted.get(key);
        if (accepted != null) {
            for (LiveEndpoint endpoint : accepted.values()) {
                merged.putIfAbsent(endpoint.url(), endpoint);
            }
        }
        return List.copyOf(merged.values());
    }

    /**
     * Reports whether one endpoint is a pending local accept the resolve ghost
     * guard may still trust: the endpoint was accepted by this process and the
     * subscription snapshot has not delivered any listener-driven update since
     * the accept. The next snapshot update either confirms the endpoint live
     * (the guard then reads it from the pure subscription truth) or shows it
     * gone (the guard stops routing), so the trust window never outlives the
     * snapshot's first word after the accept.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param address endpoint address
     * @param port endpoint port
     * @return true when the endpoint is a pending local accept
     */
    public boolean isPendingLocalAccept(String tenantId, String agentId, String address, int port) {
        String key = setKey(tenantId, agentId);
        Map<String, LiveEndpoint> accepted = localAccepted.get(key);
        Map<String, Long> generations = localAcceptedGenerations.get(key);
        if (accepted == null || generations == null) {
            return false;
        }
        long currentGeneration = snapshotGeneration(key);
        for (Map.Entry<String, LiveEndpoint> entry : accepted.entrySet()) {
            Long acceptedGeneration = generations.get(entry.getKey());
            if (acceptedGeneration == null || acceptedGeneration.longValue() != currentGeneration) {
                continue;
            }
            LiveEndpoint endpoint = entry.getValue();
            if (endpoint.address().equalsIgnoreCase(address) && endpoint.port() == port) {
                return true;
            }
        }
        return false;
    }

    private long snapshotGeneration(String key) {
        AtomicLong generation = snapshotGenerations.get(key);
        return generation == null ? 0L : generation.get();
    }

    private void ensureSubscribed(String tenantId, String agentId, String key) {
        subscribed.computeIfAbsent(key, ignored -> {
            try {
                // subscribeAgentCard answers the current card immediately; the
                // listener keeps the snapshot current from push updates (via a
                // scoped re-read, never the pushed payload itself).
                AgentCardDetailInfo current = clients.forTenant(tenantId).aiService()
                        .subscribeAgentCard(agentId, "", new SnapshotListener(tenantId, agentId, key));
                if (current != null) {
                    liveCards.put(key, current);
                }
            } catch (NacosException e) {
                throw new IllegalStateException(
                        "Nacos agent card subscription failed for agentId=" + agentId, e);
            }
            return Boolean.TRUE;
        });
    }

    private List<LiveEndpoint> mapInterfaces(AgentCardDetailInfo card) {
        String capabilityVersion = blankToNull(card.getVersion());
        List<AgentInterface> interfaces = card.getSupportedInterfaces();
        List<LiveEndpoint> out = new ArrayList<>();
        if (interfaces == null || interfaces.isEmpty()) {
            return out;
        }
        for (AgentInterface iface : interfaces) {
            if (iface == null || !NacosCardRouting.isRoutable(iface.getUrl())) {
                continue;
            }
            Optional<URI> parsed = parse(iface.getUrl());
            if (parsed.isEmpty()) {
                continue;
            }
            URI uri = parsed.orElseThrow();
            out.add(new LiveEndpoint(uri.getHost(), uri.getPort() == -1 ? 80 : uri.getPort(), iface.getUrl(),
                    capabilityVersion, blankToNull(iface.getProtocolVersion())));
        }
        return out;
    }

    private static Optional<URI> parse(String url) {
        try {
            return Optional.of(new URI(url.trim()));
        } catch (URISyntaxException e) {
            // a malformed interface URL cannot participate in routing
            return Optional.empty();
        }
    }

    private static String setKey(String tenantId, String agentId) {
        return tenantId + '\0' + agentId;
    }

    private static String endpointKey(AgentEndpoint endpoint) {
        return endpoint.getAddress() + ':' + endpoint.getPort() + endpoint.getPath();
    }

    private static AgentEndpoint toEndpoint(EndpointSpec spec) {
        AgentEndpoint endpoint = new AgentEndpoint();
        endpoint.setAddress(spec.address());
        endpoint.setPort(spec.port());
        endpoint.setPath(spec.endpointPath());
        endpoint.setTransport(AiConstants.A2a.A2A_ENDPOINT_DEFAULT_TRANSPORT);
        endpoint.setProtocol(AiConstants.A2a.A2A_ENDPOINT_DEFAULT_PROTOCOL);
        endpoint.setVersion(spec.capabilityVersion());
        endpoint.setProtocolVersion(spec.contractVersion());
        endpoint.setTenant(spec.tenantId());
        endpoint.setSupportTls(false);
        return endpoint;
    }

    private static String blankToNull(String value) {
        return Optional.ofNullable(value).filter(current -> !current.isBlank()).orElse(null);
    }

    /**
     * Projects a registration spec onto the read-face endpoint record: the URL
     * is assembled from the accepted address/port/path, never guessed from the
     * card face.
     *
     * @param spec the accepted registration input
     * @return the read-face endpoint
     */
    private static LiveEndpoint toLiveEndpoint(EndpointSpec spec) {
        String url = "http://" + spec.address() + ":" + spec.port() + spec.endpointPath();
        return new LiveEndpoint(spec.address(), spec.port(), url, spec.capabilityVersion(),
                spec.contractVersion());
    }

    /**
     * Re-reads one agent card through the listener's own tenant-scoped client
     * and replaces the local snapshot: an absent answer removes the snapshot
     * (the card was deleted), a read failure keeps the previous snapshot
     * (conservative direction; the next event retries the alignment). Runs on
     * the dedicated reload executor — never on the SDK notification thread.
     *
     * @param tenantId the listener's tenant scope
     * @param agentId the subscribed agent
     * @param key the snapshot map key of this listener
     */
    private void reloadOwnNamespace(String tenantId, String agentId, String key) {
        try {
            AgentCardDetailInfo own = clients.forTenant(tenantId).aiService().getAgentCard(agentId);
            if (own == null) {
                liveCards.remove(key);
            } else {
                liveCards.put(key, own);
            }
            // the snapshot has spoken: every pending local accept of this agent
            // loses its trusted status from here on
            snapshotGenerations.computeIfAbsent(key, ignored -> new AtomicLong()).incrementAndGet();
        } catch (NacosException failure) {
            if (failure.getErrCode() == NacosException.NOT_FOUND) {
                liveCards.remove(key);
                snapshotGenerations.computeIfAbsent(key, ignored -> new AtomicLong()).incrementAndGet();
                return;
            }
            log.warn("Scoped agent card reload failed, keeping previous snapshot tenant={} agent={}: {}",
                    tenantId, agentId, failure.getMessage());
        }
    }

    /**
     * Keeps the subscription snapshot current from Nacos card pushes. The push
     * event carries no namespace (Nacos 3.2.4) and the notifier dispatches by
     * agentName+version, so a foreign-tenant push would otherwise overwrite
     * this listener's key: the payload is never trusted — each event only
     * schedules one coalesced scoped re-read.
     */
    private final class SnapshotListener extends AbstractNacosAgentCardListener {
        private final String tenantId;

        private final String agentId;

        private final String key;

        private SnapshotListener(String tenantId, String agentId, String key) {
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.key = key;
        }

        @Override
        public void onEvent(NacosAgentCardEvent event) {
            if (reloadQueued.putIfAbsent(key, Boolean.TRUE) == null) {
                reloadExecutor.execute(() -> {
                    reloadQueued.remove(key);
                    reloadOwnNamespace(tenantId, agentId, key);
                });
            }
        }
    }
}
