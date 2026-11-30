/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Use-case orchestration of the unified registry API (FEAT-048 L2 §4.2):
 * applies the registration-path policy, server-side defaults, validation,
 * handle issuance and candidate projection, with zero knowledge of the
 * backing backend implementation.
 *
 * @since 0.1.0 (2026)
 */
public interface RegistryFacade {
    /**
     * A1 — registers (or idempotently refreshes) one instance.
     *
     * @param command the registration request from the API layer
     * @return the registration answer carrying the derived identity and heartbeat policy
     * @throws RegistryApiException on policy, validation, or backend failures
     */
    RegisterResult register(RegistrationCommand command);

    /**
     * A2 — acknowledges one heartbeat.
     *
     * @param ref the instance locator
     * @return the heartbeat answer with the possibly adjusted policy
     * @throws RegistryApiException INSTANCE_NOT_FOUND as the re-registration signal
     */
    HeartbeatResult heartbeat(TenantAgentInstanceRef ref);

    /**
     * A3 — deregisters exactly one instance; idempotent, never touches the card.
     *
     * @param ref the instance locator
     */
    void deregister(TenantAgentInstanceRef ref);

    /**
     * D1 — lists the live candidates of one agent with the embedded card.
     *
     * @param query the candidate query
     * @return the candidate page (404 is expressed as AGENT_NOT_FOUND)
     * @throws RegistryApiException when the agent card does not exist
     */
    CandidatePage listCandidates(CandidateQuery query);

    /**
     * D2 — reads the agent card snapshot.
     *
     * @param ref the card reference
     * @return the embedded card object
     * @throws RegistryApiException AGENT_NOT_FOUND when the card does not exist
     */
    CardObject getCard(TenantCardRef ref);

    /**
     * D3 — lists the tenant's registered agents with their cards, paged.
     *
     * @param query the page query
     * @return the card directory page
     */
    AgentListPage listCards(CardPageQuery query);

    /**
     * D4 — resolves an opaque route handle to the routing facts.
     *
     * @param tenantId the caller tenant
     * @param routeHandle the opaque handle from a D1 answer
     * @return the routing facts
     * @throws RegistryApiException INVALID_ARGUMENT / TENANT_MISMATCH / INSTANCE_NOT_FOUND
     */
    ResolveResult resolve(String tenantId, String routeHandle);
}
