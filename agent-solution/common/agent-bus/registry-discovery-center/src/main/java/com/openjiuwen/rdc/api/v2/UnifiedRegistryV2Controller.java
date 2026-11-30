/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import com.openjiuwen.rdc.core.AgentListPage;
import com.openjiuwen.rdc.core.CandidatePage;
import com.openjiuwen.rdc.core.CandidateQuery;
import com.openjiuwen.rdc.core.CardObject;
import com.openjiuwen.rdc.core.CardPageQuery;
import com.openjiuwen.rdc.core.HeartbeatResult;
import com.openjiuwen.rdc.core.RegisterResult;
import com.openjiuwen.rdc.core.RegistrationCommand;
import com.openjiuwen.rdc.core.RegistryApiException;
import com.openjiuwen.rdc.core.RegistryFacade;
import com.openjiuwen.rdc.core.ResolveResult;
import com.openjiuwen.rdc.core.TenantAgentInstanceRef;
import com.openjiuwen.rdc.core.TenantCardRef;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/**
 * Unified registry API v2 (FEAT-048 L2 §2.1): A1~A3 registration face, D1~D4
 * discovery face and the S1 watch placeholder, served under {@code /v2}.
 * Tenant comes from {@link TenantContextFilter}; the facade owns validation,
 * defaults, guard policy and handle issuance; the controller is a thin
 * transport adapter.
 *
 * @since 0.1.0 (2026)
 */
@RestController
@RequestMapping("/v2")
public class UnifiedRegistryV2Controller {
    private final RegistryFacade facade;

    /**
     * Builds the controller over the unified facade.
     *
     * @param facade the unified registry facade
     */
    public UnifiedRegistryV2Controller(RegistryFacade facade) {
        this.facade = facade;
    }

    /**
     * A1 — registers (or idempotently refreshes) one instance.
     *
     * @param agentId the registered agent identifier
     * @param body the registration body
     * @param request the inbound request (tenant attribute source)
     * @return the registration answer with the derived identity and
     *         heartbeat policy
     */
    @PostMapping("/agents/{agentId}/instances")
    public RegisterResult register(@PathVariable("agentId") String agentId,
            @RequestBody RegistrationRequestBody body, HttpServletRequest request) {
        if (body == null) {
            throw RegistryApiException.invalidArgument("registration body is required");
        }
        return facade.register(new RegistrationCommand(tenant(request), agentId, body.address(),
                requirePort(body.port()), body.endpointPath(), body.serviceId(),
                orDefault(body.weight(), RegistrationCommand.DEFAULT_WEIGHT),
                orDefault(body.maxConcurrency(), RegistrationCommand.DEFAULT_MAX_CONCURRENCY),
                body.region(), body.frameworkType(), body.contractVersion(), body.capabilityVersion(),
                body.agentCardJson()));
    }

    /**
     * A2 — acknowledges one heartbeat (empty body per the wire contract).
     *
     * @param agentId the agent identifier
     * @param instanceId the instance identifier
     * @param request the inbound request
     * @return the heartbeat answer with the heartbeat policy
     */
    @PutMapping("/agents/{agentId}/instances/{instanceId}/heartbeat")
    public HeartbeatResult heartbeat(@PathVariable("agentId") String agentId,
            @PathVariable("instanceId") String instanceId, HttpServletRequest request) {
        return facade.heartbeat(new TenantAgentInstanceRef(tenant(request), agentId, instanceId));
    }

    /**
     * A3 — deregisters exactly one instance; idempotent 204.
     *
     * @param agentId the agent identifier
     * @param instanceId the instance identifier
     * @param request the inbound request
     * @return 204 with no body
     */
    @DeleteMapping("/agents/{agentId}/instances/{instanceId}")
    public ResponseEntity<Void> deregister(@PathVariable("agentId") String agentId,
            @PathVariable("instanceId") String instanceId, HttpServletRequest request) {
        facade.deregister(new TenantAgentInstanceRef(tenant(request), agentId, instanceId));
        return ResponseEntity.noContent().build();
    }

    /**
     * D1 — lists the live candidates of one agent with the embedded card.
     *
     * @param agentId the agent identifier
     * @param contractVersion optional contract-version filter
     * @param region optional region filter
     * @param request the inbound request
     * @return the candidate page
     */
    @GetMapping("/agents/{agentId}/instances")
    public CandidatePage listCandidates(@PathVariable("agentId") String agentId,
            @RequestParam(name = "contractVersion", required = false) String contractVersion,
            @RequestParam(name = "region", required = false) String region, HttpServletRequest request) {
        return facade.listCandidates(new CandidateQuery(tenant(request), agentId,
                blankToNull(contractVersion), blankToNull(region)));
    }

    /**
     * D2 — reads the agent card snapshot. The {@code version} parameter is
     * accepted for contract compatibility; the v2 snapshot keeps the latest
     * card only (FEAT-048 L2 §5.2).
     *
     * @param agentId the agent identifier
     * @param version optional historical card version (not retained)
     * @param request the inbound request
     * @return the embedded card object
     */
    @GetMapping("/agents/{agentId}/card")
    public CardObject getCard(@PathVariable("agentId") String agentId,
            @RequestParam(name = "version", required = false) String version, HttpServletRequest request) {
        return facade.getCard(new TenantCardRef(tenant(request), agentId, blankToNull(version)));
    }

    /**
     * D3 — lists the tenant's registered agents with their cards, paged.
     *
     * @param limit page size (default 100, max 500)
     * @param continuationToken pass-through next-page token
     * @param request the inbound request
     * @return the card directory page
     */
    @GetMapping("/agents")
    public AgentListPage listCards(@RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "continuationToken", required = false) String continuationToken,
            HttpServletRequest request) {
        return facade.listCards(new CardPageQuery(tenant(request), limit, continuationToken));
    }

    /**
     * D4 — resolves an opaque route handle to the routing facts.
     *
     * @param body the resolve request carrying the handle
     * @param request the inbound request
     * @return the routing facts
     */
    @PostMapping("/route-handle:resolve")
    public ResolveResult resolve(@RequestBody ResolveRequestBody body, HttpServletRequest request) {
        if (body == null || body.routeHandle() == null || body.routeHandle().isBlank()) {
            throw RegistryApiException.invalidArgument("routeHandle is required");
        }
        return facade.resolve(tenant(request), body.routeHandle());
    }

    /**
     * S1 — watch placeholder: this delivery keeps the code table unchanged
     * and answers 400 (FEAT-048 L2 §2.1 S1).
     *
     * @param agentId the agent identifier
     */
    @GetMapping("/agents/{agentId}/instances:watch")
    public void watch(@PathVariable("agentId") String agentId) {
        throw RegistryApiException.capabilityNotSupported(
                "S1 instances:watch is a placeholder in this delivery (agent '" + agentId + "')");
    }

    private static String tenant(HttpServletRequest request) {
        return Optional.ofNullable(request.getAttribute(TenantContextFilter.ATTR_TENANT_ID))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .orElse(null);
    }

    private static int requirePort(Integer port) {
        if (port == null) {
            throw RegistryApiException.invalidArgument("port is required");
        }
        return port;
    }

    private static int orDefault(Integer value, int fallback) {
        return value == null ? fallback : value.intValue();
    }

    private static String blankToNull(String value) {
        return Optional.ofNullable(value).filter(current -> !current.isBlank()).orElse(null);
    }
}
