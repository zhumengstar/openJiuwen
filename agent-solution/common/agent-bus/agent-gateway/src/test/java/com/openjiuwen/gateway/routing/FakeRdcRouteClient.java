/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import java.util.List;

/**
 * Test double for {@link RdcRouteClient} used by module-integration tests
 * (S2 / S5). Configurable candidates + resolve endpoint (or resolve failure /
 * arbitrary routing exception for the FEAT-048 400 projection), the registered
 * agent card (FEAT-011 L2 §2.9 discovery data source), and records the
 * last queried tenant/agent for assertions.
 *
 * @since 0.1.0
 */
public class FakeRdcRouteClient implements RdcRouteClient {
    private List<AgentCardRoute> candidates = List.of();
    private ResolvedRoute resolved = null;
    private boolean searchFails;
    private RouteClientException searchThrowable;
    private RouteClientException resolveThrowable;
    private RouteClientException cardThrowable;
    private String agentCard;
    private String lastTenantId;
    private String lastAgentId;
    private String lastCardAgentId;

    /**
     * Configure the candidates returned by the next search.
     *
     * @param candidates candidate list
     */
    public void setCandidates(List<AgentCardRoute> candidates) {
        this.candidates = candidates;
    }

    /**
     * Configure the endpoint a resolve returns; {@code null} means resolve fails.
     *
     * @param resolved resolved endpoint, or {@code null} to fail resolve
     */
    public void setResolved(ResolvedRoute resolved) {
        this.resolved = resolved;
    }

    /**
     * Configure the next search to throw {@link RouteResolutionException} (simulating
     * RDC network failure / empty cache), so the Router's search-stage catch is exercised.
     *
     * @param searchFails true to fail the next search
     */
    public void setSearchFails(boolean searchFails) {
        this.searchFails = searchFails;
    }

    /**
     * Configure the next search to throw an arbitrary routing exception (FEAT-048:
     * e.g. {@code MalformedRouteHandleException} / {@code TenantScopeViolationException}
     * to exercise the global 400 projection). Takes precedence over {@link #setSearchFails}.
     *
     * @param throwable exception to throw, or {@code null} to clear
     */
    public void setSearchThrowable(RouteClientException throwable) {
        this.searchThrowable = throwable;
    }

    /**
     * Configure the next resolve to throw an arbitrary routing exception (FEAT-048:
     * e.g. {@code MalformedRouteHandleException} for the 400 projection, or a
     * mid-stream SSE-bridge FAILED fold). Takes precedence over the unconfigured failure.
     *
     * @param throwable exception to throw, or {@code null} to clear
     */
    public void setResolveThrowable(RouteClientException throwable) {
        this.resolveThrowable = throwable;
    }

    /**
     * Configure the registered agent card returned by {@link #getAgentCard};
     * {@code null} (default) means the card is not registered (404).
     *
     * @param agentCard card JSON body, or {@code null} to simulate a miss
     */
    public void setAgentCard(String agentCard) {
        this.agentCard = agentCard;
    }

    /**
     * Configure {@link #getAgentCard} to throw an arbitrary route client
     * exception (e.g. {@link AgentCardNotFoundException} for the same-shape
     * 404, or the gateway's {@code RouteResolutionException} for the 503
     * projection). Takes precedence over the configured card.
     *
     * @param throwable exception to throw, or {@code null} to clear
     */
    public void setCardThrowable(RouteClientException throwable) {
        this.cardThrowable = throwable;
    }

    /**
     * Return the tenant id recorded from the last search call.
     *
     * @return the tenant id of the last search
     */
    public String lastTenantId() {
        return lastTenantId;
    }

    /**
     * Return the agent id recorded from the last search call.
     *
     * @return the agent id of the last search
     */
    public String lastAgentId() {
        return lastAgentId;
    }

    /**
     * Return the agent id recorded from the last read-card call.
     *
     * @return the agent id of the last card read
     */
    public String lastCardAgentId() {
        return lastCardAgentId;
    }

    /**
     * Clear recorded search arguments (so tests asserting "no search" start clean).
     */
    public void reset() {
        this.lastTenantId = null;
        this.lastAgentId = null;
        this.lastCardAgentId = null;
    }

    @Override
    public List<AgentCardRoute> searchInstancesByAgentId(String tenantId, String agentId) {
        this.lastTenantId = tenantId;
        this.lastAgentId = agentId;
        if (searchThrowable != null) {
            throw searchThrowable;
        }
        if (searchFails) {
            throw new RouteResolutionException("fake search failure");
        }
        return candidates;
    }

    @Override
    public ResolvedRoute resolveRouteHandle(String routeHandle, String tenantId) {
        if (resolveThrowable != null) {
            throw resolveThrowable;
        }
        if (resolved == null) {
            throw new RouteResolutionException("fake resolve not configured");
        }
        return resolved;
    }

    @Override
    public String getAgentCard(String agentId) {
        this.lastCardAgentId = agentId;
        if (cardThrowable != null) {
            throw cardThrowable;
        }
        if (agentCard == null) {
            throw new AgentCardNotFoundException("fake agent card not configured for " + agentId);
        }
        return agentCard;
    }
}
