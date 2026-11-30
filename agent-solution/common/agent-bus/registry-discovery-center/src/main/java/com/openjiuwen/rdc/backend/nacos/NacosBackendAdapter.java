/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.exception.runtime.NacosRuntimeException;
import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.CardPageQuery;
import com.openjiuwen.rdc.core.CardPageTokenCodec;
import com.openjiuwen.rdc.core.CardPayloads;
import com.openjiuwen.rdc.core.InstanceIdDeriver;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryApiException;
import com.openjiuwen.rdc.core.RegistryBackend;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;
import com.openjiuwen.rdc.core.TenantCardRef;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Nacos backend adapter (FEAT-048 L2 §3.5/§4.5): the unified API served on a
 * Nacos 3.x cluster with no relational store. Data placement — the card face
 * goes through the official AI service (config semantics), instances go
 * through the endpoint registry (server-held connections, redo on reconnect),
 * derived identifiers are never stored (re-derived from the registration
 * inputs, same inputs same value), and every attribute Nacos cannot carry
 * lives in the self-managed meta dataIds of {@link RdcMetaConfigStore}.
 *
 * <p>Registration write order is meta first, naming last (FEAT-048 L2 §3.5)
 * so candidate assembly never sees an endpoint without attributes, and the
 * endpoint version tracks the released card version (the Nacos server merges
 * connection-held endpoints into the card of the same version). Ordered
 * offline has no drain grace (the connection-held instance disappears with
 * its connection) — a recorded divergence from the self backend. Heartbeat
 * freshness is tracked in-memory (the registration stamps the initial entry,
 * every heartbeat refreshes it); an in-adapter sweeper evicts instances that
 * stayed silent beyond the heartbeat TTL by deregistering both their naming
 * endpoint and their meta payload, so a killed runtime no longer lingers as
 * a permanently-ONLINE ghost (closing the dead-instance divergence from the
 * self backend). The freshness table is in-memory on purpose: after an RDC
 * restart it starts empty and the sweeper conservatively evicts only
 * instances it has seen a heartbeat from, while the heartbeat/resolve ghost
 * guard still recovers the opposite orphan direction.
 *
 * @since 0.1.0 (2026)
 */
public class NacosBackendAdapter implements RegistryBackend {
    /**
     * Default heartbeat freshness TTL in millis (D9: heartbeat every 10s,
     * evict after 30s of silence — matches
     * {@code RegistryUnifiedProperties.Heartbeat#ttlSeconds}).
     */
    static final long DEFAULT_HEARTBEAT_TTL_MILLIS = 30_000L;

    /**
     * Default ghost-sweep interval in millis (a third of the TTL, i.e. 10s at
     * the default settings).
     */
    static final long DEFAULT_SWEEP_INTERVAL_MILLIS = 10_000L;

    private static final Logger log = LoggerFactory.getLogger(NacosBackendAdapter.class);

    private static final int MAX_SALT = 8;

    private final NacosNamespaceClients clients;

    private final RdcMetaConfigStore metaStore;

    private final NacosCardConfigPublisher cardPublisher;

    private final NacosInstanceNamingRegistrar registrar;

    /**
     * In-memory heartbeat freshness table: instance ref → epoch millis of the
     * last observed liveness signal (registration or heartbeat). Never
     * persisted — after an RDC restart it starts empty and the sweeper only
     * evicts instances it has seen a freshness signal from.
     */
    private final ConcurrentMap<TenantAgentInstanceRef, Long> heartbeatAtMillis = new ConcurrentHashMap<>();

    /**
     * Silence budget before an instance is evicted as a ghost, in millis.
     */
    private final long heartbeatTtlMillis;

    /**
     * Single-thread daemon sweeper evicting instances silent beyond the TTL;
     * {@code null} when the sweep interval is disabled (test seam).
     */
    private final ScheduledThreadPoolExecutor ghostSweeper;

    /**
     * Builds the adapter over the shared per-tenant client supplier and the
     * Nacos-backed stores, with the default heartbeat freshness settings
     * (30s TTL, 10s sweep).
     *
     * @param clients the tenant-scoped Nacos clients
     * @param metaStore the self-managed meta config store
     * @param cardPublisher the card-face publisher (config semantics)
     * @param registrar the endpoint registrar (naming semantics)
     */
    public NacosBackendAdapter(NacosNamespaceClients clients, RdcMetaConfigStore metaStore,
            NacosCardConfigPublisher cardPublisher, NacosInstanceNamingRegistrar registrar) {
        this(clients, metaStore, cardPublisher, registrar, DEFAULT_HEARTBEAT_TTL_MILLIS,
                DEFAULT_SWEEP_INTERVAL_MILLIS);
    }

    /**
     * Builds the adapter with explicit heartbeat freshness settings. A
     * non-positive sweep interval disables the background sweeper (the sweep
     * stays reachable through {@link #sweepExpiredInstances()} as a test
     * seam); the TTL is clamped to at least zero, meaning "evict on the very
     * next sweep unless heartbeated".
     *
     * @param clients the tenant-scoped Nacos clients
     * @param metaStore the self-managed meta config store
     * @param cardPublisher the card-face publisher (config semantics)
     * @param registrar the endpoint registrar (naming semantics)
     * @param heartbeatTtlMillis silence budget before a ghost eviction
     * @param sweepIntervalMillis background sweep cadence; non-positive disables it
     */
    public NacosBackendAdapter(NacosNamespaceClients clients, RdcMetaConfigStore metaStore,
            NacosCardConfigPublisher cardPublisher, NacosInstanceNamingRegistrar registrar,
            long heartbeatTtlMillis, long sweepIntervalMillis) {
        this.clients = clients;
        this.metaStore = metaStore;
        this.cardPublisher = cardPublisher;
        this.registrar = registrar;
        this.heartbeatTtlMillis = Math.max(0L, heartbeatTtlMillis);
        if (sweepIntervalMillis <= 0) {
            this.ghostSweeper = null;
        } else {
            ScheduledThreadPoolExecutor sweeper = new ScheduledThreadPoolExecutor(1, ghostSweeperThreadFactory());
            sweeper.scheduleWithFixedDelay(this::sweepQuietly, sweepIntervalMillis, sweepIntervalMillis,
                    TimeUnit.MILLISECONDS);
            this.ghostSweeper = sweeper;
        }
    }

    /**
     * Builds the daemon thread factory for the ghost sweeper: named, daemon,
     * and logging uncaught failures instead of killing the JVM (the scheduled
     * task itself guards its retryable faults, so this handler only fires on
     * genuine bugs).
     *
     * @return the configured thread factory
     */
    private static ThreadFactory ghostSweeperThreadFactory() {
        ThreadFactory base = Executors.defaultThreadFactory();
        return runnable -> {
            Thread thread = base.newThread(runnable);
            thread.setName("rdc-nacos-ghost-sweeper");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) -> log
                    .error("Uncaught ghost-sweep failure on thread={}", source.getName(), error));
            return thread;
        };
    }

    /**
     * Runs one ghost sweep, absorbing the retryable Nacos faults so the
     * scheduled task never terminates its own cadence; genuine bugs still
     * reach the thread's uncaught-exception handler.
     */
    private void sweepQuietly() {
        try {
            sweepExpiredInstances();
        } catch (RegistryApiException | NacosRuntimeException | IllegalStateException e) {
            log.warn("Ghost sweep round failed; retained entries are retried next round: {}", e.getMessage());
        }
    }

    /**
     * Evicts every instance whose freshness entry is silent beyond the TTL:
     * the naming endpoint and the meta payload are removed together (the same
     * deregistration path an explicit A3 uses), so D1 candidates and D4
     * resolutions stop returning the dead instance. The freshness entry is
     * only dropped after a successful deregistration, so a failed round is
     * retried by the next sweep. Instances without a freshness entry (never
     * seen since this adapter was built, e.g. right after an RDC restart) are
     * left alone — the conservative direction that pairs with the heartbeat
     * ghost guard recovering the opposite orphan shape.
     */
    void sweepExpiredInstances() {
        long now = System.currentTimeMillis();
        for (Map.Entry<TenantAgentInstanceRef, Long> entry : heartbeatAtMillis.entrySet()) {
            TenantAgentInstanceRef ref = entry.getKey();
            if (now - entry.getValue() < heartbeatTtlMillis) {
                continue;
            }
            // Double-check under contention: a heartbeat landing between the
            // snapshot and this point must win over the eviction.
            Long refreshed = heartbeatAtMillis.get(ref);
            if (refreshed == null || now - refreshed < heartbeatTtlMillis) {
                continue;
            }
            log.info("Evicting ghost instance '{}' of agent '{}' in tenant '{}': no heartbeat within {} ms",
                    ref.instanceId(), ref.agentId(), ref.tenantId(), heartbeatTtlMillis);
            deregister(ref);
            heartbeatAtMillis.remove(ref);
        }
    }

    @Override
    public String type() {
        return "nacos";
    }

    @Override
    public RegisterOutcome register(RegistrationCommand command) {
        String cardName = CardPayloads.requireCardName(command.agentCardJson(), command.agentId());
        String endpointUrl = "http://" + command.address() + ":" + command.port() + command.endpointPath();
        String instanceId = deriveInstanceId(command, endpointUrl);
        // The endpoint registry keys instances under agentName::endpoint.version and the
        // server re-injects them into the card face of the same version, so the endpoint
        // version must track the released card version — not the caller default (§3.5).
        String endpointCapabilityVersion = endpointCapabilityVersion(command.tenantId(), command.agentId(),
                command.agentCardJson());
        // L2 §3.5 write order: meta dataIds first, endpoint (naming) last.
        metaStore.publishInstanceMeta(new RdcMetaConfigStore.InstanceMeta(command.tenantId(), command.agentId(),
                command.serviceId(), cardName, instanceId, endpointUrl, command.address(), command.port(),
                command.endpointPath(), instanceId, command.weight(), command.maxConcurrency(), command.region(),
                command.frameworkType(), command.contractVersion(), command.capabilityVersion(),
                Instant.now().toString()));
        metaStore.publishCardSnapshot(command.tenantId(), command.agentId(), command.agentCardJson());
        metaStore.upsertDirectoryEntry(command.tenantId(), command.agentId(), cardName);
        cardPublisher.publish(command.tenantId(), command.agentId(), command.agentCardJson());
        try {
            registrar.register(command.tenantId(), command.agentId(),
                    new NacosInstanceNamingRegistrar.EndpointSpec(command.tenantId(), command.address(),
                            command.port(), command.endpointPath(), endpointCapabilityVersion,
                            command.contractVersion()));
        } catch (IllegalStateException e) {
            // compensate the meta write so no endpoint-less routing facts survive
            metaStore.removeInstanceMeta(command.tenantId(), command.agentId(), instanceId);
            throw RegistryApiException.backendUnavailable(e.getMessage());
        }
        // Registration stamps the initial freshness entry: instances that never
        // manage a single heartbeat are still evicted once the TTL passes.
        heartbeatAtMillis.put(new TenantAgentInstanceRef(command.tenantId(), command.agentId(), instanceId),
                System.currentTimeMillis());
        return new RegisterOutcome(command.agentId(), command.serviceId(), instanceId);
    }

    @Override
    public Optional<HeartbeatOutcome> heartbeat(TenantAgentInstanceRef ref) {
        Optional<RdcMetaConfigStore.InstanceMeta> meta =
                metaStore.readInstanceMeta(ref.tenantId(), ref.agentId(), ref.instanceId());
        if (meta.isEmpty()) {
            return Optional.empty();
        }
        // Ghost guard on the heartbeat face: a meta payload whose endpoint is
        // no longer live means the connection-held instance died with an RDC
        // restart — answer absent so the runtime re-registers instead of
        // heartbeating a ghost forever (no freshness write either way). Unlike
        // resolve, no pending-local-accept exception here: a heartbeat hitting
        // the registration propagation window re-registers idempotently, which
        // is the correct self-heal, while a real ghost must not be kept alive.
        RdcMetaConfigStore.InstanceMeta facts = meta.orElseThrow();
        boolean stillLive = registrar.listLiveEndpoints(ref.tenantId(), ref.agentId()).stream()
                .anyMatch(endpoint -> endpoint.address().equalsIgnoreCase(facts.address())
                        && endpoint.port() == facts.port());
        if (!stillLive) {
            return Optional.empty();
        }
        // The guard passed: refresh the freshness entry so the ghost sweeper
        // keeps treating this instance as alive.
        heartbeatAtMillis.put(ref, System.currentTimeMillis());
        return Optional.of(new HeartbeatOutcome(ref.instanceId()));
    }

    @Override
    public void deregister(TenantAgentInstanceRef ref) {
        Optional<RdcMetaConfigStore.InstanceMeta> meta =
                metaStore.readInstanceMeta(ref.tenantId(), ref.agentId(), ref.instanceId());
        if (meta.isEmpty()) {
            log.debug("Deregister ignored: instance '{}' of agent '{}' is not tracked in tenant '{}'",
                    ref.instanceId(), ref.agentId(), ref.tenantId());
            heartbeatAtMillis.remove(ref);
            return;
        }
        RdcMetaConfigStore.InstanceMeta facts = meta.orElseThrow();
        // The server keys endpoints under agentName::endpoint.version and rejects a
        // blank version on the single deregister, so the removal must carry the same
        // version the registration used: the released card version (§3.5) — not the
        // meta's caller-supplied capabilityVersion, which the minimal A1 command
        // leaves null. The card snapshot is agent-level and survives instance removal.
        String endpointCapabilityVersion = endpointCapabilityVersion(ref.tenantId(), ref.agentId(), null);
        registrar.deregister(ref.tenantId(), ref.agentId(),
                new NacosInstanceNamingRegistrar.EndpointSpec(ref.tenantId(), facts.address(), facts.port(),
                        facts.endpointPath(), endpointCapabilityVersion, facts.contractVersion()));
        metaStore.removeInstanceMeta(ref.tenantId(), ref.agentId(), ref.instanceId());
        // Every eviction path (explicit A3 or ghost sweep) drops the freshness
        // entry, so a removed instance cannot linger until its TTL elapses.
        heartbeatAtMillis.remove(ref);
    }

    @Override
    public List<BackendInstance> listCandidates(CandidateQuery query) {
        List<NacosInstanceNamingRegistrar.LiveEndpoint> live =
                registrar.listRoutableEndpoints(query.tenantId(), query.agentId());
        List<BackendInstance> rows = new ArrayList<>();
        for (NacosInstanceNamingRegistrar.LiveEndpoint endpoint : live) {
            Optional<RdcMetaConfigStore.InstanceMeta> meta = resolveMeta(query.tenantId(), query.agentId(), endpoint);
            if (meta.isEmpty()) {
                // D1/D4 consistency: the meta payload is the authoritative fact
                // that this backend accepted the instance. A subscribed endpoint
                // without meta is a lagging snapshot of an already-deregistered
                // (or ghost-evicted) instance — it must not be re-fabricated
                // into a routable candidate (the same rule resolve enforces).
                continue;
            }
            BackendInstance row = toRow(meta.orElseThrow());
            if (matchesContract(query.contractVersion(), row)) {
                rows.add(row);
            }
        }
        return rows;
    }

    @Override
    public Optional<CardSnapshot> getCard(TenantCardRef ref) {
        return metaStore.readCardSnapshot(ref.tenantId(), ref.agentId())
                .map(view -> new CardSnapshot(view.agentId(), view.agentName(), view.rawJson()));
    }

    @Override
    public CardSnapshotPage listCards(CardPageQuery query) {
        String lastAgentId = decodeToken(query);
        int limit = query.limit() == null ? CardPageQuery.DEFAULT_LIMIT
                : Math.min(query.limit(), CardPageQuery.MAX_LIMIT);
        List<String> ids = metaStore.readDirectoryIds(query.tenantId());
        List<String> remaining = lastAgentId == null
                ? ids : ids.stream().filter(id -> id.compareTo(lastAgentId) > 0).toList();
        boolean hasMore = remaining.size() > limit;
        List<String> page = hasMore ? remaining.subList(0, limit) : remaining;
        List<CardSnapshot> snapshots = new ArrayList<>();
        for (String agentId : page) {
            metaStore.readCardSnapshot(query.tenantId(), agentId).ifPresentOrElse(
                    view -> snapshots.add(new CardSnapshot(view.agentId(), view.agentName(), view.rawJson())),
                    () -> log.warn("Card directory entry '{}' has no readable card snapshot in tenant '{}'",
                            agentId, query.tenantId()));
        }
        String nextToken = hasMore
                ? CardPageTokenCodec.encode(query.tenantId(), page.get(page.size() - 1))
                : null;
        return new CardSnapshotPage(snapshots, nextToken);
    }

    @Override
    public Optional<RouteResolution> resolve(RegistryBackend.ResolvedRouteRef ref) {
        Optional<RdcMetaConfigStore.InstanceMeta> meta =
                metaStore.readInstanceMeta(ref.tenantId(), ref.agentId(), ref.instanceId());
        if (meta.isEmpty()) {
            return Optional.empty();
        }
        // Ghost guard: a meta payload without a live endpoint means the
        // connection-held instance is already gone server-side (or the meta
        // is an orphan after an RDC restart) — the handle must stop routing.
        // One bounded exception keeps D1/D4 consistent: an endpoint this
        // process just accepted (registration RPC returned success) stays
        // resolvable until the subscription snapshot first speaks after the
        // accept — the lagging push must not 404 a route the candidate face
        // already lists.
        RdcMetaConfigStore.InstanceMeta facts = meta.orElseThrow();
        boolean stillLive = registrar.listLiveEndpoints(ref.tenantId(), ref.agentId()).stream()
                .anyMatch(endpoint -> endpoint.address().equalsIgnoreCase(facts.address())
                        && endpoint.port() == facts.port())
                || registrar.isPendingLocalAccept(ref.tenantId(), ref.agentId(), facts.address(), facts.port());
        if (!stillLive) {
            return Optional.empty();
        }
        return Optional.of(new RouteResolution(facts.endpointUrl(), facts.routeKey(), facts.contractVersion(),
                facts.capabilityVersion()));
    }

    @Override
    public void close() {
        if (ghostSweeper != null) {
            // Graceful stop: let a sweep in flight finish rather than tearing it
            // down mid-deregister (shutdownNow could strand a half-evicted ghost).
            ghostSweeper.shutdown();
            log.debug("Nacos ghost sweeper stopped");
        }
        registrar.shutdown();
        if (clients instanceof NacosNamespaceClients.SdkNamespaceClients sdk) {
            sdk.close();
            log.debug("NacosBackendAdapter released (scoped Nacos clients shut down)");
        } else {
            log.debug("NacosBackendAdapter released (client lifecycle owned by the wiring)");
        }
    }

    /**
     * Derives the endpoint version both faces agree on (register and deregister,
     * §3.5): the released card version — taken from the submitted payload, or
     * from the stored card snapshot when the caller command carries none — and
     * the L2 default as the last resort. The server keys and validates
     * endpoints under {@code agentName::endpoint.version}, so both faces must
     * produce the same value or the removal request never matches.
     *
     * @param tenantId tenant
     * @param agentId agent
     * @param agentCardJson the registration payload; {@code null} on the deregister face
     * @return the endpoint capability version
     */
    private String endpointCapabilityVersion(String tenantId, String agentId, String agentCardJson) {
        return CardPayloads.readCardVersion(agentCardJson)
                .or(() -> metaStore.readCardSnapshot(tenantId, agentId)
                        .flatMap(view -> CardPayloads.readCardVersion(view.rawJson())))
                .orElse(NacosCardConfigPublisher.DEFAULT_CAPABILITY_VERSION);
    }

    /**
     * Derives the v2 instance identifier with salted collision re-derivation
     * (mirrors the self backend, FEAT-048 L2 §3.3): a derived id already
     * carrying meta is reused only when it points at the same address:port;
     * otherwise the salt increments.
     *
     * @param command the registration command carrying tenant/agent identity
     * @param endpointUrl the endpoint URL being registered
     * @return the derived instance identifier
     */
    private String deriveInstanceId(RegistrationCommand command, String endpointUrl) {
        for (int salt = 0; salt <= MAX_SALT; salt++) {
            String candidate = InstanceIdDeriver.derive(command.tenantId(), command.agentId(), command.address(),
                    command.port(), salt == 0 ? "" : String.valueOf(salt));
            Optional<RdcMetaConfigStore.InstanceMeta> existing =
                    metaStore.readInstanceMeta(command.tenantId(), command.agentId(), candidate);
            if (existing.isEmpty()
                    || sameAuthority(existing.orElseThrow().endpointUrl(), command.address(), command.port())) {
                return candidate;
            }
            log.warn("Instance id collision on salt {} for agent '{}' in tenant '{}'; re-deriving",
                    salt, command.agentId(), command.tenantId());
        }
        throw new RegistryApiException(RegistryApiException.Code.INTERNAL,
                "instance id derivation exhausted its salt budget for agent '" + command.agentId() + "'", null);
    }

    /**
     * Resolves the meta payload of a live endpoint by re-deriving the
     * instance id (salt scan); unknown payloads fall back to the base
     * derivation with the L2 default attributes (weight 100, concurrency 10).
     *
     * @param tenantId tenant scope
     * @param agentId agent name
     * @param endpoint the live endpoint being resolved
     * @return the stored meta payload, or empty when none is on file
     */
    private Optional<RdcMetaConfigStore.InstanceMeta> resolveMeta(String tenantId, String agentId,
            NacosInstanceNamingRegistrar.LiveEndpoint endpoint) {
        for (int salt = 0; salt <= MAX_SALT; salt++) {
            String candidate = InstanceIdDeriver.derive(tenantId, agentId, endpoint.address(), endpoint.port(),
                    salt == 0 ? "" : String.valueOf(salt));
            Optional<RdcMetaConfigStore.InstanceMeta> meta = metaStore.readInstanceMeta(tenantId, agentId, candidate);
            if (meta.isPresent()) {
                return meta;
            }
        }
        log.debug("No meta payload for live endpoint {}:{} of agent '{}' in tenant '{}'; not routable",
                endpoint.address(), endpoint.port(), agentId, tenantId);
        return Optional.empty();
    }

    private BackendInstance toRow(RdcMetaConfigStore.InstanceMeta payload) {
        return new BackendInstance(payload.instanceId(), payload.serviceId(), payload.routeKey(),
                payload.weight(), payload.maxConcurrency(), payload.region(), payload.frameworkType(),
                payload.contractVersion(), payload.capabilityVersion(), payload.agentName());
    }

    private static boolean matchesContract(String contractVersion, BackendInstance row) {
        if (contractVersion == null || contractVersion.isBlank()) {
            return true;
        }
        return contractVersion.equals(row.contractVersion());
    }

    private String decodeToken(CardPageQuery query) {
        try {
            return Optional.ofNullable(query.continuationToken())
                    .filter(token -> !token.isBlank())
                    .map(token -> CardPageTokenCodec.decode(token, query.tenantId()))
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            throw RegistryApiException.invalidArgument("continuation token is invalid: " + e.getMessage());
        }
    }

    private static boolean sameAuthority(String endpointUrl, String address, int port) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(endpointUrl);
            int resolvedPort = uri.getPort() == -1 ? 80 : uri.getPort();
            return address.equalsIgnoreCase(uri.getHost()) && resolvedPort == port;
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
