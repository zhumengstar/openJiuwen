/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.reconcile;

import com.openjiuwen.rdc.card.AgentCardFetcher;
import com.openjiuwen.rdc.card.CardDigest;
import com.openjiuwen.rdc.card.RouteTargetDeriver;
import com.openjiuwen.rdc.config.RegistryObservabilityConfig;
import com.openjiuwen.rdc.deployment.DeploymentDiscoveryProperties;
import com.openjiuwen.rdc.model.AgentIdCodec;
import com.openjiuwen.rdc.model.deployment.DeploymentDiscoveryProvider;
import com.openjiuwen.rdc.model.deployment.DeploymentInstanceEvent;
import com.openjiuwen.rdc.model.deployment.DeploymentInstanceEventType;
import com.openjiuwen.rdc.model.deployment.DeploymentInstanceObservation;
import com.openjiuwen.rdc.model.deployment.DeploymentSourceException;
import com.openjiuwen.rdc.model.deployment.ListDeploymentInstancesResult;
import com.openjiuwen.rdc.model.deployment.Readiness;
import com.openjiuwen.rdc.model.deployment.SourceRevisionConflictException;
import com.openjiuwen.rdc.model.deployment.SourceRevisionGapException;
import com.openjiuwen.rdc.model.FrameworkType;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.InstanceKey;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.ReconcilePendingCommand;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.ReconcileUpsertCommand;
import com.openjiuwen.rdc.repository.AgentRegistryRepository.SourceWatermark;
import com.openjiuwen.rdc.repository.AgentRegistryRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Reconciles {@link DeploymentDiscoveryProvider} snapshots with the registry
 * index (Feat-015 0711 §5.1.3–5.1.5).
 *
 * @since 0.1.0 (2026)
 */
public final class ReconciliationService {
    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationService.class);

    private final AgentRegistryRepository repository;
    private final AgentCardFetcher cardFetcher;
    private final DeploymentDiscoveryProperties properties;
    private final List<StaticInstanceRuntimeBinding> bindings;
    private final RegistryObservabilityConfig observability;

    public ReconciliationService(AgentRegistryRepository repository,
                                 AgentCardFetcher cardFetcher,
                                 DeploymentDiscoveryProperties properties,
                                 List<StaticInstanceRuntimeBinding> bindings) {
        this(repository, cardFetcher, properties, bindings, null);
    }
    public ReconciliationService(AgentRegistryRepository repository,
                                 AgentCardFetcher cardFetcher,
                                 DeploymentDiscoveryProperties properties,
                                 List<StaticInstanceRuntimeBinding> bindings,
                                 RegistryObservabilityConfig observability) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.cardFetcher = Objects.requireNonNull(cardFetcher, "cardFetcher");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
        this.observability = observability;
    }

    /**
     * reconcile.
     *
     * @param provider provider
     * @return result
     * @since 0.1.0
     */
    public ReconciliationResult reconcile(DeploymentDiscoveryProvider provider) {
        String sourceId = provider.sourceId();
        try {
            return reconcileSnapshot(provider.listInstances());
        } catch (SourceRevisionConflictException ex) {
            return handleRevisionConflict(ex);
        } catch (SourceRevisionGapException ex) {
            LOG.warn("source revision gap for {}: {}", sourceId, ex.getMessage());
            // Source-wide failure: every tenant tracking this source is affected.
            markSourceStaleForAllTenants(sourceId);
            return ReconciliationResult.failure(
                    sourceId, "SOURCE_REVISION_GAP", ex.getMessage(), null);
        } catch (DeploymentSourceException | DataAccessException | IllegalArgumentException
                | IllegalStateException | NullPointerException | UncheckedIOException ex) {
            LOG.warn("reconciliation source {} unavailable: {}", sourceId, ex.getMessage());
            markSourceStaleForAllTenants(sourceId);
            return ReconciliationResult.failure(
                    sourceId, "DEPLOYMENT_SOURCE_UNAVAILABLE", ex.getMessage(), null);
        }
    }

    private ReconciliationResult reconcileSnapshot(ListDeploymentInstancesResult snapshot) {
        String sourceId = snapshot.sourceId();
        long generation = snapshot.sourceGeneration();
        long revision = snapshot.sourceRevision();
        Set<String> tenants = snapshotTenants(snapshot);
        if (tenants.isEmpty()) {
            // A snapshot without observations declares no membership scope:
            // treating "absent from this snapshot" as "instance gone" is
            // exactly the mis-deletion issue #212 forbids for partial
            // snapshots. Nothing is mutated.
            LOG.info("skip snapshot without covered tenant scope source={} generation={} revision={}",
                    sourceId, generation, revision);
            return finishWithoutMutation(sourceId, generation, revision);
        }

        SourceWatermark snapshotWatermark = new SourceWatermark(generation, revision);
        Map<String, SourceWatermark> watermarks = collectWatermarks(sourceId, tenants, snapshotWatermark);
        if (isStaleSnapshot(sourceId, generation, revision, watermarks, snapshotWatermark)) {
            return finishWithoutMutation(sourceId, generation, revision);
        }
        if (isEqualWatermarkReplay(sourceId, snapshot, revision, watermarks, snapshotWatermark)) {
            return finishWithoutMutation(sourceId, generation, revision);
        }

        ReconciliationCounters counters = applySnapshot(snapshot);
        for (String tenantId : tenants) {
            SourceWatermark prior = watermarks.get(tenantId);
            // Preserve an existing real generation: a legacy (generation-0)
            // snapshot applied via the revision-only fallback must not erase
            // the generation marker of a generation-aware provider.
            long storedGeneration = Math.max(prior.generation(), generation);
            repository.updateLastProcessedRevision(tenantId, sourceId, storedGeneration, revision,
                    SnapshotFingerprint.compute(snapshot, tenantId));
            repository.markSourceFresh(tenantId, sourceId);
        }
        runPostReconcileMaintenance(sourceId);
        return ReconciliationResult.success(sourceId, revision,
                counters.created(), counters.updated(), counters.draining());
    }

    private Map<String, SourceWatermark> collectWatermarks(String sourceId, Set<String> tenants,
            SourceWatermark snapshotWatermark) {
        // Per-tenant watermark guard (issues #213/#214). The watermark is an
        // ordered (generation, revision) pair: a provider restart starts a new
        // generation whose low revisions are NOT stale against the previous
        // process lifetime's watermark. Generation 0 is the legacy sentinel
        // ("provider does not model generations") — comparisons involving a
        // generation-0 side fall back to revision-only, so legacy providers
        // interoperate with generation-aware ones on the same sourceId.
        // A snapshot is stale when any covered tenant's watermark is strictly
        // ahead of it.
        Map<String, SourceWatermark> watermarks = new java.util.HashMap<>();
        for (String tenantId : tenants) {
            watermarks.put(tenantId, repository.getLastProcessedWatermark(tenantId, sourceId));
        }
        return watermarks;
    }

    private boolean isStaleSnapshot(String sourceId, long generation, long revision,
            Map<String, SourceWatermark> watermarks, SourceWatermark snapshotWatermark) {
        for (SourceWatermark watermark : watermarks.values()) {
            if (watermark.isAfter(snapshotWatermark)) {
                LOG.info("skip stale snapshot source={} generation={} revision={}",
                        sourceId, generation, revision);
                return true;
            }
        }
        return false;
    }

    private boolean isEqualWatermarkReplay(String sourceId, ListDeploymentInstancesResult snapshot,
            long revision, Map<String, SourceWatermark> watermarks, SourceWatermark snapshotWatermark) {
        boolean equalWatermark = true;
        for (SourceWatermark watermark : watermarks.values()) {
            if (!watermark.equalsWatermark(snapshotWatermark)) {
                equalWatermark = false;
                break;
            }
        }
        if (!equalWatermark) {
            return false;
        }
        // Same (generation, revision) already processed for every covered
        // tenant. A conflicting fingerprint at the same revision is
        // ambiguous; otherwise the snapshot is a benign replay and must
        // not mutate membership (issue #212).
        for (Map.Entry<String, SourceWatermark> entry : watermarks.entrySet()) {
            if (entry.getValue().revision() <= 0) {
                continue;
            }
            String tenantId = entry.getKey();
            java.util.Optional<String> priorFingerprint =
                    repository.getSnapshotFingerprint(tenantId, sourceId);
            if (priorFingerprint.isPresent()
                    && !priorFingerprint.get().equals(SnapshotFingerprint.compute(snapshot, tenantId))) {
                throw new SourceRevisionConflictException(tenantId, sourceId, revision,
                        "conflicting snapshot at revision " + revision);
            }
        }
        return true;
    }

    private static Set<String> snapshotTenants(ListDeploymentInstancesResult snapshot) {
        Set<String> tenants = new HashSet<>();
        for (DeploymentInstanceObservation obs : snapshot.observations()) {
            tenants.add(obs.tenantId());
        }
        return tenants;
    }

    private ReconciliationResult finishWithoutMutation(String sourceId, long generation, long revision) {
        // A snapshot rejected by the revision guard (stale, benign replay, or
        // no covered scope) is not authoritative: it must never mark instances
        // missing (issue #212). Only time-driven maintenance (drain grace /
        // lease expiry) still runs — it is not driven by the snapshot.
        runPostReconcileMaintenance(sourceId);
        return ReconciliationResult.success(sourceId, revision, 0, 0, 0);
    }

    private ReconciliationResult handleRevisionConflict(SourceRevisionConflictException ex) {
        String sourceId = ex.sourceId();
        LOG.warn("source revision conflict for {} at revision {}: {}",
                sourceId, ex.sourceRevision(), ex.getMessage());
        if (observability != null) {
            observability.observeReconciliationConflict(sourceId, ex.sourceRevision());
        }
        // Per-tenant conflict → only the conflicting tenant's source state is
        // marked stale (issue #214: tenants sharing a sourceId stay isolated).
        repository.markSourceStale(ex.tenantId(), sourceId);
        return ReconciliationResult.failure(
                sourceId, "SOURCE_REVISION_GAP", ex.getMessage(), null);
    }

    /**
     * reconcileEvent.
     *
     * @param event event
     * @since 0.1.0
     */
    public void reconcileEvent(DeploymentInstanceEvent event) {
        try {
            DeploymentInstanceObservation obs = event.observation();
            SourceWatermark eventWatermark =
                    new SourceWatermark(obs.sourceGeneration(), obs.sourceRevision());
            if (repository.getLastProcessedWatermark(obs.tenantId(), obs.sourceId())
                    .isAfter(eventWatermark)) {
                return;
            }
            if (event.type() == DeploymentInstanceEventType.DELETED
                    || event.type() == DeploymentInstanceEventType.TERMINATING) {
                String agentId = AgentIdCodec.derive(obs.tenantId(), obs.serviceId());
                repository.markDraining(obs.tenantId(), agentId, obs.instanceId());
                emitDraining(obs.sourceId(), obs.tenantId(), agentId);
                // Deletions advance the watermark so replayed stale deletes
                // are skipped by the guard above.
                repository.updateLastProcessedRevision(
                        obs.tenantId(), obs.sourceId(), obs.sourceGeneration(), obs.sourceRevision());
                return;
            }
            // ADDED / MODIFIED events apply observations but deliberately do
            // NOT advance the watermark: listInstances() fires watch events
            // synchronously, and a watermark bump to the snapshot's own
            // (generation, revision) would make the follow-up snapshot look
            // like a benign replay, suppressing the scoped missing-instance
            // sweep (issue #212). The watermark advances with snapshots (and
            // deletions), which is the authoritative sequence.
            reconcileObservation(obs);
        } catch (DeploymentSourceException | DataAccessException | IllegalArgumentException
                | IllegalStateException | NullPointerException | UncheckedIOException ex) {
            LOG.warn("reconcileEvent failed for source {}: {}",
                    event != null && event.observation() != null ? event.observation().sourceId() : "?",
                    ex.getMessage(), ex);
        }
    }

    private ReconciliationCounters applySnapshot(ListDeploymentInstancesResult snapshot) {
        String sourceId = snapshot.sourceId();
        Map<ScopeKey, Set<String>> seenByScope = seenInstanceIdsByScope(snapshot);
        ReconciliationCounters counters = new ReconciliationCounters();
        for (DeploymentInstanceObservation obs : snapshot.observations()) {
            ReconcileAction action = reconcileObservation(obs);
            switch (action) {
            case CREATED -> counters.created++;
            case UPDATED -> counters.updated++;
            case DRAINING -> counters.draining++;
            case FAILED, UNCHANGED -> LOG.trace(
                    "reconcile action {} not counted in apply counters", action);
            }
        }
        counters.draining += reconcileMissing(snapshot, seenByScope);
        return counters;
    }

    /**
     * Membership scope of a snapshot: the set of (tenant, service) pairs its
     * observations cover, with the observed instanceIds per scope. The
     * missing-instance sweep is bounded by exactly these scopes (issue #212):
     * a tenant or service NOT covered by the snapshot is untouched, because a
     * partial snapshot must never be treated as the authoritative full set.
     */
    private record ScopeKey(String tenantId, String serviceId) {
    }

    private static Map<ScopeKey, Set<String>> seenInstanceIdsByScope(
            ListDeploymentInstancesResult snapshot) {
        Map<ScopeKey, Set<String>> byScope = new java.util.HashMap<>();
        for (DeploymentInstanceObservation obs : snapshot.observations()) {
            byScope.computeIfAbsent(new ScopeKey(obs.tenantId(), obs.serviceId()),
                    ignored -> new HashSet<>()).add(obs.instanceId());
        }
        return byScope;
    }

    private int reconcileMissing(ListDeploymentInstancesResult snapshot,
                                 Map<ScopeKey, Set<String>> seenByScope) {
        int marked = 0;
        for (Map.Entry<ScopeKey, Set<String>> entry : seenByScope.entrySet()) {
            ScopeKey scope = entry.getKey();
            for (InstanceKey key : repository.listInstanceKeysByScope(
                    snapshot.sourceId(), scope.tenantId(), scope.serviceId())) {
                if (!entry.getValue().contains(key.instanceId())) {
                    repository.markDraining(key.tenantId(), key.agentId(), key.instanceId());
                    emitDraining(snapshot.sourceId(), key.tenantId(), key.agentId());
                    marked++;
                }
            }
        }
        return marked;
    }

    private ReconcileAction reconcileObservation(DeploymentInstanceObservation obs) {
        StaticInstanceRuntimeBinding binding = bindingFor(obs);
        String agentId = AgentIdCodec.derive(obs.tenantId(), obs.serviceId());
        String instancePk = obs.instanceId();

        if (obs.readiness() == Readiness.TERMINATING) {
            return handleTerminatingObservation(obs, agentId, instancePk);
        }

        AgentCardFetcher.FetchResult fetched = cardFetcher.fetchValidated(
                URI.create(obs.internalBaseUrl()),
                binding.cardPath(),
                binding.headers());
        if (!fetched.success()) {
            return handleCardFetchFailure(obs, binding, agentId, instancePk, fetched);
        }

        String cardJson = fetched.cardJson();
        String digest = CardDigest.sha256(cardJson);
        Optional<String> priorDigest = repository.findCardDigest(obs.tenantId(), agentId, instancePk);
        Optional<ReconcileAction> unchanged = reconcileSameDigestObservation(
                obs, agentId, instancePk, digest, priorDigest);
        if (unchanged.isPresent()) {
            return unchanged.get();
        }

        return upsertReconciledObservation(new UpsertReconcileArgs(
                obs, binding, agentId, instancePk, fetched, cardJson, digest, priorDigest));
    }

    private ReconcileAction handleTerminatingObservation(
            DeploymentInstanceObservation obs, String agentId, String instancePk) {
            repository.markDraining(obs.tenantId(), agentId, instancePk);
            emitDraining(obs.sourceId(), obs.tenantId(), agentId);
            return ReconcileAction.DRAINING;
        }

    private ReconcileAction handleCardFetchFailure(
            DeploymentInstanceObservation obs,
            StaticInstanceRuntimeBinding binding,
            String agentId,
            String instancePk,
            AgentCardFetcher.FetchResult fetched) {
        LOG.warn("card fetch failed tenant={} instance={}: {}",
                obs.tenantId(), obs.instanceId(), fetched.message());
        if (observability != null) {
            observability.observeCardRefreshFailed(
                    obs.sourceId(), obs.tenantId(), obs.instanceId(), fetched.failureCode());
        }
        Optional<String> existing = repository.findCardDigest(obs.tenantId(), agentId, instancePk);
        if (existing.isEmpty()) {
            repository.reconcilePending(new ReconcilePendingCommand(
                    obs.tenantId(), agentId, instancePk, obs.instanceId(),
                    obs.serviceId(), obs.sourceId(), obs.sourceRevision(),
                    obs.internalBaseUrl(), binding.frameworkType(), binding.region()));
            return ReconcileAction.FAILED;
        }
        repository.markRefreshDegraded(obs.tenantId(), agentId, instancePk);
        if (observability != null) {
            observability.observeUnhealthy(obs.tenantId(), agentId, "DEGRADED");
        }
        return ReconcileAction.FAILED;
    }

    private Optional<ReconcileAction> reconcileSameDigestObservation(
            DeploymentInstanceObservation obs,
            String agentId,
            String instancePk,
            String digest,
            Optional<String> priorDigest) {
        if (priorDigest.isEmpty() || !priorDigest.get().equals(digest)) {
            return Optional.empty();
        }
        // Successful re-validation clears prior card-refresh degradation (Feat-015 §5.1.3).
        repository.updateStatus(new AgentRegistryRepository.StatusUpdate(
                obs.tenantId(), agentId, instancePk, obs.instanceId(), "ONLINE", true));
        repository.clearLogicalRegistrationStaleCard(obs.tenantId(), obs.serviceId(), digest);
        // Same-digest path used to skip logical sync entirely; restore missing
        // source_ref so multi-instance catalogs cannot stay half-linked.
        boolean linked = repository.relinkLogicalSourceRef(new AgentRegistryRepository.RelinkLogicalSourceRefCommand(
                obs.tenantId(),
                obs.serviceId(),
                obs.instanceId(),
                digest,
                obs.sourceId(),
                obs.sourceRevision(),
                obs.internalBaseUrl()));
        if (linked) {
            return Optional.of(ReconcileAction.UNCHANGED);
        }
        return Optional.empty();
    }

    private ReconcileAction upsertReconciledObservation(UpsertReconcileArgs args) {
        DeploymentInstanceObservation obs = args.obs();
        StaticInstanceRuntimeBinding binding = args.binding();
        AgentCardFetcher.FetchResult fetched = args.fetched();
        String cardJson = args.cardJson();
        RouteTargetDeriver.DerivedRoute route = RouteTargetDeriver.derive(
                obs.internalBaseUrl(), cardJson, binding.routeKey());
        String agentName = RouteTargetDeriver.agentNameFromCard(cardJson);
        String contractVersion = fetched.contractVersion() != null && !fetched.contractVersion().isBlank()
                ? fetched.contractVersion()
                : (route.contractVersion() != null ? route.contractVersion() : binding.contractVersion());

        boolean created = args.priorDigest().isEmpty();
        repository.reconcileUpsert(new ReconcileUpsertCommand(
                obs.tenantId(),
                args.agentId(),
                args.instancePk(),
                obs.instanceId(),
                obs.serviceId(),
                obs.sourceId(),
                obs.sourceRevision(),
                agentName,
                binding.frameworkType(),
                binding.routeKey(),
                contractVersion,
                fetched.capabilityVersion() != null ? fetched.capabilityVersion() : binding.capabilityVersion(),
                obs.internalBaseUrl(),
                binding.maxConcurrency(),
                binding.weight(),
                binding.region(),
                cardJson,
                args.digest(),
                route.routeTargetJson(),
                "ACTIVE",
                "HEALTHY",
                "FRESH",
                "ONLINE"));
        return created ? ReconcileAction.CREATED : ReconcileAction.UPDATED;
    }

    private record UpsertReconcileArgs(
            DeploymentInstanceObservation obs,
            StaticInstanceRuntimeBinding binding,
            String agentId,
            String instancePk,
            AgentCardFetcher.FetchResult fetched,
            String cardJson,
            String digest,
            Optional<String> priorDigest) {
    }

    private void runPostReconcileMaintenance(String sourceId) {
        expireDrainingEntries(sourceId);
        expireLeaseEntries();
    }

    private void expireDrainingEntries(String sourceId) {
        Instant cutoff = Instant.now().minus(properties.getDrainingGracePeriod());
        for (InstanceKey key : repository.listDrainingPastGrace(cutoff)) {
            repository.markRemoved(key.tenantId(), key.agentId(), key.serviceId());
        }
    }

    private void expireLeaseEntries() {
            Instant now = Instant.now();
            for (InstanceKey key : repository.listExpiredLeases(now)) {
            repository.markRemoved(key.tenantId(), key.agentId(), key.serviceId());
            if (observability != null) {
            observability.observeLeaseExpired(key.tenantId(), key.agentId());
            }
        }
    }

    private void markSourceStaleForAllTenants(String sourceId) {
        repository.markSourceStaleForAllTenants(sourceId);
        if (observability != null) {
            observability.observeSourceStale(sourceId);
        }
    }

    private void emitDraining(String sourceId, String tenantId, String agentId) {
            if (observability != null) {
                observability.observeInstanceDraining(sourceId, tenantId, agentId);
            }
    }

    /**
     * Prefer an explicit {@code instances[]} binding; otherwise apply
     * {@link DeploymentDiscoveryProperties#getBindingDefaults()} so dynamic
     * providers can reconcile without a yml entry per pod.
     *
     * @param obs obs
     * @return result
     * @since 0.1.0
     */
    private StaticInstanceRuntimeBinding bindingFor(DeploymentInstanceObservation obs) {
        return bindings.stream()
                .filter(b -> b.tenantId().equals(obs.tenantId())
                        && b.serviceId().equals(obs.serviceId())
                        && b.instanceId().equals(obs.instanceId()))
                .findFirst()
                .orElseGet(() -> defaultBinding(obs));
    }

    private StaticInstanceRuntimeBinding defaultBinding(DeploymentInstanceObservation obs) {
        DeploymentDiscoveryProperties.BindingDefaults defaults = properties.getBindingDefaults();
        if (defaults == null) {
            defaults = new DeploymentDiscoveryProperties.BindingDefaults();
        }
        FrameworkType frameworkType = defaults.getFrameworkType() != null
                ? defaults.getFrameworkType()
                : FrameworkType.JIUWEN;
        String routeKey = blankToDefault(defaults.getRouteKey(), "/v1/query");
        String contractVersion = blankToDefault(defaults.getContractVersion(), "1.0.0");
        String capabilityVersion = blankToDefault(defaults.getCapabilityVersion(), "1.0.0");
        String cardPath = blankToDefault(defaults.getCardPath(), "/.well-known/agent-card.json");
        java.util.Map<String, String> headers = defaults.getHeaders() != null
                ? defaults.getHeaders()
                : java.util.Map.of();
        return new StaticInstanceRuntimeBinding(
                obs.tenantId(),
                obs.serviceId(),
                obs.instanceId(),
                frameworkType,
                routeKey,
                contractVersion,
                capabilityVersion,
                cardPath,
                headers,
                defaults.getMaxConcurrency() > 0 ? defaults.getMaxConcurrency() : 10,
                defaults.getWeight() > 0 ? defaults.getWeight() : 100,
                defaults.getRegion());
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * StaticInstanceRuntimeBinding.
     *
     * @param tenantId tenantId
     * @param serviceId serviceId
     * @param instanceId instanceId
     * @param frameworkType frameworkType
     * @param routeKey routeKey
     * @param contractVersion contractVersion
     * @param capabilityVersion capabilityVersion
     * @param cardPath cardPath
     * @param headers headers
     * @param maxConcurrency maxConcurrency
     * @param weight weight
     * @param region region
     * @since 0.1.0
     */
    public record StaticInstanceRuntimeBinding(
            String tenantId,
            String serviceId,
            String instanceId,
            FrameworkType frameworkType,
            String routeKey,
            String contractVersion,
            String capabilityVersion,
            String cardPath,
            java.util.Map<String, String> headers,
            int maxConcurrency,
            int weight,
            String region
    ) {

    }

    /**
     * ReconciliationResult.
     *
     * @param success success
     * @param sourceId sourceId
     * @param sourceRevision sourceRevision
     * @param created created
     * @param updated updated
     * @param draining draining
     * @param failureCode failureCode
     * @param message message
     * @param traceId traceId
     * @since 0.1.0
     */
    public record ReconciliationResult(
            boolean success,
            String sourceId,
            long sourceRevision,
            int created,
            int updated,
            int draining,
            String failureCode,
            String message,
            String traceId
    ) {
        static ReconciliationResult success(String sourceId, long revision,
                                            int created, int updated, int draining) {
            return new ReconciliationResult(
                    true, sourceId, revision, created, updated, draining, null, null, null);
        }

        static ReconciliationResult failure(String sourceId, String failureCode,
                                            String message, String traceId) {
            return new ReconciliationResult(
                    false, sourceId, -1, 0, 0, 0, failureCode, message, traceId);
        }
    }

    private static final class ReconciliationCounters {
        int created;
        int updated;
        int draining;

        int created() {
            return created;
        }
        int updated() {
            return updated;
        }
        int draining() {
            return draining;
        }
    }

    private enum ReconcileAction {
        CREATED, UPDATED, DRAINING, FAILED, UNCHANGED
    }
}
