/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import java.util.List;
import java.util.Optional;

/**
 * Server-side backend adapter SPI (FEAT-048 L2 §4.3): self / nacos
 * differences live only inside implementations and never leak into the API
 * or service layers. Implementations derive the stable instance identifier,
 * own their storage semantics, and translate storage failures into
 * {@link RegistryApiException} (never raw SDK/JDBC types).
 *
 * @since 0.1.0 (2026)
 */
public interface RegistryBackend extends AutoCloseable {
    /**
     * Returns the backend type marker.
     *
     * @return "self" or "nacos"
     */
    String type();

    /**
     * A1 upsert: registers (or idempotently refreshes) one instance and
     * establishes/refreshes the agent card snapshot.
     *
     * @param command the validated registration command with server defaults applied
     * @return the registration outcome carrying the derived stable identity
     * @throws RegistryApiException INVALID_ARGUMENT on card/naming violations,
     *         BACKEND_UNAVAILABLE when the store cannot be reached
     */
    RegisterOutcome register(RegistrationCommand command);

    /**
     * A2 heartbeat: refreshes the instance freshness.
     *
     * @param ref the instance locator
     * @return the outcome, or empty when the instance no longer exists
     *         (the facade maps it to the 404 re-registration signal)
     */
    Optional<HeartbeatOutcome> heartbeat(TenantAgentInstanceRef ref);

    /**
     * A3 deregister: removes exactly one instance; idempotent, the card
     * snapshot is never touched.
     *
     * @param ref the instance locator
     */
    void deregister(TenantAgentInstanceRef ref);

    /**
     * D1 candidate rows of one agent: ONLINE (and self-observation-window)
     * instances only, ordered by weight then freshness.
     *
     * @param query the candidate query
     * @return the backend rows without route handles or embedded cards
     */
    List<BackendInstance> listCandidates(CandidateQuery query);

    /**
     * D2/D1/D3 card read: the agent-level card snapshot.
     *
     * @param ref the card reference
     * @return the snapshot, or empty when the agent card does not exist
     */
    Optional<CardSnapshot> getCard(TenantCardRef ref);

    /**
     * D3 paged card directory of one tenant, keyset-paginated by agentId.
     *
     * @param query the page query
     * @return the page plus the next token, or null when exhausted
     * @throws RegistryApiException INVALID_ARGUMENT on a malformed/foreign token
     */
    CardSnapshotPage listCards(CardPageQuery query);

    /**
     * D4 resolution of one decoded route handle: returns the routing facts
     * or empty when the instance is gone (removed / draining grace expired).
     *
     * @param ref the decoded handle payload, tenant pre-checked by the facade
     * @return the routing facts, or empty when the instance no longer resolves
     */
    Optional<RouteResolution> resolve(ResolvedRouteRef ref);

    /**
     * Releases backend resources (connections/subscriptions); idempotent.
     */
    @Override
    void close();

    /**
     * A1 outcome.
     *
     * @param agentId the registered agent identifier
     * @param serviceId the logical service identifier
     * @param instanceId the derived stable instance identifier
     */
    record RegisterOutcome(String agentId, String serviceId, String instanceId) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * A2 outcome.
     *
     * @param instanceId the acknowledged instance identifier
     */
    record HeartbeatOutcome(String instanceId) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * One backend instance row without routing handle or card — the facade
     * issues the handle and embeds the card snapshot.
     *
     * @param instanceId the derived stable instance identifier
     * @param serviceId the logical service identifier
     * @param routeKey the server-side route key
     * @param weight routing weight (default 100)
     * @param maxConcurrency per-instance concurrency ceiling (default 10)
     * @param region deployment region, or null
     * @param frameworkType framework identifier, or null
     * @param contractVersion contract version, or null
     * @param capabilityVersion capability version, or null
     * @param agentName the card display name
     */
    record BackendInstance(String instanceId, String serviceId, String routeKey, int weight, int maxConcurrency,
            String region, String frameworkType, String contractVersion, String capabilityVersion,
            String agentName) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Agent-level card snapshot (agentId-stable, survives instance removal).
     *
     * @param agentId the agent identifier
     * @param agentName the card display name (equals the agentId)
     * @param rawJson the original agent card JSON
     */
    record CardSnapshot(String agentId, String agentName, String rawJson) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * D3 page of card snapshots.
     *
     * @param snapshots the snapshots of this page, ordered by agentId
     * @param nextToken the opaque next-page token, null when exhausted
     */
    record CardSnapshotPage(List<CardSnapshot> snapshots, String nextToken) {

        /**
         * Copies the snapshot list defensively.
         *
         * @param snapshots the snapshots of this page
         * @param nextToken the opaque next-page token, null when exhausted
         */
        public CardSnapshotPage {
            snapshots = snapshots == null ? List.of() : List.copyOf(snapshots);
        }
    }

    /**
     * Decoded route-handle payload with the resolved routing facts; the
     * facade fills the identity fields from the handle, the backend fills
     * the endpoint.
     *
     * @param tenantId the tenant encoded in the handle
     * @param agentId the agent encoded in the handle
     * @param serviceId the service encoded in the handle
     * @param instanceId the instance encoded in the handle
     * @param routeKey the route key encoded in the handle
     * @param contractVersion the contract version encoded in the handle
     * @param capabilityVersion the capability version encoded in the handle
     * @param endpointUrl the resolved physical endpoint, filled by the backend
     */
    record ResolvedRouteRef(String tenantId, String agentId, String serviceId, String instanceId, String routeKey,
            String contractVersion, String capabilityVersion, String endpointUrl) {
        // 仅规范构造器，无额外成员。
    }

    /**
     * Backend-level D4 resolution outcome.
     *
     * @param endpointUrl the resolved physical endpoint
     * @param routeKey the server-side route key
     * @param contractVersion the instance contract version
     * @param capabilityVersion the instance capability version
     */
    record RouteResolution(String endpointUrl, String routeKey, String contractVersion, String capabilityVersion) {
        // 仅规范构造器，无额外成员。
    }
}
