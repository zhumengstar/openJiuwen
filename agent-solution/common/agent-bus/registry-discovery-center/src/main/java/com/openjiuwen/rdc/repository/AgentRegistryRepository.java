/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.repository;

import com.openjiuwen.rdc.model.AgentRegistryEntry;
import com.openjiuwen.rdc.model.FrameworkType;

import java.util.List;
import java.util.Optional;

/**
 * Persistence port for the agent registry MVP table. Implemented solely by
 * {@link JdbcAgentRegistryRepository} — the only subpackage allowed to import
 * {@code java.sql} / {@code javax.sql} / {@code org.springframework.jdbc}
 * (ADR-0160 decision 4). The {@code api} / {@code discovery} / {@code health}
 * subpackages call this port and never touch JDBC directly.
 *
 * <p>Authority: ADR-0160 decision 4 + HD3-001/003/004/005/006, revised by
 * REQ-2026-004, REQ-2026-006, then <b>FEAT-016</b>. The port returns
 * <em>raw row snapshots</em> ({@link RegistryRow}) rather than
 * {@code AgentCardDto} — the {@code AgentDiscoveryService} implementation in
 * {@code registry.runtime.discovery} is responsible for encoding the opaque
 * {@code routeHandle} via {@code RouteHandleCodec} and assembling the DTO so
 * the route handle format stays encapsulated in the discovery layer
 * (ADR-0160 decision 5).
 *
 * <p>FEAT-016 changes (baseline-breaking):
 * <ul>
 *   <li>Registry PK evolves to {@code (tenant_id, agent_id, service_id,
 *       instance_id)} — the same {@code agentId} + {@code serviceId} can host
 *       N concrete instances (host-port). The 3-field
 *       {@code delete(tenantId, agentId, serviceId)} now deletes <em>all</em>
 *       instances under the triple; a new 4-field
 *       {@link #delete(String, String, String, String)} deletes a single
 *       instance.</li>
 *   <li>{@link #updateStatus(StatusUpdate)}
 *       now takes {@code instanceId} — health-probe results are scoped per
 *       concrete instance.</li>
 *   <li>{@link #listByAgentId(String, String, String)} now takes a nullable
 *       {@code contractVersion} filter; discovery excludes DRAINING/OFFLINE and
 *       applies the 15s heartbeat visibility window.</li>
 *   <li>Added {@link #listByServiceId(String, String, String)} — query by
 *       logical service identifier.</li>
 *   <li>Added {@link #listByCapability(String, String, String)} — query by
 *       capability tag (exact-match array-contains).</li>
 *   <li>{@link #findEndpoint(String, String, String, String)} now takes
 *       {@code instanceId} — the codec decodes {@code instanceId} from the
 *       v2: 6-field handle and passes the 4-field PK.</li>
 *   <li>{@link RegistryRow} record adds {@code instanceId} (2nd field) and
 *       {@code capabilities} ({@code List<String>}, last field) — 13 fields
 *       total.</li>
 *   <li>{@link ProbeTarget} record adds {@code instanceId} — the health-probe
 *       scheduler needs it to call {@link #updateStatus} with the right
 *       instance scope.</li>
 *   <li>Upsert {@code ON CONFLICT} evolves to
 *       {@code (tenant_id, agent_id, service_id, instance_id)} —
 *       instance-level idempotent overwrite.</li>
 * </ul>
 *
 * <p>Tenant isolation: every method takes {@code tenantId} as the first
 * parameter and the implementation MUST scope every SQL statement by
 * {@code WHERE tenant_id = :tenantId} (Rule R-C.c application-layer hard
 * isolation). The {@link JdbcAgentRegistryRepository} additionally sets the
 * transaction-scoped {@code app.tenant_id} so the §RLS defence-in-depth
 * policy is bound for the duration of each call.
 *
 * <p>Pure Java — the port itself imports no JDBC / Spring type so callers in
 * {@code api} / {@code discovery} / {@code health} stay JDBC-free. The port
 * depends only on {@link AgentRegistryEntry} + {@link FrameworkType} from
 * {@code spi.registry} and on the nested record types declared below.
 *
 * @since 2026-07-10
 */
public interface AgentRegistryRepository {
    /**
     * Upsert (insert or replace) a registered agent entry. On conflict
     * {@code (tenant_id, agent_id, service_id, instance_id)} the existing row
     * is overwritten and the status reset to {@code ONLINE} with a fresh
     * {@code last_heartbeat} (the agent re-registers on restart). The
     * exception is {@code DRAINING}: an entry that the operator has marked
     * {@code DRAINING} (graceful drain in progress) is preserved across
     * re-registration, so an agent restart during drain does not pull the
     * entry back to {@code ONLINE} and re-route traffic to it (PR #389
     * review issue #7).
     *
     * <p>FEAT-016: {@code entry.instanceId} (server-derived from
     * {@code endpointUrl} via {@code InstanceIdCodec}) is the fourth PK
     * column. {@code ON CONFLICT} scopes to the concrete-instance level so N
     * instances of the same {@code agentId} + {@code serviceId} upsert
     * independently.
     *
     * @param entry           registry entry from the {@code POST /register} body
     *                        (push mode) or from pull-based bootstrap
     *                        ({@code PullRegistrationBootstrap}, pull mode).
     *                        {@code entry.serviceId} + {@code entry.instanceId}
     *                        MUST be populated by the caller via
     *                        {@code ServiceIdCodec.applyTo(entry)} +
     *                        {@code InstanceIdCodec.applyTo(entry)} before
     *                        invoking upsert.
     *
     * @param a2aAgentCardJson pre-serialized JSON of
     *                        {@link AgentRegistryEntry#getA2aAgentCard()};
     *                        {@code null} when the entry carries no A2A card.
     *                        Serialization is the caller's concern (HTTP
     *                        boundary in {@code registry.runtime.api} / pull
     *                        bootstrap) so this port stays Jackson-free
     *                        (ADR-0160 decision 3/5).
     */
    void upsert(AgentRegistryEntry entry, String a2aAgentCardJson);

    /**
     * Delete <em>all</em> registered instances for the given
     * {@code (tenantId, agentId)} pair. Semantic generalization in
     * REQ-2026-006: previously deleted a single row (PK was
     * {@code (tenant_id, agent_id)}); now deletes every instance row
     * matching the pair.
     *
     * @param tenantId tenant dimension of the registry PK
     * @param agentId  agent dimension of the registry PK
     * @return {@code true} if at least one row was deleted, {@code false}
     *         if no entry existed for {@code (tenantId, agentId)}
     */
    boolean delete(String tenantId, String agentId);

    /**
     * Delete <em>all</em> registered instances for the given triple
     * {@code (tenantId, agentId, serviceId)}. FEAT-016: with the 4-field PK,
     * this deletes every concrete instance under the triple (was
     * single-instance delete in REQ-2026-006).
     *
     * @param tenantId tenant dimension of the registry PK
     * @param agentId  agent dimension of the registry PK
     * @param serviceId logical service identifier
     * @return {@code true} if at least one row was deleted, {@code false}
     *         if no entry existed for the triple
     */
    boolean delete(String tenantId, String agentId, String serviceId);

    /**
     * Delete a single registered instance by 4-field PK
     * {@code (tenantId, agentId, serviceId, instanceId)}. FEAT-016 new —
     * rolling deploy of a single replica must not evict other replicas of
     * the same {@code serviceId}.
     *
     * @param tenantId   tenant dimension of the registry PK
     * @param agentId    agent dimension of the registry PK
     * @param serviceId  logical service identifier
     * @param instanceId concrete instance identifier (host-port)
     * @return {@code true} if a row was deleted, {@code false} if no entry
     *         existed for the 4-field PK
     */
    boolean delete(String tenantId, String agentId, String serviceId, String instanceId);

    /**
     * Scan {@code ONLINE} / {@code DEGRADED} entries whose
     * {@code last_heartbeat} is older than {@code staleBeforeMillis} for the
     * health-probe scheduler ({@code MvpHealthProbeScheduler}, HD3-004
     * lease/TTL). Returns at most {@code limit} rows ordered by oldest
     * heartbeat first.
     *
     * <p>Pull-based registration entries (inserted by
     * {@code PullRegistrationBootstrap}) are automatically picked up by this
     * scan — they live in the same {@code agent_registry_mvp} table and
     * follow the same heartbeat / status lifecycle as push-based entries.
     *
     * @param staleBeforeMillis epoch-millis cutoff; rows whose
     *                          {@code last_heartbeat} is older are returned
     *
     * @param limit             max number of rows to return
     * @return immutable list of {@link ProbeTarget}; empty list on no match
     */
    List<ProbeTarget> scanDueForProbe(long staleBeforeMillis, int limit);

    /**
     * Update the lifecycle status of a single instance identified by the
     * 4-field PK {@code (tenantId, agentId, serviceId, instanceId)} and
     * optionally refresh {@code last_heartbeat}. Used by the health-probe
     * scheduler (5xx → {@code DEGRADED}, success → {@code ONLINE}).
     *
     * <p>FEAT-016: {@code instanceId} parameter added — health-probe results
     * are scoped per concrete instance, not per {@code serviceId}. A failed
     * probe on one replica must not degrade other replicas of the same
     * {@code serviceId}.
     *
     * @param update the status-update request (PK + new status + heartbeat flag)
     * @return {@code true} if a row was updated
     */
    boolean updateStatus(StatusUpdate update);

    /**
     * Immutable status-update request for {@link #updateStatus(StatusUpdate)}.
     * Carries the 4-field registry PK plus the new lifecycle status and the
     * heartbeat-refresh flag.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @param newStatus newStatus
     * @param shouldRefreshHeartbeat shouldRefreshHeartbeat
     * @since 0.1.0
     */
    record StatusUpdate(
            String tenantId,
            String agentId,
            String serviceId,
            String instanceId,
            String newStatus,
            boolean shouldRefreshHeartbeat) {

    }

    /**
     * List all ONLINE/DEGRADED instances for the given
     * {@code (tenantId, agentId)} pair. DRAINING/OFFLINE are excluded by the
     * discovery SQL filter (Feat-Func-016 L2 §4.4). Added nullable
     * {@code contractVersion} filter.
     *
     * <p>Sort order: {@code weight DESC, last_heartbeat DESC} — matches the
     * discovery service's DTO ordering so the caller (Orchestrator) sees the
     * healthiest, highest-capacity instances first.
     *
     * <p>Anti-enumeration: empty list on no match (never {@code null}).
     *
     * @param tenantId        tenant dimension of the registry PK
     * @param agentId         agent dimension of the registry PK
     * @param contractVersion nullable contract version filter; {@code null}
     *                        = no filter; non-null = SQL
     *                        {@code AND contract_version = :contractVersion}
     *
     * @return immutable list of {@link RegistryRow}, one per matching
     *         instance; empty list if no ONLINE/DEGRADED entry
     *         matches (never {@code null})
     */
    List<RegistryRow> listByAgentId(String tenantId, String agentId, String contractVersion);

    /**
     * List all ONLINE/DEGRADED instances for the given
     * {@code (tenantId, serviceId)} pair. FEAT-016 new — query by logical
     * service identifier. DRAINING/OFFLINE excluded by discovery SQL.
     *
     * <p>Sort order: {@code weight DESC, last_heartbeat DESC} (shared with
     * {@link #listByAgentId}).
     *
     * <p>Anti-enumeration: empty list on no match (never {@code null}).
     *
     * @param tenantId        tenant dimension of the registry PK
     * @param serviceId       logical service identifier
     * @param contractVersion nullable contract version filter
     * @return immutable list of {@link RegistryRow}; empty list on no match
     */
    List<RegistryRow> listByServiceId(String tenantId, String serviceId, String contractVersion);

    /**
     * List all ONLINE/DEGRADED instances that declare the given
     * {@code capability} in their {@code capabilities} array column. FEAT-016
     * new — exact-match array-contains query. DRAINING/OFFLINE excluded.
     *
     * <p>Sort order: {@code weight DESC, last_heartbeat DESC} (shared with
     * {@link #listByAgentId}).
     *
     * <p>Anti-enumeration: empty list on no match (never {@code null}).
     *
     * @param tenantId        tenant dimension of the registry PK
     * @param capability      capability tag to match
     * @param contractVersion nullable contract version filter
     * @return immutable list of {@link RegistryRow}; empty list on no match
     */
    List<RegistryRow> listByCapability(String tenantId, String capability, String contractVersion);

    /**
     * Resolve the physical endpoint for a single instance identified by the
     * 4-field PK {@code (tenantId, agentId, serviceId, instanceId)}. Called
     * by {@code AgentDiscoveryService.resolveRouteHandle} after
     * {@code RouteHandleCodec.decode} has extracted the 4 fields from the
     * v2: 6-field handle. Returns {@code Optional#empty()} when no row
     * matches — the discovery service maps that to {@code entry_not_found}
     * (HTTP 404).
     *
     * <p>FEAT-016: {@code instanceId} parameter added — the codec now
     * decodes {@code instanceId} from the v2: 6-field handle and passes the
     * 4-field PK.
     *
     * <p>Note: tenant mismatch is detected earlier by {@code RouteHandleCodec}
     * / the discovery service (the encoded tenant is compared to the caller's
     * tenant before this lookup runs); this method always scopes by the
     * caller's {@code tenantId}.
     *
     * @param tenantId   tenant dimension of the registry PK
     * @param agentId    agent dimension of the registry PK
     * @param serviceId  logical service identifier
     * @param instanceId concrete instance identifier (host-port)
     * @return {@link EndpointEntry} when a row matches; {@code Optional#empty()}
     *         when no row matches
     */
    Optional<EndpointEntry> findEndpoint(String tenantId, String agentId,
                                         String serviceId, String instanceId);

    /**
     * Raw row snapshot mirroring {@code agent_registry_mvp} columns. The
     * discovery service assembles {@code AgentCardDto} from this snapshot +
     * the encoded route handle. FEAT-016 adds {@code instanceId} (2nd field,
     * server-derived host-port) and {@code capabilities} (last field,
     * {@code List<String>} from the VARCHAR(64)[] column).
     *
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @param agentId agentId
     * @param agentName agentName
     * @param frameworkType frameworkType
     * @param routeKey routeKey
     * @param contractVersion contractVersion
     * @param capabilityVersion capabilityVersion
     * @param weight weight
     * @param region region
     * @param maxConcurrency maxConcurrency
     * @param status status
     * @param capabilities capabilities
     * @since 0.1.0
     */
    record RegistryRow(
            String serviceId,
            String instanceId,
            String agentId,
            String agentName,
            FrameworkType frameworkType,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            int weight,
            String region,
            int maxConcurrency,
            String status,
            List<String> capabilities
    ) {
    }

    /**
     * Endpoint resolution result — the three fields the forwarding layer
     * needs to deliver. Mirrors {@code RouteResolution} but lives inside the
     * persistence port so the discovery service can map between them without
     * exposing JDBC types at the SPI boundary.
     *
     * @param endpointUrl endpointUrl
     * @param routeKey routeKey
     * @param contractVersion contractVersion
     * @since 0.1.0
     */
    record EndpointEntry(String endpointUrl, String routeKey, String contractVersion) {
    }

    /**
     * Probe target for the health-probe scheduler — only the fields the
     * scheduler needs to issue an HTTP {@code GET {endpoint_url}/health} and
     * then call {@link #updateStatus} with the right instance scope.
     * FEAT-016 adds {@code instanceId} so the scheduler can target a specific
     * concrete instance.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @param endpointUrl endpointUrl
     * @since 0.1.0
     */
    record ProbeTarget(
            String tenantId, String agentId, String serviceId,
            String instanceId, String endpointUrl) {

    }
    // ---- Feat-015 structured discovery + reconciliation -------------------

    /**
     * List registry rows matching the target selector for structured discovery.
     * Does not apply lifecycle, lease, version, tag, or health filters — the
     * discovery service applies those to compute {@code DiscoveryOutcome}.
     *
     * @param filter filter
     * @return result
     * @since 0.1.0
     */
    List<DiscoveryRow> queryByTargetSelector(DiscoveryFilter filter);

    record DiscoveryFilter(
            String tenantId,
            String agentId,
            String serviceId,
            String a2aSkillId,
            int limit
    ) {
    }

    record DiscoveryRow(
            String serviceId,
            String agentId,
            String deploymentServiceId,
            String agentName,
            FrameworkType frameworkType,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            String cardDigest,
            int weight,
            String region,
            int maxConcurrency,
            String lifecycleStatus,
            String effectiveHealth,
            String freshness,
            java.time.Instant lastValidatedAt,
            java.time.Instant leaseExpiresAt,
            String a2aAgentCardJson
    ) {

    }

    /**
     * reconcileUpsert.
     *
     * @param command command
     * @since 0.1.0
     */
    void reconcileUpsert(ReconcileUpsertCommand command);

    /**
     * List registry instance keys under a single (source, tenant, service)
     * scope. The sweep during snapshot reconciliation is bounded by the
     * scopes covered by the snapshot observations (issue #212): a partial
     * snapshot for one tenant or service must never drain instances of
     * another tenant or service that shares the same source.
     *
     * @param sourceId sourceId
     * @param tenantId tenantId
     * @param serviceId serviceId
     * @return result
     * @since 0.1.0
     */
    List<InstanceKey> listInstanceKeysByScope(String sourceId, String tenantId, String serviceId);

    /**
     * markDraining.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @since 0.1.0
     */
    void markDraining(String tenantId, String agentId, String serviceId);

    /**
     * markRemoved.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @since 0.1.0
     */
    void markRemoved(String tenantId, String agentId, String serviceId);

    /**
     * Mark the deployment source stale for one tenant (issue #214: source
     * freshness is per-tenant, so one tenant's stale source must not pollute
     * another tenant sharing the same sourceId).
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @since 0.1.0
     */
    void markSourceStale(String tenantId, String sourceId);

    /**
     * Mark the deployment source stale for every tenant currently tracking
     * it. Used when the source itself is unreachable (listInstances failed)
     * — the failure is source-wide, so all tenants of that source are
     * affected. Runs in maintenance scope (cross-tenant).
     *
     * @param sourceId sourceId
     * @since 0.1.0
     */
    void markSourceStaleForAllTenants(String sourceId);

    /**
     * markSourceFresh.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @since 0.1.0
     */
    void markSourceFresh(String tenantId, String sourceId);

    /**
     * listDrainingPastGrace.
     *
     * @param cutoff cutoff
     * @return result
     * @since 0.1.0
     */
    List<InstanceKey> listDrainingPastGrace(java.time.Instant cutoff);

    /**
     * Physically delete registry rows that have been in the REMOVED lifecycle
     * state for longer than {@code cutoff} (issue #217 — REMOVED history
     * would otherwise accumulate forever). Runs in maintenance scope
     * (cross-tenant). Returns the number of deleted rows.
     *
     * @param cutoff cutoff
     * @return result
     * @since 0.1.0
     */
    int deleteRemovedOlderThan(java.time.Instant cutoff);

    /**
     * listExpiredLeases.
     *
     * @param now now
     * @return result
     * @since 0.1.0
     */
    List<InstanceKey> listExpiredLeases(java.time.Instant now);

    /**
     * Source revision watermark pair (generation, revision) for one
     * (tenant, source). Compared as an ordered pair so a provider restart —
     * new generation, revision restarted at a small value — is never judged
     * stale against the previous process lifetime's watermark (issue #213).
     *
     * @param generation generation
     * @param revision revision
     * @since 0.1.0
     */
    record SourceWatermark(long generation, long revision) {
        /**
         * Strictly-after comparison with the legacy fallback: generation 0 is
         * the sentinel "provider does not model generations" — when either
         * side is generation 0, the pair degrades to revision-only comparison
         * so legacy providers interoperate with generation-aware ones on the
         * same sourceId (issue #213).
         *
         * @param other other
         * @return result
         * @since 0.1.0
         */
        public boolean isAfter(SourceWatermark other) {
            if (generation > 0 && other.generation > 0) {
                return generation > other.generation
                        || (generation == other.generation && revision > other.revision);
            }
            return revision > other.revision;
        }

        /**
         * Watermark-equality comparison (same legacy fallback as
         * {@link #isAfter(SourceWatermark)}).
         *
         * @param other other
         * @return result
         * @since 0.1.0
         */
        public boolean equalsWatermark(SourceWatermark other) {
            if (generation > 0 && other.generation > 0) {
                return generation == other.generation && revision == other.revision;
            }
            return revision == other.revision;
        }
    }

    /**
     * getLastProcessedWatermark.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @return result
     * @since 0.1.0
     */
    SourceWatermark getLastProcessedWatermark(String tenantId, String sourceId);

    /**
     * updateLastProcessedRevision.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @param generation generation
     * @param revision revision
     * @since 0.1.0
     */
    void updateLastProcessedRevision(String tenantId, String sourceId, long generation, long revision);

    /**
     * updateLastProcessedRevision.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @param generation generation
     * @param revision revision
     * @param snapshotFingerprint snapshotFingerprint
     * @since 0.1.0
     */
    void updateLastProcessedRevision(String tenantId, String sourceId,
                                     long generation, long revision, String snapshotFingerprint);

    /**
     * getSnapshotFingerprint.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @return result
     * @since 0.1.0
     */
    java.util.Optional<String> getSnapshotFingerprint(String tenantId, String sourceId);

    /**
     * findCardDigest.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @return result
     * @since 0.1.0
     */
    java.util.Optional<String> findCardDigest(String tenantId, String agentId, String serviceId);

    /**
     * reconcilePending.
     *
     * @param command command
     * @since 0.1.0
     */
    void reconcilePending(ReconcilePendingCommand command);

    /**
     * markRefreshDegraded.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @since 0.1.0
     */
    void markRefreshDegraded(String tenantId, String agentId, String serviceId);

    /**
     * Resolve endpoint with lifecycle + lease facts for trusted routing (4-field PK).
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @return result
     * @since 0.1.0
     */
    java.util.Optional<ResolveRow> findForResolve(
            String tenantId, String agentId, String serviceId, String instanceId);

    record ResolveRow(
            String endpointUrl,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            String lifecycleStatus,
            java.time.Instant leaseExpiresAt
    ) {
    }

    record ReconcilePendingCommand(
            String tenantId,
            String agentId,
            String serviceId,
            String instanceId,
            String deploymentServiceId,
            String sourceId,
            long sourceRevision,
            String endpointUrl,
            FrameworkType frameworkType,
            String region
    ) {
    }

    record InstanceKey(String tenantId, String agentId, String serviceId, String instanceId) {
    }

    record ReconcileUpsertCommand(
            String tenantId,
            String agentId,
            String serviceId,
            String instanceId,
            String deploymentServiceId,
            String sourceId,
            long sourceRevision,
            String agentName,
            FrameworkType frameworkType,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            String endpointUrl,
            int maxConcurrency,
            int weight,
            String region,
            String a2aAgentCardJson,
            String cardDigest,
            String routeTargetJson,
            String lifecycleStatus,
            String effectiveHealth,
            String freshness,
            String status
    ) {
    }

    // ---- Feat-015 logical AgentCardRegistration catalog --------------------

    record LogicalRegistrationRow(
            java.util.UUID registrationId,
            String tenantId,
            String agentId,
            String serviceId,
            String cardDigest,
            String contractVersion,
            String capabilityVersion,
            String registrationStatus,
            String freshness,
            java.time.Instant lastValidatedAt,
            long revision,
            String a2aAgentCardJson
    ) {
    }

    record UpsertSourceRefCommand(
            String tenantId,
            String deploymentServiceId,
            String instanceId,
            String sourceId,
            long sourceRevision,
            String internalBaseUrl,
            String deploymentVersion,
            String readiness,
            java.util.UUID registrationId
    ) {
    }

    record UpsertLogicalRegistrationCommand(
            String tenantId,
            String agentId,
            String deploymentServiceId,
            String cardDigest,
            String contractVersion,
            String capabilityVersion,
            String registrationStatus,
            String freshness,
            String a2aAgentCardJson
    ) {
    }

    record RelinkLogicalSourceRefCommand(
            String tenantId,
            String deploymentServiceId,
            String instanceId,
            String cardDigest,
            String sourceId,
            long sourceRevision,
            String internalBaseUrl
    ) {
    }

    /**
     * upsertLogicalRegistration.
     *
     * @param command command
     * @return result
     * @since 0.1.0
     */
    default java.util.UUID upsertLogicalRegistration(UpsertLogicalRegistrationCommand command) {
        return java.util.UUID.randomUUID();
    }

    /**
     * upsertSourceRef.
     *
     * @param command command
     * @since 0.1.0
     */
    default void upsertSourceRef(UpsertSourceRefCommand command) {
    }

    /**
     * removeSourceRef.
     *
     * @param tenantId tenantId
     * @param deploymentServiceId deploymentServiceId
     * @param instanceId instanceId
     * @since 0.1.0
     */
    default void removeSourceRef(String tenantId, String deploymentServiceId, String instanceId) {
    }

    /**
     * recomputeRegistrationStatus.
     *
     * @param registrationId registrationId
     * @since 0.1.0
     */
    default void recomputeRegistrationStatus(java.util.UUID registrationId) {
    }

    /**
     * markLogicalRegistrationsStaleSource.
     *
     * @param tenantId tenantId
     * @param sourceId sourceId
     * @since 0.1.0
     */
    default void markLogicalRegistrationsStaleSource(String tenantId, String sourceId) {
    }

    /**
     * markLogicalRegistrationStaleCard.
     *
     * @param tenantId tenantId
     * @param deploymentServiceId deploymentServiceId
     * @param capabilityVersion capabilityVersion
     * @param cardDigest cardDigest
     * @since 0.1.0
     */
    default void markLogicalRegistrationStaleCard(
            String tenantId, String deploymentServiceId, String capabilityVersion, String cardDigest) {
    }

    /**
     * Clears {@code STALE_CARD} on logical registration after a successful re-validation
     * when Card digest is unchanged (Feat-015 §5.1.3 last-valid snapshot recovery).
     *
     * @param tenantId tenantId
     * @param deploymentServiceId deploymentServiceId
     * @param cardDigest cardDigest
     * @since 0.1.0
     */
    default void clearLogicalRegistrationStaleCard(
            String tenantId, String deploymentServiceId, String cardDigest) {
    }

    /**
     * Re-link an instance source_ref to the logical registration for {@code cardDigest}
     * after a successful same-digest re-validation. Returns {@code false} when no
     * matching registration exists (caller should fall through to full upsert).
     *
     * @param command command
     * @return result
     * @since 0.1.0
     */
    default boolean relinkLogicalSourceRef(RelinkLogicalSourceRefCommand command) {
        return false;
    }

    /**
     * queryLogicalByTargetSelector.
     *
     * @param filter filter
     * @return result
     * @since 0.1.0
     */
    default List<LogicalRegistrationRow> queryLogicalByTargetSelector(DiscoveryFilter filter) {
        return List.of();
    }

    // ------------------------------------------------------------------
    // Unified registry API v2 (FEAT-048 L2 §3.3/§5.2). Instance rows are
    // located by (tenant, agent, instance) — the A2/A3 paths carry no
    // serviceId — and the agent-level card snapshot lives in its own table
    // (registry_v2_card_snapshot, V15), refreshed on A1, never touched by A3.
    // ------------------------------------------------------------------

    /**
     * Locates one instance row by the 3-field v2 locator, returning the
     * serviceId the instance lives under (needed by A3 to assemble the
     * 4-field PK) plus its endpoint URL and lifecycle status.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param instanceId instanceId
     * @return the instance identity row, empty when unknown
     * @since 0.1.0
     */
    default java.util.Optional<InstanceIdentityRow> findInstance(
            String tenantId, String agentId, String instanceId) {
        return java.util.Optional.empty();
    }

    /**
     * Refreshes {@code last_heartbeat} for one instance located by the
     * 3-field v2 locator (A2 heartbeat). Returns {@code false} when the
     * instance is unknown — the caller maps that to INSTANCE_NOT_FOUND (the
     * re-registration signal).
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param instanceId instanceId
     * @return {@code true} when a live row was refreshed
     * @since 0.1.0
     */
    default boolean refreshHeartbeatByInstance(String tenantId, String agentId, String instanceId) {
        return false;
    }

    /**
     * Resolves routing facts for D4 with the drain-grace facts the unified
     * face needs: lifecycle status and (when DRAINING) the drain start time,
     * so the backend can keep serving during the grace window and refuse
     * afterwards.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @return the resolve row, empty when unknown
     * @since 0.1.0
     */
    default java.util.Optional<V2ResolveRow> findForV2Resolve(
            String tenantId, String agentId, String serviceId, String instanceId) {
        return java.util.Optional.empty();
    }

    /**
     * Upserts the agent-level v2 card snapshot (A1 writes it together with
     * the instance upsert; agentId-level stable state).
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @param agentName the card {@code name} field
     * @param cardJson the raw agent-card JSON, stored byte-exact
     * @since 0.1.0
     */
    default void upsertCardSnapshot(String tenantId, String agentId, String agentName, String cardJson) {
    }

    /**
     * Reads the agent-level v2 card snapshot.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @return the snapshot row, empty when the agent never registered via v2
     * @since 0.1.0
     */
    default java.util.Optional<CardSnapshotRow> findCardSnapshot(String tenantId, String agentId) {
        return java.util.Optional.empty();
    }

    /**
     * Keyset-paginates the tenant's v2 card snapshots by agentId (D3).
     *
     * @param tenantId tenantId
     * @param lastAgentId exclusive keyset bound (empty/blank = first page)
     * @param limit page size, already clamped by the caller
     * @return the page rows ordered by agent_id ascending
     * @since 0.1.0
     */
    default List<CardSnapshotRow> listCardSnapshots(String tenantId, String lastAgentId, int limit) {
        return List.of();
    }

    /**
     * Falls back to the newest instance-row card for agents that registered
     * through the legacy v1 face (no v2 snapshot exists). Feeds the unified
     * read face so a v2 consumer can still discover a v1-registered agent.
     *
     * @param tenantId tenantId
     * @param agentId agentId
     * @return the snapshot row, empty when no instance row carries a card
     * @since 0.1.0
     */
    default java.util.Optional<CardSnapshotRow> findInstanceCardFallback(String tenantId, String agentId) {
        return java.util.Optional.empty();
    }

    record InstanceIdentityRow(String serviceId, String endpointUrl, String lifecycleStatus) {
    }

    record V2ResolveRow(
            String endpointUrl,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            String lifecycleStatus,
            java.time.Instant drainingSince
    ) {
    }

    record CardSnapshotRow(String agentId, String agentName, String cardJson) {
    }
}
