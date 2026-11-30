/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.self;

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
import com.openjiuwen.rdc.model.AgentRegistryEntry;
import com.openjiuwen.rdc.model.FrameworkType;
import com.openjiuwen.rdc.model.InstanceIdCodec;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.CardSnapshotRow;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.V2ResolveRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Self-backend adapter (FEAT-048 L2 §4.3): the unified API served directly on
 * the existing {@code agent_registry_mvp} store. Owns the v2 identity
 * derivation ({@code i-{sha256(tenant|agent|address|port) 16hex}} with salted
 * collision re-derivation), the agent-level card snapshot write, and the
 * drain-grace-aware D4 resolution. Reads reuse the v1 discovery visibility
 * filter (ONLINE/DEGRADED + heartbeat window), keeping one liveness policy
 * across both faces.
 *
 * @since 0.1.0 (2026)
 */
public class SelfBackendAdapter implements RegistryBackend {
    private static final Logger log = LoggerFactory.getLogger(SelfBackendAdapter.class);

    private static final int MAX_SALT = 8;

    private static final String LIFECYCLE_REMOVED = "REMOVED";

    private static final String LIFECYCLE_DRAINING = "DRAINING";

    private final AgentRegistryRepository repository;

    private final Duration drainingGrace;

    /**
     * Builds the adapter over the shared registry store.
     *
     * @param repository the registry repository (RLS-scoped per tenant)
     * @param drainingGraceSeconds the D4 drain-grace window; a DRAINING
     *        instance keeps resolving until the window elapses
     */
    public SelfBackendAdapter(AgentRegistryRepository repository, int drainingGraceSeconds) {
        if (drainingGraceSeconds < 0) {
            throw new IllegalArgumentException("drainingGraceSeconds must be non-negative");
        }
        this.repository = repository;
        this.drainingGrace = Duration.ofSeconds(drainingGraceSeconds);
    }

    @Override
    public String type() {
        return "self";
    }

    @Override
    public RegisterOutcome register(RegistrationCommand command) {
        String cardName = requireCardName(command);
        String endpointUrl = "http://" + command.address() + ":" + command.port() + command.endpointPath();
        String instanceId = deriveInstanceId(command, endpointUrl);
        repository.upsert(buildEntry(command, cardName, endpointUrl, instanceId), command.agentCardJson());
        repository.upsertCardSnapshot(command.tenantId(), command.agentId(), cardName, command.agentCardJson());
        return new RegisterOutcome(command.agentId(), command.serviceId(), instanceId);
    }

    @Override
    public Optional<HeartbeatOutcome> heartbeat(TenantAgentInstanceRef ref) {
        boolean refreshed = repository.refreshHeartbeatByInstance(ref.tenantId(), ref.agentId(), ref.instanceId());
        return refreshed ? Optional.of(new HeartbeatOutcome(ref.instanceId())) : Optional.empty();
    }

    @Override
    public void deregister(TenantAgentInstanceRef ref) {
        repository.findInstance(ref.tenantId(), ref.agentId(), ref.instanceId())
                .ifPresent(row -> repository.delete(ref.tenantId(), ref.agentId(), row.serviceId(),
                        ref.instanceId()));
    }

    @Override
    public List<BackendInstance> listCandidates(CandidateQuery query) {
        return repository.listByAgentId(query.tenantId(), query.agentId(), query.contractVersion()).stream()
                .map(SelfBackendAdapter::toBackendInstance)
                .toList();
    }

    @Override
    public Optional<CardSnapshot> getCard(TenantCardRef ref) {
        return repository.findCardSnapshot(ref.tenantId(), ref.agentId())
                .or(() -> repository.findInstanceCardFallback(ref.tenantId(), ref.agentId()))
                .map(row -> new CardSnapshot(ref.agentId(), row.agentName(), row.cardJson()));
    }

    @Override
    public CardSnapshotPage listCards(CardPageQuery query) {
        String lastAgentId = decodeToken(query);
        int limit = query.limit() == null ? CardPageQuery.DEFAULT_LIMIT
                : Math.min(query.limit(), CardPageQuery.MAX_LIMIT);
        List<CardSnapshotRow> rows = repository.listCardSnapshots(query.tenantId(), lastAgentId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<CardSnapshotRow> page = hasMore ? rows.subList(0, limit) : rows;
        String nextToken = hasMore
                ? CardPageTokenCodec.encode(query.tenantId(), page.get(page.size() - 1).agentId())
                : null;
        List<CardSnapshot> snapshots = page.stream()
                .map(row -> new CardSnapshot(row.agentId(), row.agentName(), row.cardJson()))
                .toList();
        return new CardSnapshotPage(snapshots, nextToken);
    }

    @Override
    public Optional<RouteResolution> resolve(ResolvedRouteRef ref) {
        return repository.findForV2Resolve(ref.tenantId(), ref.agentId(), ref.serviceId(), ref.instanceId())
                .flatMap(row -> servableDuringDrain(row)
                        ? Optional.of(new RouteResolution(row.endpointUrl(), row.routeKey(), row.contractVersion(),
                                row.capabilityVersion()))
                        : Optional.empty());
    }

    @Override
    public void close() {
        log.debug("SelfBackendAdapter released (stateless adapter, no resources to close)");
    }

    private AgentRegistryEntry buildEntry(RegistrationCommand command, String cardName, String endpointUrl,
            String instanceId) {
        AgentRegistryEntry entry = new AgentRegistryEntry();
        entry.setTenantId(command.tenantId());
        entry.setAgentId(command.agentId());
        entry.setServiceId(command.serviceId());
        entry.setAgentName(cardName);
        entry.setFrameworkType(frameworkType(command.frameworkType()));
        entry.setRouteKey(instanceId);
        entry.setContractVersion(command.contractVersion());
        entry.setCapabilityVersion(command.capabilityVersion());
        entry.setEndpointUrl(endpointUrl);
        entry.setMaxConcurrency(command.maxConcurrency());
        entry.setWeight(command.weight());
        entry.setRegion(command.region());
        InstanceIdCodec.applyTo(entry, instanceId);
        return entry;
    }

    /**
     * Derives the v2 instance identifier with salted collision re-derivation
     * (FEAT-048 L2 §3.3): a candidate id already on file is reused only when
     * it points at the same address:port (idempotent re-registration);
     * otherwise the salt increments. Card path changes keep the identity —
     * the upsert refreshes the endpoint.
     *
     * @param command the registration command carrying tenant/agent identity
     * @param endpointUrl the endpoint URL being registered
     * @return the derived instance identifier
     */
    private String deriveInstanceId(RegistrationCommand command, String endpointUrl) {
        for (int salt = 0; salt <= MAX_SALT; salt++) {
            String candidate = InstanceIdDeriver.derive(
                    command.tenantId(), command.agentId(), command.address(), command.port(),
                    salt == 0 ? "" : String.valueOf(salt));
            Optional<AgentRegistryRepository.InstanceIdentityRow> existing =
                    repository.findInstance(command.tenantId(), command.agentId(), candidate);
            if (existing.isEmpty() || sameAuthority(existing.orElseThrow().endpointUrl(), command.address(),
                    command.port())) {
                return candidate;
            }
            log.warn("Instance id collision on salt {} for agent '{}' in tenant '{}'; re-deriving",
                    salt, command.agentId(), command.tenantId());
        }
        throw new RegistryApiException(RegistryApiException.Code.INTERNAL,
                "instance id derivation exhausted its salt budget for agent '" + command.agentId() + "'", null);
    }

    private boolean servableDuringDrain(V2ResolveRow row) {
        if (LIFECYCLE_REMOVED.equals(row.lifecycleStatus())) {
            return false;
        }
        if (LIFECYCLE_DRAINING.equals(row.lifecycleStatus()) && row.drainingSince() != null
                && Instant.now().isAfter(row.drainingSince().plus(drainingGrace))) {
            return false;
        }
        return true;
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

    private static BackendInstance toBackendInstance(AgentRegistryRepository.RegistryRow row) {
        return new BackendInstance(row.instanceId(), row.serviceId(), row.routeKey(),
                row.weight(), row.maxConcurrency(), row.region(),
                row.frameworkType() == null ? null : row.frameworkType().name(),
                row.contractVersion(), row.capabilityVersion(), row.agentName());
    }

    /**
     * Validates the submitted card (FEAT-048 A1 contract) via the shared
     * backend validation ({@link CardPayloads}): well-formed JSON, carries a
     * textual {@code name}, and that name equals the agentId — the unified
     * face's identity invariant.
     *
     * @param command the registration command carrying the card payload
     * @return the validated card name
     */
    private static String requireCardName(RegistrationCommand command) {
        return CardPayloads.requireCardName(command.agentCardJson(), command.agentId());
    }

    private static FrameworkType frameworkType(String raw) {
        if (raw == null || raw.isBlank()) {
            return FrameworkType.JIUWEN;
        }
        try {
            return FrameworkType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw RegistryApiException.invalidArgument("unknown frameworkType: " + raw);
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
