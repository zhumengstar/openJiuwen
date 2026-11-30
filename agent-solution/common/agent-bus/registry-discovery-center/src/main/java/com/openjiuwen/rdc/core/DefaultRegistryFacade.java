/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Default facade implementation (FEAT-048 L2 §3.1/§4.2): guards the
 * registration path, applies the server-side defaults and validation,
 * projects candidates with always-ONLINE health, and maps backend absences
 * to the unified 404 semantics. Zero knowledge of which backend is bound.
 *
 * @since 0.1.0 (2026)
 */
public class DefaultRegistryFacade implements RegistryFacade {
    private static final Logger log = LoggerFactory.getLogger(DefaultRegistryFacade.class);

    private static final Pattern AGENT_ID_PATTERN = Pattern.compile("[\\x21-\\x7E]{1,64}");

    private static final int MIN_PORT = 1;

    private static final int MAX_PORT = 65535;

    private final RegistryBackend backend;

    private final RegistrationPathGuard pathGuard;

    private final HeartbeatPolicy heartbeatPolicy;

    private final RouteHandleIssuer issuer;

    private final CandidateAssembler assembler;

    /**
     * Builds the facade over one backend binding.
     *
     * @param backend the selected backend adapter
     * @param pathGuard the configured registration-path policy
     * @param heartbeatPolicy the issued heartbeat contract
     * @param issuer the route-handle issuer
     */
    public DefaultRegistryFacade(RegistryBackend backend, RegistrationPathGuard pathGuard,
            HeartbeatPolicy heartbeatPolicy, RouteHandleIssuer issuer) {
        this.backend = backend;
        this.pathGuard = pathGuard;
        this.heartbeatPolicy = heartbeatPolicy;
        this.issuer = issuer;
        this.assembler = new CandidateAssembler(issuer);
    }

    @Override
    public RegisterResult register(RegistrationCommand command) {
        pathGuard.assertPushRegistrationAllowed();
        RegistrationCommand normalized = validate(command);
        RegistryBackend.RegisterOutcome outcome = backend.register(normalized);
        return new RegisterResult(outcome.agentId(), outcome.serviceId(), outcome.instanceId(), heartbeatPolicy,
                Instant.now());
    }

    @Override
    public HeartbeatResult heartbeat(TenantAgentInstanceRef ref) {
        requireRef(ref);
        Optional<RegistryBackend.HeartbeatOutcome> outcome = backend.heartbeat(ref);
        if (outcome.isEmpty()) {
            throw RegistryApiException.instanceNotFound("instance '" + ref.instanceId() + "' of agent '"
                    + ref.agentId() + "' is not registered; re-register via A1 (FEAT-048 A2 contract)");
        }
        return new HeartbeatResult(outcome.orElseThrow().instanceId(), heartbeatPolicy, Instant.now());
    }

    @Override
    public void deregister(TenantAgentInstanceRef ref) {
        requireRef(ref);
        backend.deregister(ref);
    }

    @Override
    public CandidatePage listCandidates(CandidateQuery query) {
        requireQuery(query);
        List<RegistryBackend.BackendInstance> rows = backend.listCandidates(query);
        Optional<RegistryBackend.CardSnapshot> card = backend.getCard(
                new TenantCardRef(query.tenantId(), query.agentId(), null));
        if (card.isEmpty()) {
            if (!rows.isEmpty()) {
                log.warn("Agent '{}' has live instances but no readable card in tenant '{}'; "
                        + "serving the agent as absent on the unified surface", query.agentId(), query.tenantId());
            }
            throw RegistryApiException.agentNotFound(
                    "agent '" + query.agentId() + "' does not exist in tenant '" + query.tenantId() + "'");
        }
        if (rows.isEmpty()) {
            return new CandidatePage(query.agentId(), List.of());
        }
        List<CandidateEntry> entries = assembler.assemble(query.tenantId(), query.agentId(), card.orElseThrow(),
                filterByRegion(rows, query.region()));
        return new CandidatePage(query.agentId(), entries);
    }

    @Override
    public CardObject getCard(TenantCardRef ref) {
        if (ref == null || blank(ref.tenantId()) || blank(ref.agentId())) {
            throw RegistryApiException.invalidArgument("tenantId and agentId are required");
        }
        RegistryBackend.CardSnapshot snapshot = backend.getCard(ref)
                .orElseThrow(() -> RegistryApiException.agentNotFound("agent '" + ref.agentId()
                        + "' has no card in tenant '" + ref.tenantId() + "'"));
        return new CardObject(snapshot.agentName(), snapshot.rawJson());
    }

    @Override
    public AgentListPage listCards(CardPageQuery query) {
        if (query == null || blank(query.tenantId())) {
            throw RegistryApiException.invalidArgument("tenantId is required");
        }
        RegistryBackend.CardSnapshotPage page = backend.listCards(query);
        List<AgentListItem> agents = page.snapshots().stream()
                .map(snapshot -> new AgentListItem(snapshot.agentId(),
                        new CardObject(snapshot.agentName(), snapshot.rawJson())))
                .toList();
        return new AgentListPage(agents, page.nextToken());
    }

    @Override
    public ResolveResult resolve(String tenantId, String routeHandle) {
        if (blank(tenantId)) {
            throw RegistryApiException.invalidArgument("tenantId is required");
        }
        RouteHandleIssuer.HandlePayload payload = decodeHandle(routeHandle);
        if (!payload.tenantId().equals(tenantId)) {
            log.warn("Route-handle tenant mismatch: handle tenant '{}' vs caller tenant '{}'",
                    payload.tenantId(), tenantId);
            throw RegistryApiException.tenantMismatch("route handle was not issued to tenant '" + tenantId + "'");
        }
        RegistryBackend.ResolvedRouteRef ref = new RegistryBackend.ResolvedRouteRef(payload.tenantId(),
                payload.agentId(), payload.serviceId(), payload.instanceId(), payload.routeKey(),
                payload.contractVersion(), payload.capabilityVersion(), null);
        RegistryBackend.RouteResolution resolution = backend.resolve(ref)
                .orElseThrow(() -> RegistryApiException.instanceNotFound("route handle no longer resolves; "
                        + "re-query the D1 candidates (instance removed or draining grace expired)"));
        return new ResolveResult(payload.instanceId(), resolution.endpointUrl(), resolution.routeKey(),
                resolution.contractVersion(), resolution.capabilityVersion());
    }

    private RouteHandleIssuer.HandlePayload decodeHandle(String routeHandle) {
        try {
            return issuer.decode(routeHandle);
        } catch (IllegalArgumentException e) {
            throw new RegistryApiException(RegistryApiException.Code.INVALID_ARGUMENT,
                    "route handle is malformed: " + e.getMessage(), e);
        }
    }

    private RegistrationCommand validate(RegistrationCommand command) {
        if (command == null) {
            throw RegistryApiException.invalidArgument("registration body is required");
        }
        if (blank(command.tenantId())) {
            throw RegistryApiException.invalidArgument("tenantId is required");
        }
        if (command.agentId() == null || !AGENT_ID_PATTERN.matcher(command.agentId()).matches()) {
            throw RegistryApiException.invalidArgument("agentId must be 1..64 printable ASCII characters: "
                    + command.agentId());
        }
        if (blank(command.address())) {
            throw RegistryApiException.invalidArgument("address is required (deployment-injected routing fact)");
        }
        if (command.port() < MIN_PORT || command.port() > MAX_PORT) {
            throw RegistryApiException.invalidArgument("port must be within [1, 65535]: " + command.port());
        }
        if (command.weight() < 0 || command.maxConcurrency() < 0) {
            throw RegistryApiException.invalidArgument("weight and maxConcurrency must be non-negative");
        }
        return new RegistrationCommand(command.tenantId(), command.agentId(), command.address(), command.port(),
                blank(command.endpointPath()) ? RegistrationCommand.DEFAULT_ENDPOINT_PATH : command.endpointPath(),
                blank(command.serviceId()) ? command.agentId() : command.serviceId(), command.weight(),
                command.maxConcurrency(), command.region(), command.frameworkType(),
                blank(command.contractVersion()) ? RegistrationCommand.DEFAULT_VERSION : command.contractVersion(),
                blank(command.capabilityVersion()) ? RegistrationCommand.DEFAULT_VERSION
                        : command.capabilityVersion(),
                command.agentCardJson());
    }

    private static List<RegistryBackend.BackendInstance> filterByRegion(List<RegistryBackend.BackendInstance> rows,
            String region) {
        if (blank(region)) {
            return rows;
        }
        return rows.stream().filter(row -> region.equals(row.region())).toList();
    }

    private static void requireRef(TenantAgentInstanceRef ref) {
        if (ref == null || blank(ref.tenantId()) || blank(ref.agentId()) || blank(ref.instanceId())) {
            throw RegistryApiException.invalidArgument("tenantId, agentId and instanceId are required");
        }
    }

    private static void requireQuery(CandidateQuery query) {
        if (query == null || blank(query.tenantId()) || blank(query.agentId())) {
            throw RegistryApiException.invalidArgument("tenantId and agentId are required");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
