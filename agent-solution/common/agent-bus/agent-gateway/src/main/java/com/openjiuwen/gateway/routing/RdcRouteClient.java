/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import java.util.List;

/**
 * Gateway's outbound port to the Registry &amp; Discovery Center (FEAT-011 L2
 * §4.5.2 — edge I-02 / resolve). The 730 default implementation calls the RDC
 * HTTP API; tests stub this port. The gateway MUST NOT depend on RDC as an
 * in-process artifact (decision D2 / L2 §1.6: independently deployable).
 *
 * <p>Contract: instance search / route-handle resolve mirror FEAT-016
 * {@code AgentDiscoveryService} over HTTP (SPI-backed); the agent-card read
 * calls the RDC unified API v2 face directly, not via the registry SPI:
 * <ul>
 *   <li>{@code GET /api/registry/instances/{tenantId}/{agentId}} (SPI)</li>
 *   <li>{@code POST /api/registry/route-handle/resolve} (SPI)</li>
 *   <li>{@code GET /v2/agents/{agentId}/card} (direct v2 read-card)</li>
 * </ul>
 *
 * @since 0.1.0
 */
public interface RdcRouteClient {
    /**
     * List routable instances for a known target agent. RDC returns them sorted
     * (weight DESC, last_heartbeat DESC) and already filtered to
     * discoverable health; the gateway picks the first and does not re-filter
     * (FEAT-011 L2 §4.4 P1, decision D3). Empty list when none / invisible.
     *
     * @param tenantId authoritative tenant (G2)
     * @param agentId effective logical target agent
     * @return sorted candidates; empty (never {@code null}) when no route
     */
    List<AgentCardRoute> searchInstancesByAgentId(String tenantId, String agentId);

    /**
     * Resolve an opaque routeHandle to a forward-layer endpoint. Called only by
     * the forward layer; the resolved physical endpoint is never returned to the
     * client / agent (FEAT-011 L2 §0.2 OUT-8).
     *
     * @param routeHandle opaque handle from a candidate
     * @param tenantId authoritative tenant (must match the handle's tenant)
     * @return resolved forward-layer endpoint
     */
    ResolvedRoute resolveRouteHandle(String routeHandle, String tenantId);

    /**
     * Read the registered AgentCard JSON for an agent — direct call against the
     * RDC unified API v2 read-card face (FEAT-048 v2 D2), not via the registry
     * SPI (FEAT-011 L2 §2.9). The gateway only rewrites the returned copy — the
     * registered original card is never modified.
     *
     * @param agentId logical agent id
     * @return the registered AgentCard JSON body
     * @throws AgentCardNotFoundException when no card is registered for the agent
     *             (surfaced as a same-shape 404 without an existence hint)
     */
    String getAgentCard(String agentId);
}
