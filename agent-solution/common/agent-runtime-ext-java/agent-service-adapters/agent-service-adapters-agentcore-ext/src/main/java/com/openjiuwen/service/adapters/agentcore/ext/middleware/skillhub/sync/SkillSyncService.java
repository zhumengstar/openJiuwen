/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubThreadFactory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.CatalogSnapshot;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillDownloadResult;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubCatalogEntry;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillPackageCandidate;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Prepares a complete round before acquiring the publication permit. No core or sandbox dependency.
 *
 * @since 2026-10-23
 */
public final class SkillSyncService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SkillSyncService.class);

    private final String instanceId;
    private final SkillHubMiddlewareProperties hub;
    private final SkillSyncProperties settings;
    private final SkillHubCatalogProvider catalog;
    private final SkillManifestStore store;
    private final SkillPublicationCoordinator coordinator;
    private final HubRequestBackoff backoff;
    private final ExternalListFileLoader loader;
    private final ExecutorService executor;
    private final ExecutorService metadataExecutor;
    private final int metadataConcurrency;
    private Running running;
    private SkillSyncReport lastCompleted;
    private boolean accepting;
    private boolean initialTargetSatisfied;
    private Consumer<SkillSyncReport> completion = report -> {
    };
    private Consumer<PreparedSkillPlan> publicationValidator = plan -> {
    };
    private SkillSyncMetrics metrics;

    /**
     * Wires one sync instance; no Core or sandbox dependency is taken here.
     *
     * @param instanceId identity of this sync instance, used in reports and logs
     * @param hub SkillHub connection properties
     * @param settings sync behaviour settings
     * @param catalog catalog provider used for reconciliation
     * @param store manifest store owning the directory
     * @param coordinator publication coordinator
     * @param backoff shared hub backoff state
     * @param loader external rule file loader
     */
    public SkillSyncService(
            String instanceId, SkillHubMiddlewareProperties hub, SkillSyncProperties settings,
            SkillHubCatalogProvider catalog, SkillManifestStore store, SkillPublicationCoordinator coordinator,
            HubRequestBackoff backoff, ExternalListFileLoader loader) {
        this.instanceId = Objects.requireNonNull(instanceId);
        this.hub = hub;
        this.settings = settings;
        this.catalog = catalog;
        this.store = store;
        this.coordinator = coordinator;
        this.backoff = backoff;
        this.loader = loader;
        settings.validate();
        metadataConcurrency = settings.getMetadataConcurrency();
        metadataExecutor = new ThreadPoolExecutor(metadataConcurrency, metadataConcurrency, 0L,
                TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                new SkillHubThreadFactory("skillhub-metadata"));
        executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                new SkillHubThreadFactory("skillhub-sync"));
    }

    public synchronized void startAccepting() {
        accepting = true;
    }

    public synchronized void onCompletion(Consumer<SkillSyncReport> listener) {
        completion = listener;
    }

    public synchronized void observe(SkillSyncMetrics observer) {
        metrics = observer;
    }

    public synchronized void beforePublication(Consumer<PreparedSkillPlan> validator) {
        publicationValidator = Objects.requireNonNull(validator);
    }

    /**
     * Accepts or rejects a trigger; a running round is never joined, and a cooldown answers with
     * its retry delay.
     *
     * @param source what asked for the round
     * @return status, sync identifier and retry hint for the caller
     */
    public synchronized RequestResult requestSync(TriggerSource source) {
        Instant now = Instant.now();
        if (!accepting) {
            return result(503, null, "NOT_READY", now, 0);
        }
        if (running != null) {
            return result(409, running.syncId(), "RUNNING", running.startedAt(), 0);
        }
        long retry = backoff.retryAfterSeconds();
        if (retry > 0) {
            return result(429, null, "COOLDOWN", now, retry);
        }
        String id = instanceId + ":" + UUID.randomUUID();
        running = new Running(id, instanceId, source.name(), now, "CONFIG");
        if (metrics != null) {
            metrics.started();
        }
        Running accepted = running;
        try {
            executor.execute(() -> execute(accepted));
        } catch (RejectedExecutionException ex) {
            running = null;
            if (metrics != null) {
                metrics.rejected();
            }
            return result(503, null, "REJECTED", now, 0);
        }
        return result(202, id, "RUNNING", now, 0);
    }

    private RequestResult result(int status, String id, String state, Instant at, long retry) {
        return new RequestResult(status, id, instanceId, state, at, retry, "/manage/skillhub/report");
    }

    /**
     * Returns the running and last completed round reports.
     *
     * @return immutable view of both reports
     */
    public synchronized ReportView report() {
        return new ReportView(running, lastCompleted);
    }

    public String instanceId() {
        return instanceId;
    }

    /**
     * Returns the snapshot currently published to agents.
     *
     * @return published snapshot of the manifest store
     */
    public PublishedSkillSnapshot publishedSnapshot() {
        return store.snapshot();
    }

    /**
     * Takes a directory usage permit so a publisher waits for this caller instead of swapping
     * content underneath it.
     *
     * @param timeout longest time to wait for the permit
     * @return permit the caller must close
     */
    public AutoCloseable acquireUsage(Duration timeout) {
        try {
            return coordinator.acquireUsage(timeout);
        } catch (InterruptedException failure) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw new IllegalStateException("Interrupted waiting for published skills", failure);
        } catch (TimeoutException failure) {
            throw new IllegalStateException("Timed out waiting for published skills", failure);
        }
    }

    public synchronized boolean initialTargetSatisfied() {
        return initialTargetSatisfied;
    }

    /**
     * Reports whether a published, non-empty skill set is ready for agent registration.
     *
     * @return true when agents may be refreshed
     */
    public boolean skillsAvailable() {
        PublishedSkillSnapshot snapshot = store.snapshot();
        synchronized (this) {
            return coordinator.isReady() && (initialTargetSatisfied || !snapshot.records().isEmpty());
        }
    }

    /**
     * Returns the coarse availability label used by readiness endpoints.
     *
     * @return one of READY, NOT_READY or DEGRADED
     */
    public synchronized String availability() {
        if (!coordinator.isReady()) {
            return "NOT_READY";
        }
        if (lastCompleted != null && !"SUCCESS".equals(lastCompleted.result())) {
            return store.snapshot().records().isEmpty() ? "NOT_READY" : "DEGRADED";
        }
        return initialTargetSatisfied || !store.snapshot().records().isEmpty() ? "READY" : "NOT_READY";
    }

    private synchronized void phase(Round round, String value) {
        round.finishPhase();
        round.phase = value;
        running = new Running(running.syncId(), instanceId, running.source(), running.startedAt(), value);
    }

    /**
     * Drains in-flight readers and commits the prepared plan under the publication permit.
     *
     * @param round round carrying the prepared plan and its staged content
     * @return true when the plan was committed, false when the round changed nothing
     * @throws InterruptedException while waiting for readers to drain
     * @throws IOException when the commit cannot be completed
     */
    private boolean publish(Round round) throws InterruptedException, IOException {
        if (!round.hasChanged()) {
            return false;
        }
        Optional<SkillPublicationCoordinator.PublicationPermit> permit = coordinator
                .awaitPublication(settings.getPublicationDrainTimeout());
        if (permit.isEmpty()) {
            throw new PublicationDrainTimeout();
        }
        try (SkillPublicationCoordinator.PublicationPermit publication = permit.get()) {
            phase(round, "COMMIT");
            LocalSkillManifest candidate = new LocalSkillManifest(
                    1, hub.getType(), round.base.revision(), round.base.manifest().commitId(),
                    round.base.generation(), "", new ArrayList<>(round.next.values()));
            PreparedSkillPlan plan = new PreparedSkillPlan(round.base.revision(), candidate, round.staged);
            currentPublicationValidator().accept(plan);
            store.commit(plan, publication);
            return true;
        }
    }

    /**
     * Reads the publication validator under the monitor so a swap cannot race a commit.
     *
     * @return the validator installed for this instance
     */
    private Consumer<PreparedSkillPlan> currentPublicationValidator() {
        synchronized (this) {
            return publicationValidator;
        }
    }

    /**
     * Labels a finished round: SUCCESS when nothing failed or was blocked, FAILED when no target
     * succeeded and nothing changed, PARTIAL otherwise.
     *
     * @param round finished round
     * @return one of SUCCESS, PARTIAL or FAILED
     */
    private static String roundResult(Round round) {
        if (round.failed.isEmpty() && round.blocked.isEmpty()) {
            return "SUCCESS";
        }
        return round.successfulTargets == 0 && !round.hasChanged() ? "FAILED" : "PARTIAL";
    }

    /**
     * Records that the initial target set has been published at least once.
     */
    private void markInitialTargetSatisfied() {
        synchronized (this) {
            initialTargetSatisfied = true;
        }
    }

    /**
     * Reads the phase of the round currently running.
     *
     * @return phase label recorded when the failure happened
     */
    private String currentPhase() {
        synchronized (this) {
            return running.phase();
        }
    }

    /**
     * Maps a round failure onto the stable reason label reported to callers.
     *
     * @param failure the failure that ended the round
     * @return hub category name, DRAIN_TIMEOUT or ROUND_FAILED
     */
    private static String failureReasonOf(Exception failure) {
        if (failure instanceof InvalidSkillHubRulesException invalidRules) {
            return invalidRules.ruleSourceKind() == InvalidSkillHubRulesException.RuleSourceKind.VERSION
                    ? "CONFIG_INVALID_VERSION_RULES" : "CONFIG_INVALID_VISIBLE_RULES";
        }
        if (failure instanceof SkillHubException typed) {
            return typed.category().name();
        }
        return failure instanceof PublicationDrainTimeout ? "DRAIN_TIMEOUT" : "ROUND_FAILED";
    }

    /**
     * Drops the round's staging directory; a failure here is deferred to the next cleanup pass.
     *
     * @param round round whose staging directory should be discarded
     */
    private void discardStaging(Round round) {
        if (round.stagingRoot == null) {
            return;
        }
        try {
            store.discardStaging(round.stagingRoot);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("SkillHub staging cleanup deferred instanceId={}", instanceId);
        }
    }

    private void execute(Running task) {
        long started = System.nanoTime();
        Round round = new Round();
        String failureStage = null;
        String failureReason = null;
        String failureDetail = null;
        String result;
        boolean committed = false;
        try {
            round.rules = loader.load(hub, settings);
            phase(round, "CATALOG");
            catalog.verifyAccess();
            prepare(round, task.syncId());
            phase(round, "DRAIN");
            committed = publish(round);
            result = roundResult(round);
            if ("SUCCESS".equals(result)) {
                markInitialTargetSatisfied();
                backoff.onSuccess();
            }
        } catch (InterruptedException ex) {
            result = "FAILED";
            failureReason = "INTERRUPTED";
            failureStage = currentPhase();
        } catch (IOException | RuntimeException ex) {
            result = "FAILED";
            failureStage = currentPhase();
            failureReason = failureReasonOf(ex);
            if (ex instanceof InvalidSkillHubRulesException invalidRules) {
                failureDetail = "source=" + invalidRules.source() + " detail=" + invalidRules.detail();
                if (invalidRules.ruleSourceKind() == InvalidSkillHubRulesException.RuleSourceKind.VERSION) {
                    round.versionDiagnostic = invalidRules.diagnosticSource();
                } else {
                    round.visibleDiagnostic = invalidRules.diagnosticSource();
                }
                LOG.warn("SkillHub rule loading failed source={} detail={}", invalidRules.source(),
                        invalidRules.detail());
            }
            if (ex instanceof SkillHubException typed && isSystemic(typed)) {
                backoff.onFailure(typed);
            }
        } finally {
            discardStaging(round);
        }
        publishReport(task, round, started,
                new RoundOutcome(result, committed, failureStage, failureReason, failureDetail));
    }

    /**
     * Builds the round report, hands it to metrics and listeners, and logs the summary line.
     *
     * @param task descriptor of the round that just finished
     * @param round state accumulated while the round ran
     * @param started monotonic start time used for the duration
     * @param outcome result label, commit flag and failure labels of the round
     */
    private void publishReport(Running task, Round round, long started, RoundOutcome outcome) {
        PublishedSkillSnapshot snapshot = store.snapshot();
        round.finishPhase();
        List<SkillSyncReport.ItemOutcome> outcomes = outcomes(round, snapshot, outcome.committed());
        if (!outcome.committed()) {
            round.added.clear();
            round.replaced.clear();
            round.removed.clear();
            round.metadata.clear();
        }
        SkillSyncReport report = new SkillSyncReport(
                task.syncId(), instanceId, hub.getType(), task.source(), task.startedAt(), Instant.now(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), outcome.result(), outcome.committed(),
                outcome.failureStage(), outcome.failureReason(), outcome.failureDetail(), snapshot.revision(),
                snapshot.manifest().commitId(), snapshot.generation(), snapshot.installedFingerprint(),
                round.desired, snapshot.records().size(), round.failed.size(), round.added, round.replaced,
                round.removed, round.unchanged, round.metadata, round.failed, round.blocked, round.renamed,
                visibleSource(round).orElse(null), versionSource(round).orElse(null),
                "LOCAL_DIRECTORY_PUBLICATION",
                configurationFingerprint(round.rules), round.phaseDurations, round.unusedRules, outcomes);
        Consumer<SkillSyncReport> listener;
        synchronized (this) {
            if (metrics != null) {
                metrics.completed(report);
            }
            lastCompleted = report;
            running = null;
            listener = completion;
            notifyAll();
        }
        logRound(task, round, outcome, snapshot, report);
        notifyCompletion(report, listener);
    }

    /**
     * Logs one round summary; credentials, tokens and presigned queries never reach this line.
     *
     * @param task descriptor of the round
     * @param round state accumulated while the round ran
     * @param outcome result label and failure labels
     * @param snapshot snapshot published by the round
     * @param report report handed to listeners
     */
    private void logRound(Running task, Round round, RoundOutcome outcome, PublishedSkillSnapshot snapshot,
            SkillSyncReport report) {
        LOG.info("SkillHub sync instanceId={} syncId={} source={} result={} commitId={} revision={} generation={}"
                + " config={} desired={} installed={} failed={} durationMillis={} phase={}", instanceId,
                task.syncId(), task.source(), outcome.result(), snapshot.manifest().commitId(),
                snapshot.revision(), snapshot.generation(), report.configurationFingerprint(), round.desired,
                snapshot.records().size(), round.failed.size(), report.durationMillis(), outcome.failureStage());
    }

    /**
     * Visible rule source of the round, absent when no external list is configured.
     *
     * @param round round whose rules were loaded
     * @return visible source, or null when no rule file was configured
     */
    private static Optional<ExternalListFileLoader.Source> visibleSource(Round round) {
        if (round.rules != null) {
            return Optional.of(round.rules.visibleSource());
        }
        return Optional.ofNullable(round.visibleDiagnostic);
    }

    /**
     * Version rule source of the round, absent when no external list is configured.
     *
     * @param round round whose rules were loaded
     * @return version source, or null when no rule file was configured
     */
    private static Optional<ExternalListFileLoader.Source> versionSource(Round round) {
        if (round.rules != null) {
            return Optional.of(round.rules.versionSource());
        }
        return Optional.ofNullable(round.versionDiagnostic);
    }

    /**
     * Outcome labels of one finished round.
     *
     * @param result SUCCESS, PARTIAL or FAILED
     * @param committed whether the prepared plan was published
     * @param failureStage phase the failure happened in, null on success
     * @param failureReason stable failure label, null on success
     * @param failureDetail human-readable failure diagnostics, null when no detail is available
     */
    private record RoundOutcome(
            String result, boolean committed, String failureStage, String failureReason, String failureDetail) {
    }

    private void prepare(Round round, String syncId) throws IOException {
        round.base = store.snapshot();
        round.base.records().forEach(record -> round.next.put(record.skillId(), record));
        CatalogSnapshot remote = catalog.fetchCatalog();
        Map<String, SkillHubCatalogEntry> entries = new LinkedHashMap<>();
        for (SkillHubCatalogEntry entry : remote.entries()) {
            entries.put(entry.skillId(), entry);
        }
        Set<String> targets = round.rules.visible().isEmpty() ? entries.keySet() : round.rules.visible();
        targets.forEach(id -> round.targetVersions.put(id, null));
        round.unusedRules.addAll(round.rules.versions().keySet());
        round.unusedRules.removeAll(targets);
        round.desired = targets.size();
        planRemovals(round, entries, targets);
        phase(round, "PACKAGE");
        round.stagingRoot = store.createStaging(
                ExternalListFileLoader.digest(syncId.getBytes(StandardCharsets.UTF_8)));
        prepareTargets(round, entries, targets);
    }

    /**
     * Decides which installed skills leave the published set: those excluded by the visible list, and
     * those the hub no longer lists once a missing identifier has been rechecked.
     *
     * @param round round being prepared
     * @param entries catalog entries keyed by skill identifier
     * @param targets identifiers this round must publish
     */
    private void planRemovals(Round round, Map<String, SkillHubCatalogEntry> entries, Set<String> targets) {
        Set<String> removals = new LinkedHashSet<>();
        Set<String> missing = new LinkedHashSet<>();
        for (LocalSkillRecord old : round.base.records()) {
            boolean excluded = !round.rules.visible().isEmpty() && !targets.contains(old.skillId());
            if (excluded) {
                removals.add(old.skillId());
                continue;
            }
            if (!entries.containsKey(old.skillId())) {
                missing.add(old.skillId());
            }
        }
        Set<String> stillListed = catalog.containsSkills(missing);
        for (LocalSkillRecord old : round.base.records()) {
            if (!missing.contains(old.skillId())) {
                continue;
            }
            if (!stillListed.contains(old.skillId())) {
                removals.add(old.skillId());
                continue;
            }
            round.failed.add(failed(old.skillId(), old, null, SkillHubErrorCategory.UNKNOWN, "CATALOG_CHANGED"));
        }
        int limit = settings.getMaxRemovalsPerSync();
        if (limit > 0 && removals.size() > limit) {
            round.blocked.addAll(removals);
            return;
        }
        for (String id : removals) {
            round.next.remove(id);
            round.removed.add(id);
        }
    }

    /**
     * Resolves and prepares the visible targets one bounded window at a time, so every in-flight
     * candidate is finished and released before an abort propagates.
     *
     * @param round round being prepared
     * @param entries catalog entries keyed by skill identifier
     * @param targets identifiers this round must publish
     * @throws IOException when staging or a download cannot be written
     */
    private void prepareTargets(Round round, Map<String, SkillHubCatalogEntry> entries, Set<String> targets)
            throws IOException {
        SkillPathSafety safety = new SkillPathSafety();
        List<String> orderedTargets = new ArrayList<>(targets);
        for (int start = 0; start < orderedTargets.size(); start += metadataConcurrency) {
            List<CandidateAttempt> attempts = resolveCandidates(
                    orderedTargets.subList(start, Math.min(start + metadataConcurrency, orderedTargets.size())),
                    entries, round.rules);
            try {
                abortOnSystemicFailure(round, attempts);
                for (CandidateAttempt attempt : attempts) {
                    prepareCandidate(round, entries, safety, attempt);
                }
            } finally {
                releaseCandidates(attempts);
            }
        }
    }

    /**
     * Ends the whole round when one window already shows that the hub is unavailable.
     *
     * @param round round being prepared
     * @param attempts resolved candidates of the current window
     */
    private void abortOnSystemicFailure(Round round, List<CandidateAttempt> attempts) {
        for (CandidateAttempt attempt : attempts) {
            if (attempt.failure() instanceof SkillHubException failure && isSystemic(failure)) {
                round.failed.add(failed(attempt.id(), round.next.get(attempt.id()), attempt.requested(),
                        failure.category(), "HUB_UNAVAILABLE"));
                throw failure;
            }
        }
    }

    /**
     * Releases every candidate of a window, including the ones that were never downloaded.
     *
     * @param attempts resolved candidates of the current window
     */
    private void releaseCandidates(List<CandidateAttempt> attempts) {
        for (CandidateAttempt attempt : attempts) {
            if (attempt.candidate() == null) {
                continue;
            }
            releaseCandidate(attempt.candidate());
        }
    }

    /**
     * Releases one candidate while isolating the completed round from a broken provider.
     *
     * @param candidate candidate to release
     */
    private void releaseCandidate(SkillPackageCandidate candidate) {
        CompletableFuture.completedFuture(candidate)
                .thenAccept(catalog::releaseCandidate)
                .exceptionally(failure -> {
                    Throwable cause = completionCause(failure);
                    if (cause instanceof RuntimeException) {
                        LOG.warn("SkillHub candidate release failed instanceId={}", instanceId);
                        return null;
                    }
                    throw new CompletionException(failure);
                });
    }

    /**
     * Notifies one completion listener without allowing a broken listener to lose the report.
     *
     * @param report completed report
     * @param listener listener selected under the service lock
     */
    private void notifyCompletion(SkillSyncReport report, Consumer<SkillSyncReport> listener) {
        CompletableFuture.completedFuture(report)
                .thenAccept(listener)
                .exceptionally(failure -> {
                    Throwable cause = completionCause(failure);
                    if (cause instanceof RuntimeException) {
                        LOG.warn("SkillHub completion scheduling failed instanceId={}", instanceId);
                        return null;
                    }
                    throw new CompletionException(failure);
                });
    }

    private static Throwable completionCause(Throwable failure) {
        return failure instanceof CompletionException completion ? completion.getCause() : failure;
    }

    private List<CandidateAttempt> resolveCandidates(
            List<String> ids, Map<String, SkillHubCatalogEntry> entries, ExternalListFileLoader.Rules rules) {
        List<CompletableFuture<CandidateAttempt>> futures = new ArrayList<>();
        for (String id : ids) {
            var rule = rules.versions().get(id);
            String requested = rule == null ? null : rule.version();
            futures.add(CompletableFuture
                    .supplyAsync(() -> resolveCandidate(id, requested, entries), metadataExecutor)
                    .handle((attempt, failure) -> failure == null
                            ? attempt : candidateFailure(id, requested, failure)));
        }
        return futures.stream().map(CompletableFuture::join).toList();
    }

    /**
     * Resolves metadata for one visible skill identifier.
     *
     * @param id visible skill identifier
     * @param requested pinned version requested by external rules
     * @param entries catalog entries keyed by skill identifier
     * @return successful or failed candidate attempt
     */
    private CandidateAttempt resolveCandidate(
            String id, String requested, Map<String, SkillHubCatalogEntry> entries) {
        if (!entries.containsKey(id)) {
            throw new SkillHubException(SkillHubErrorCategory.NOT_FOUND, "VISIBLE_ID_NOT_FOUND");
        }
        if (requested != null && !catalog.capabilities().pinnedDownload()) {
            throw new SkillHubException(SkillHubErrorCategory.UNSUPPORTED, "PIN_UNSUPPORTED");
        }
        return new CandidateAttempt(id, requested, catalog.fetchPackageMetadata(id, requested), null);
    }

    /**
     * Converts a metadata-resolution failure into the candidate-attempt shape.
     *
     * @param id visible skill identifier
     * @param requested pinned version requested by external rules
     * @param failure completion failure raised by the resolver
     * @return failed candidate attempt
     */
    private static CandidateAttempt candidateFailure(String id, String requested, Throwable failure) {
        Throwable cause = failure instanceof CompletionException completion ? completion.getCause() : failure;
        if (cause instanceof RuntimeException runtime) {
            return new CandidateAttempt(id, requested, null, runtime);
        }
        throw new CompletionException(cause);
    }

    /**
     * Prepares one candidate: a metadata-only refresh when the installed package still matches the
     * hub checksum, otherwise a download into the round's staging directory.
     *
     * @param round round being prepared
     * @param entries catalog entries keyed by skill identifier
     * @param safety path safety helper of this round
     * @param attempt resolved candidate, carrying its failure when metadata resolution failed
     * @throws IOException when staged or downloaded content cannot be written
     */
    private void prepareCandidate(
            Round round, Map<String, SkillHubCatalogEntry> entries, SkillPathSafety safety, CandidateAttempt attempt) {
        String id = attempt.id();
        SkillHubCatalogEntry entry = entries.get(id);
        LocalSkillRecord old = round.next.get(id);
        String requested = attempt.requested();
        SkillPackageCandidate candidate = attempt.candidate();
        round.targetVersions.put(id, candidate == null ? requested : candidate.resolvedVersion());
        round.validationModes.put(id, validationMode(candidate));
        try {
            if (attempt.failure() != null) {
                throw attempt.failure();
            }
            requireMatchingCandidate(id, requested, candidate);
            if (reusesInstalledPackage(old, candidate)) {
                applyMetadataOnly(round, entry, old, candidate);
                return;
            }
            downloadAndRecord(round, entry, old, safety, candidate);
        } catch (SkillHubException ex) {
            if (isSystemic(ex)) {
                round.failed.add(failed(id, old, requested, ex.category(), "HUB_UNAVAILABLE"));
                throw ex;
            }
            round.failed.add(failed(id, old, requested, ex.category(), "PACKAGE_REJECTED"));
        } catch (IOException | RuntimeException ex) {
            round.failed.add(failed(id, old, requested, SkillHubErrorCategory.INSTALL_FAILED, "PACKAGE_INVALID"));
        }
    }

    /**
     * Labels how a candidate will be validated so the round report can show it.
     *
     * @param candidate resolved candidate, null when metadata resolution already failed
     * @return PACKAGE_SHA256, CONTENT_DIGEST_ONLY or NOT_VALIDATED
     */
    private static String validationMode(SkillPackageCandidate candidate) {
        if (candidate == null) {
            return "NOT_VALIDATED";
        }
        return candidate.checksumSha256() == null ? "CONTENT_DIGEST_ONLY" : "PACKAGE_SHA256";
    }

    /**
     * Rejects a candidate that does not answer the request that produced it.
     *
     * @param identifier identifier the round asked for
     * @param requested version the round asked for, null for the latest publication
     * @param candidate candidate returned by the adapter
     */
    private static void requireMatchingCandidate(
            String identifier, String requested, SkillPackageCandidate candidate) {
        boolean identityMatches = identifier.equals(candidate.skillId())
                && Objects.equals(requested, candidate.requestedVersion());
        boolean versionMatches = requested == null || requested.equals(candidate.resolvedVersion());
        if (!identityMatches || !versionMatches) {
            throw new SkillHubException(SkillHubErrorCategory.DOWNLOAD_FAILED, "CANDIDATE_MISMATCH");
        }
    }

    /**
     * Whether the installed package can stay because the hub reports the same package checksum.
     *
     * @param old installed record, null for an addition
     * @param candidate resolved candidate carrying the hub checksum
     * @return true when only metadata has to be refreshed
     */
    private static boolean reusesInstalledPackage(LocalSkillRecord old, SkillPackageCandidate candidate) {
        return old != null && candidate.checksumSha256() != null
                && candidate.checksumSha256().equalsIgnoreCase(old.packageChecksum());
    }

    /**
     * Records a metadata-only refresh: the installed content stays and the report shows the new
     * display name and version.
     *
     * @param round round being prepared
     * @param entry catalog entry of the skill
     * @param old installed record, never null on this path
     * @param candidate resolved candidate
     */
    private void applyMetadataOnly(
            Round round, SkillHubCatalogEntry entry, LocalSkillRecord old, SkillPackageCandidate candidate) {
        String identifier = old.skillId();
        LocalSkillRecord updated = metadata(old, entry, candidate.resolvedVersion(), old.packageChecksum());
        round.next.put(identifier, updated);
        if (updated.equals(old)) {
            round.unchanged.add(identifier);
        } else {
            round.metadata.add(identifier);
        }
        if (!Objects.equals(entry.displayName(), old.displayName())) {
            round.renamed.add(identifier);
        }
        round.successfulTargets++;
    }

    /**
     * Downloads, verifies and records one candidate, staging new content for the commit.
     *
     * @param round round being prepared
     * @param entry catalog entry of the skill
     * @param old installed record, null for an addition
     * @param safety path safety helper of this round
     * @param candidate resolved candidate to download
     * @throws IOException when staged or downloaded content cannot be read
     */
    private void downloadAndRecord(Round round, SkillHubCatalogEntry entry, LocalSkillRecord old,
            SkillPathSafety safety, SkillPackageCandidate candidate) throws IOException {
        String identifier = candidate.skillId();
        String key = old == null ? safety.directoryKey(hub.getType(), identifier) : old.directoryKey();
        String name = old == null ? safety.localName(entry.displayName(), key) : old.localName();
        Path itemStaging = round.stagingRoot.resolve(key);
        SkillDownloadResult downloaded = catalog.download(candidate, itemStaging);
        safety.requireUnder(itemStaging, downloaded.skillPath());
        requireMatchingDownload(candidate, downloaded);
        catalog.verify(downloaded);
        var content = safety.inspectSkill(downloaded.skillPath());
        LocalSkillRecord updated = new LocalSkillRecord(
                hub.getType(), identifier, key, name, key + "/" + name, entry.displayName(),
                content.description(), downloaded.resolvedVersion(), downloaded.checksumSha256(),
                content.contentDigest(), content.skillMdMtime(), Instant.now().toString(), "CATALOG");
        if (old != null && old.contentDigest().equals(content.contentDigest())) {
            updated = metadata(old, entry, downloaded.resolvedVersion(), downloaded.checksumSha256());
            if (updated.equals(old)) {
                round.unchanged.add(identifier);
            } else {
                round.metadata.add(identifier);
            }
        } else {
            round.staged.put(identifier, downloaded.skillPath());
            if (old == null) {
                round.added.add(identifier);
            } else {
                round.replaced.add(identifier);
            }
        }
        round.next.put(identifier, updated);
        if (old != null && !Objects.equals(entry.displayName(), old.displayName())) {
            round.renamed.add(identifier);
        }
        round.successfulTargets++;
    }

    /**
     * Rejects a download whose version or checksum disagrees with the resolved candidate.
     *
     * @param candidate resolved candidate the download answers
     * @param downloaded result reported by the adapter
     */
    private static void requireMatchingDownload(SkillPackageCandidate candidate, SkillDownloadResult downloaded) {
        boolean versionMatches = candidate.resolvedVersion().equals(downloaded.resolvedVersion());
        boolean checksumMatches = candidate.checksumSha256() == null
                || candidate.checksumSha256().equalsIgnoreCase(downloaded.checksumSha256());
        if (!versionMatches || !checksumMatches) {
            throw new SkillHubException(SkillHubErrorCategory.CHECKSUM_MISMATCH, "DOWNLOAD_MISMATCH");
        }
    }

    private String configurationFingerprint(ExternalListFileLoader.Rules rules) {
        String ruleFingerprint = rules == null ? hub.getType()
                : hub.getType() + "\n" + rules.visibleSource().fingerprint() + "\n"
                        + rules.versionSource().fingerprint();
        return ExternalListFileLoader.digest(ruleFingerprint.getBytes(StandardCharsets.UTF_8));
    }

    private static List<SkillSyncReport
            .ItemOutcome> outcomes(Round round, PublishedSkillSnapshot snapshot, boolean committed) {
        Map<String, LocalSkillRecord> previous = new LinkedHashMap<>();
        if (round.base != null) {
            round.base.records().forEach(record -> previous.put(record.skillId(), record));
        }
        Map<String, LocalSkillRecord> applied = new LinkedHashMap<>();
        snapshot.records().forEach(record -> applied.put(record.skillId(), record));
        Set<String> ids = new LinkedHashSet<>(round.targetVersions.keySet());
        ids.addAll(previous.keySet());
        List<SkillSyncReport.ItemOutcome> items = new ArrayList<>();
        for (String id : ids) {
            LocalSkillRecord old = previous.get(id);
            LocalSkillRecord current = applied.get(id);
            LocalSkillRecord mapping = current == null ? old : current;
            String reason = round.failed.stream().anyMatch(item -> item.skillId().equals(id)) ? "TARGET_FAILED"
                    : round.blocked.contains(id) ? "REMOVAL_BLOCKED" : !committed && round.hasChanged()
                            ? "ROUND_NOT_PUBLISHED" : round.added.contains(id) ? "ADDED" : round.replaced.contains(id)
                                    ? "CONTENT_CHANGED" : round.removed.contains(id) ? "REMOVED"
                                            : round.metadata.contains(id) ? "METADATA_CHANGED" : "UNCHANGED";
            items.add(
                    new SkillSyncReport.ItemOutcome(
                    id, mapping == null ? null : mapping.displayName(), mapping == null ? null
                    : mapping.localName(), old == null ? null
                            : old.resolvedVersion(), round.targetVersions.get(id), current == null ? null
                                    : current.resolvedVersion(), reason,
                    round.validationModes.getOrDefault(id, "NOT_VALIDATED")));
        }
        return items;
    }

    private static LocalSkillRecord metadata(
            LocalSkillRecord old, SkillHubCatalogEntry entry, String version, String checksum) {
        return new LocalSkillRecord(
                old.adapterType(), old.skillId(), old.directoryKey(), old.localName(), old.relativePath(),
                entry.displayName(), old.description(), version, checksum, old.contentDigest(), old.skillMdMtime(),
                old.landedAt(), old.source());
    }

    private static SkillSyncReport.FailedItem failed(
            String id, LocalSkillRecord old, String target, SkillHubErrorCategory category, String reason) {
        return new SkillSyncReport.FailedItem(
                id, category, reason, old == null ? null : old.resolvedVersion(), target, old == null ? null
                : old.resolvedVersion());
    }

    private static boolean isSystemic(SkillHubException failure) {
        Integer status = failure.httpStatus();
        return failure.category() == SkillHubErrorCategory.AUTH_FAILED
                || failure.category() == SkillHubErrorCategory.ACCESS_DENIED
                        || failure.category() == SkillHubErrorCategory.CONNECT_FAILED
                                || status != null && (status == 429 || status >= 500);
    }

    @Override
    public void close() {
        synchronized (this) {
            accepting = false;
        }
        executor.shutdown();
        boolean interrupted = false;
        for (;;) {
            try {
                if (executor.awaitTermination(1, TimeUnit.SECONDS)) {
                    break;
                }
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        metadataExecutor.shutdown();
    }

    /**
     * Origin of a synchronization round, used in logs and management reports.
     *
     * @since 2026-10-23
     */
    public enum TriggerSource {
        STARTUP, MANUAL, POLL, RECOVERY, SIGNAL
    }

    public record Running(String syncId, String instanceId, String source, Instant startedAt, String phase) {
    }

    public record ReportView(Running running, SkillSyncReport lastCompleted) {
    }

    public record RequestResult(
            int status, String syncId, String instanceId, String state, Instant acceptedAt, long retryAfterSeconds,
            String reportPath) {
    }

    private record CandidateAttempt(
            String id, String requested, SkillPackageCandidate candidate, RuntimeException failure) {
    }

    private static final class PublicationDrainTimeout extends IllegalStateException {
    }

    private static final class Round {
        private ExternalListFileLoader.Rules rules;
        private ExternalListFileLoader.Source visibleDiagnostic;
        private ExternalListFileLoader.Source versionDiagnostic;
        private PublishedSkillSnapshot base;
        private Path stagingRoot;
        private int desired;
        private int successfulTargets;
        private String phase = "CONFIG";
        private long phaseStarted = System.nanoTime();
        private final Map<String, Long> phaseDurations = new LinkedHashMap<>();
        private final Map<String, String> targetVersions = new LinkedHashMap<>();
        private final Map<String, String> validationModes = new LinkedHashMap<>();
        private final Set<String> unusedRules = new LinkedHashSet<>();

        private final Map<String, LocalSkillRecord> next = new LinkedHashMap<>();
        private final Map<String, Path> staged = new LinkedHashMap<>();
        private final Set<String> added = new LinkedHashSet<>();
        private final Set<String> replaced = new LinkedHashSet<>();
        private final Set<String> removed = new LinkedHashSet<>();
        private final Set<String> unchanged = new LinkedHashSet<>();
        private final Set<String> metadata = new LinkedHashSet<>();
        private final Set<String> blocked = new LinkedHashSet<>();
        private final Set<String> renamed = new LinkedHashSet<>();
        private final List<SkillSyncReport.FailedItem> failed = new ArrayList<>();

        /**
         * Closes the current phase and accumulates its duration.
         */
        private void finishPhase() {
            long now = System.nanoTime();
            phaseDurations.merge(phase, TimeUnit.NANOSECONDS.toMillis(now - phaseStarted), Long::sum);
            phaseStarted = now;
        }

        private boolean hasChanged() {
            return !added.isEmpty() || !replaced.isEmpty() || !removed.isEmpty() || !metadata.isEmpty();
        }
    }
}
