/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Single owner of directory moves, durable journals and the manifest commit point.
 * No operation falls back from an atomic move to copying.
 *
 * @since 2026-10-23
 */
public final class SkillManifestStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SkillManifestStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SCHEMA_VERSION = 1;

    private final Path localRoot;
    private final Path managedRoot;
    private final Path activeRoot;
    private final Path manifestPath;
    private final String adapterType;
    private final SkillPublicationCoordinator coordinator;
    private final SkillPathSafety safety = new SkillPathSafety();
    private final FaultInjector faultInjector;
    private FileChannel ownerChannel;
    private FileLock ownerLock;
    private volatile PublishedSkillSnapshot snapshot;

    public SkillManifestStore(Path localDir, String adapterType, SkillPublicationCoordinator coordinator) {
        this(localDir, adapterType, coordinator, point -> {
        });
    }

    /**
     * Fault injection is invoked after durable journal, every move, and manifest replacement.
     *
     * @param localDir managed skill directory owned by this store
     * @param adapterType adapter type recorded in every manifest entry
     * @param coordinator publication coordinator guarding directory swaps
     * @param faultInjector test hook invoked at each durability boundary; null in production
     */
    public SkillManifestStore(
            Path localDir, String adapterType, SkillPublicationCoordinator coordinator, FaultInjector faultInjector) {
        localRoot = Objects.requireNonNull(localDir, "localDir").toAbsolutePath().normalize();
        if (adapterType == null || adapterType.isBlank()) {
            throw new IllegalArgumentException("adapterType is required");
        }
        this.adapterType = adapterType;
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.faultInjector = Objects.requireNonNull(faultInjector, "faultInjector");
        managedRoot = safety.requireUnder(localRoot, localRoot.resolve(".skillhub"));
        activeRoot = managedRoot.resolve("active");
        manifestPath = managedRoot.resolve("manifest.json");
    }

    /**
     * Returns the adapter type selected in middleware configuration.
     *
     * @return configured adapter type, never blank
     */
    String adapterType() {
        return adapterType;
    }

    /**
     * Acquire the process lock and finish recovery before making directory usage available.
     *
     * @throws IOException when the lock cannot be taken or recovery fails
     */
    public synchronized void initialize() throws IOException {
        if (ownerLock != null && ownerLock.isValid()) {
            return;
        }
        try {
            Files.createDirectories(safety.requireUnder(localRoot, managedRoot));
            Path lockPath = safety.requireUnder(managedRoot, managedRoot.resolve("owner.lock"));
            ownerChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                ownerLock = ownerChannel.tryLock();
            } catch (OverlappingFileLockException error) {
                throw new IOException("Managed skill directory already has a process owner", error);
            }
            if (ownerLock == null) {
                throw new IOException("Managed skill directory already has a process owner");
            }
            for (String child : List.of("active", "staging", "trash", "journal")) {
                Files.createDirectories(safety.requireUnder(managedRoot, managedRoot.resolve(child)));
            }
            verifyAtomicMoves();
            if (!Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
                try (var active = Files.list(activeRoot)) {
                    if (active.findAny().isPresent()) {
                        throw new IOException("Untracked active directory cannot be adopted without a manifest");
                    }
                }
                writeManifest(emptyManifest());
            }
            recoverIncompleteCommit(true);
            snapshot = loadAndValidate();
            coordinator.markReady();
        } catch (IOException | RuntimeException error) {
            coordinator.block(error);
            releaseOwnership();
            throw error;
        }
    }

    public Path managedRoot() {
        return managedRoot;
    }

    public Path activeRoot() {
        return activeRoot;
    }

    /**
     * Returns the last validated snapshot without touching the file system.
     *
     * @return published snapshot, or an empty one before the first load
     */
    public PublishedSkillSnapshot snapshot() {
        PublishedSkillSnapshot current = snapshot;
        if (current == null) {
            throw new IllegalStateException("Skill manifest store has not completed recovery");
        }
        return current;
    }

    /**
     * Creates an exclusive staging directory for one round.
     *
     * @param syncId round identifier recorded in the staging journal
     * @return staging directory owned by this call
     * @throws IOException when the directory cannot be prepared
     */
    public synchronized Path createStaging(String syncId) throws IOException {
        requireOwner();
        if (syncId == null || !syncId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid staging task ID");
        }
        Path staging = safety.resolveRelative(managedRoot.resolve("staging"), syncId);
        Files.createDirectory(staging);
        return staging;
    }

    /**
     * Reads and validates the published manifest, repairing residue left by an interrupted process.
     *
     * @return validated snapshot
     * @throws IOException when the manifest cannot be read
     */
    public synchronized PublishedSkillSnapshot loadAndValidate() throws IOException {
        requireOwner();
        try {
            LocalSkillManifest manifest = readManifest();
            validateManifest(manifest, true);
            return new PublishedSkillSnapshot(manifest, activeRoot);
        } catch (IOException | RuntimeException error) {
            coordinator.block(error);
            throw error;
        }
    }

    private void recoverIncompleteCommit(boolean allowRollback) throws IOException {
        requireOwner();
        Path journalRoot = safety.requireUnder(managedRoot, managedRoot.resolve("journal"));
        try (var files = Files.list(journalRoot)) {
            for (Path file : files.sorted().toList()) {
                if (file.getFileName().toString().endsWith(".json.tmp")) {
                    safety.requireUnder(journalRoot, file);
                    Files.deleteIfExists(file);
                    continue;
                }
                if (!file.getFileName().toString().endsWith(".json")) {
                    throw new IOException("Unknown entry in transaction journal directory");
                }
                safety.requireUnder(journalRoot, file);
                CommitJournal journal = JSON.readValue(file.toFile(), CommitJournal.class);
                recoverJournal(journal, file, allowRollback);
            }
        } catch (IOException | RuntimeException error) {
            coordinator.block(error);
            throw error;
        }
    }

    /**
     * Commits a prepared plan under the publication permit, then advances revision and generation.
     *
     * @param plan prepared additions, replacements and removals
     * @param permit publication permit already held by the caller
     * @return commit outcome including the new snapshot
     * @throws IOException when the swap cannot be completed
     */
    public synchronized CommitResult commit(
            PreparedSkillPlan plan, SkillPublicationCoordinator.PublicationPermit permit) throws IOException {
        requireOwner();
        coordinator.requirePermit(permit);
        requireNoPendingJournal();
        PublishedSkillSnapshot previous = snapshot();
        requireUnchangedBase(previous, plan);
        LocalSkillManifest next = prepareManifest(previous.manifest(), plan);
        validateManifest(next, false);
        if (previous.records().equals(next.records())) {
            return new CommitResult(previous, false, false);
        }
        List<DirectoryAction> actions = directoryActions(previous.manifest(), next, plan.stagedSkillRoots());
        CommitJournal journal = new CommitJournal(next.commitId(), previous.manifest(), next, actions, false);
        Path journalFile = managedRoot.resolve("journal").resolve(next.commitId() + ".json");
        Path temporaryJournal = journalFile.resolveSibling(journalFile.getFileName() + ".tmp");
        writeNewDurable(temporaryJournal, JSON.writeValueAsBytes(journal));
        atomicMove(temporaryJournal, journalFile, false);
        try {
            faultInjector.after("journal");
            applyActions(actions);
            // Verify the actual installed set before the durable commit point.
            validateManifest(next, true);
            writeManifest(next);
            faultInjector.after("manifest");
            markJournalCommitted(journal, journalFile);
            faultInjector.after("journal-committed");
            PublishedSkillSnapshot published = new PublishedSkillSnapshot(next, activeRoot);
            snapshot = published;
            // Directory users can resume as soon as the caller closes its permit.
            // Trash cleanup runs afterwards through discardStaging/retryCleanup.
            return new CommitResult(published, true, true);
        } catch (IOException | RuntimeException error) {
            if (manifestAlreadyCommitted(next)) {
                // A post-commit failure cannot reverse the committed set.
                validateManifest(next, true);
                snapshot = new PublishedSkillSnapshot(next, activeRoot);
                LOG.warn("Skill publication committed; transaction cleanup will be retried");
                return new CommitResult(snapshot, true, true);
            }
            rollback(journal, journalFile, previous, error);
            throw error;
        }
    }

    /**
     * Refuses to publish while a transaction journal still needs recovery.
     *
     * @throws IOException when a journal is incomplete or unreadable
     */
    private void requireNoPendingJournal() throws IOException {
        Path journalRoot = managedRoot.resolve("journal");
        try (var journals = Files.list(journalRoot)) {
            for (Path file : journals.toList()) {
                safety.requireUnder(journalRoot, file);
                if (!file.getFileName().toString().endsWith(".json")) {
                    throw new IOException("A transaction journal requires recovery before publication");
                }
                CommitJournal pending = JSON.readValue(file.toFile(), CommitJournal.class);
                validateJournal(pending, file);
                if (!pending.committed()) {
                    throw new IOException("An incomplete transaction requires recovery before publication");
                }
            }
        }
    }

    /**
     * Refuses to publish when the manifest moved under this process owner or the plan is stale.
     *
     * @param previous snapshot published before this commit
     * @param plan plan whose base revision must still match
     * @throws IOException when the base moved, or publication is blocked because it moved outside
     */
    private void requireUnchangedBase(PublishedSkillSnapshot previous, PreparedSkillPlan plan) throws IOException {
        if (!readManifest().equals(previous.manifest())) {
            IOException error = new IOException("Published manifest changed outside its process owner");
            coordinator.block(error);
            throw error;
        }
        if (previous.revision() != plan.baseRevision()) {
            throw new IOException("Prepared skill plan has a stale manifest revision");
        }
    }

    /**
     * Moves every replaced directory aside and every staged directory into place, in journal order.
     *
     * @param actions ordered directory actions of this commit
     * @throws IOException when a move cannot be completed
     */
    private void applyActions(List<DirectoryAction> actions) throws IOException {
        for (DirectoryAction action : actions) {
            Path target = safety.resolveRelative(activeRoot, action.target());
            Path backup = safety.resolveRelative(managedRoot, action.backup());
            if (action.hadOld()) {
                Files.createDirectories(backup.getParent());
                atomicMove(target, backup, false);
                faultInjector.after("old:" + action.skillId());
                if (action.staged() == null) {
                    removeEmptyParents(target);
                }
            }
            if (action.staged() == null) {
                continue;
            }
            Path staged = safety.resolveRelative(managedRoot, action.staged());
            Files.createDirectories(target.getParent());
            atomicMove(staged, target, false);
            faultInjector.after("new:" + action.skillId());
        }
    }

    /**
     * Removes directories left empty after a published skill was deleted, without leaving the
     * active root.
     *
     * @param target former published skill directory
     * @throws IOException when a parent cannot be inspected or removed
     */
    private void removeEmptyParents(Path target) throws IOException {
        Path parent = target.getParent();
        while (parent != null && parent.startsWith(activeRoot) && !parent.equals(activeRoot)) {
            try (var children = Files.list(parent)) {
                if (children.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(parent);
            parent = parent.getParent();
        }
    }

    /**
     * Whether the durable manifest already carries this commit, meaning the failure happened after
     * the commit point.
     *
     * @param next manifest this commit tried to publish
     * @return true when the published manifest is the committed one
     * @throws IOException when the manifest cannot be read
     */
    private boolean manifestAlreadyCommitted(LocalSkillManifest next) throws IOException {
        return Objects.equals(readManifest().commitId(), next.commitId());
    }

    /**
     * Rolls a failed commit back through its journal; when recovery fails too, publication is
     * blocked and the recovery failure is attached to the original one.
     *
     * @param journal journal written before the directory actions
     * @param journalFile journal location
     * @param previous snapshot published before this commit
     * @param error failure that ended the commit
     */
    private void rollback(CommitJournal journal, Path journalFile, PublishedSkillSnapshot previous,
            Throwable error) {
        try {
            recoverJournal(journal, journalFile);
            snapshot = new PublishedSkillSnapshot(previous.manifest(), activeRoot);
        } catch (IOException | RuntimeException recoveryError) {
            error.addSuppressed(recoveryError);
            coordinator.block(recoveryError);
        }
    }

    private LocalSkillManifest prepareManifest(LocalSkillManifest old, PreparedSkillPlan plan) throws IOException {
        LocalSkillManifest candidate = plan.candidateManifest();
        if (!adapterType.equals(candidate.adapterType())) {
            throw new IOException("Candidate manifest belongs to a different adapter");
        }
        Map<String, LocalSkillRecord> oldById = index(old.records());
        Set<String> candidateIds = new HashSet<>();
        List<LocalSkillRecord> records = new ArrayList<>();
        for (LocalSkillRecord proposed : candidate.records()) {
            if (!candidateIds.add(proposed.skillId())) {
                throw new IOException("Duplicate stable skill ID in plan");
            }
            LocalSkillRecord previous = oldById.get(proposed.skillId());
            requireStableIdentity(previous, proposed);
            Path root = preparedRoot(previous, proposed, plan);
            SkillPathSafety.SkillContent actual = safety.inspectSkill(root);
            records.add(preparedRecord(proposed, actual));
        }
        if (!candidateIds.containsAll(plan.stagedSkillRoots().keySet())) {
            throw new IOException("Staged directory is not represented in the complete plan");
        }
        records.sort(Comparator.comparing(LocalSkillRecord::skillId));
        String fingerprint = fingerprint(records);
        long generation = old.generation() + (fingerprint.equals(old.installedFingerprint()) ? 0 : 1);
        return new LocalSkillManifest(
                SCHEMA_VERSION, adapterType, old.revision() + 1, UUID.randomUUID().toString(), generation,
                fingerprint, records);
    }

    /**
     * Rejects a plan that changes the stable registry name or filesystem identity of an installed
     * skill without an explicit migration.
     *
     * @param previous installed record, or null for an addition
     * @param proposed record proposed by the round
     * @throws IOException when the stable identity changed
     */
    private static void requireStableIdentity(LocalSkillRecord previous, LocalSkillRecord proposed)
            throws IOException {
        if (previous == null) {
            return;
        }
        boolean stable = previous.localName().equals(proposed.localName())
                && previous.directoryKey().equals(proposed.directoryKey())
                && previous.relativePath().equals(proposed.relativePath());
        if (!stable) {
            throw new IOException("Installed skill names and paths require an explicit migration");
        }
    }

    /**
     * Resolves the directory that holds the verified content for one proposed record.
     *
     * @param previous installed record, or null for an addition
     * @param proposed record proposed by the round
     * @param plan prepared plan carrying staged roots
     * @return staged directory for changed content, or the already active directory for unchanged content
     * @throws IOException when a changed skill has no usable staging directory
     */
    private Path preparedRoot(LocalSkillRecord previous, LocalSkillRecord proposed, PreparedSkillPlan plan)
            throws IOException {
        boolean changed = previous == null || !Objects.equals(previous.contentDigest(), proposed.contentDigest());
        if (!changed) {
            return safety.resolveRelative(activeRoot, previous.relativePath());
        }
        Path root = plan.stagedSkillRoots().get(proposed.skillId());
        if (root == null) {
            throw new IOException("Changed skill has no verified staging directory");
        }
        root = safety.requireUnder(managedRoot.resolve("staging"), root);
        if (root.equals(managedRoot.resolve("staging"))) {
            throw new IOException("A skill cannot consume the staging root");
        }
        requireSameFileStore(root);
        if (previous != null) {
            safety.advanceSkillMtime(root, previous.skillMdMtime());
        }
        forceSkillTree(root);
        return root;
    }

    /**
     * Builds the record written into the candidate manifest.
     *
     * @param proposed record proposed by the round
     * @param actual content actually found on disk
     * @return record carrying the observed markdown mtime
     * @throws IOException when disk content no longer matches the verified plan
     */
    private static LocalSkillRecord preparedRecord(
            LocalSkillRecord proposed, SkillPathSafety.SkillContent actual) throws IOException {
        if (!Objects.equals(proposed.contentDigest(), actual.contentDigest())
                || !Objects.equals(proposed.description(), actual.description())) {
            throw new IOException("Prepared skill no longer matches its verified metadata or content");
        }
        return new LocalSkillRecord(
                proposed.adapterType(), proposed.skillId(), proposed.directoryKey(), proposed.localName(),
                proposed.relativePath(), proposed.displayName(), proposed.description(), proposed.resolvedVersion(),
                proposed.packageChecksum(), proposed.contentDigest(), actual.skillMdMtime(), proposed.landedAt(),
                proposed.source());
    }

    private List<DirectoryAction> directoryActions(
            LocalSkillManifest old, LocalSkillManifest next, Map<String, Path> staged) throws IOException {
        Map<String, LocalSkillRecord> oldById = index(old.records());
        Map<String, LocalSkillRecord> newById = index(next.records());
        List<DirectoryAction> actions = new ArrayList<>();
        Set<String> ids = new TreeSet<>(oldById.keySet());
        ids.addAll(newById.keySet());
        Set<Path> sources = new HashSet<>();
        for (String id : ids) {
            LocalSkillRecord previous = oldById.get(id);
            LocalSkillRecord updated = newById.get(id);
            boolean unchanged = previous != null && updated != null
                    && previous.contentDigest().equals(updated.contentDigest());
            if (unchanged) {
                continue;
            }
            String target = updated == null ? previous.relativePath() : updated.relativePath();
            String source = updated == null ? null : stagedSource(id, staged.get(id), sources);
            actions.add(new DirectoryAction(
                    id, target, source, "trash/" + next.commitId() + "/" + target, previous != null));
        }
        return List.copyOf(actions);
    }

    /**
     * Validates and relativizes the staging root of one changed skill.
     *
     * @param id skill identifier
     * @param staged staging directory supplied by the plan
     * @param sources staging roots already accepted by this commit
     * @return portable path of the staging root under the managed directory
     * @throws IOException when the root is missing or overlaps another staged skill
     */
    private String stagedSource(String id, Path staged, Set<Path> sources) throws IOException {
        Path path = safety.requireUnder(managedRoot.resolve("staging"), staged);
        for (Path existing : sources) {
            if (existing.startsWith(path) || path.startsWith(existing)) {
                throw new IOException("Prepared skills have overlapping staging roots");
            }
        }
        sources.add(path);
        return SkillPathSafety.portable(managedRoot.relativize(path));
    }

    private void recoverJournal(CommitJournal journal, Path journalFile) throws IOException {
        recoverJournal(journal, journalFile, true);
    }

    private void recoverJournal(CommitJournal journal, Path journalFile, boolean allowRollback) throws IOException {
        validateJournal(journal, journalFile);
        LocalSkillManifest current = readManifest();
        if (journal.committed()) {
            recoverCommittedJournal(journal, journalFile, current);
            return;
        }
        if (Objects.equals(current.commitId(), journal.next().commitId())) {
            recoverAlreadySwappedJournal(journal, journalFile, current);
            return;
        }
        if (!current.equals(journal.previous())) {
            throw new IOException("Manifest is neither the old nor the new transaction state");
        }
        if (!allowRollback) {
            throw new IOException("An incomplete transaction requires exclusive recovery before cleanup");
        }
        rollbackJournal(journal, journalFile);
        validateManifest(journal.previous(), true);
        Files.delete(journalFile);
        forceDirectory(journalFile.getParent());
    }

    /**
     * Cleans up a journal whose manifest replacement was already committed.
     *
     * @param journal journal to recover
     * @param journalFile journal location
     * @param current manifest currently on disk
     * @throws IOException when the committed journal disagrees with the current manifest
     */
    private void recoverCommittedJournal(CommitJournal journal, Path journalFile, LocalSkillManifest current)
            throws IOException {
        if (current.revision() < journal.next().revision()
                || current.revision() == journal.next().revision() && !current.equals(journal.next())) {
            throw new IOException("Committed journal is inconsistent with the current manifest");
        }
        // A later manifest may already have replaced or deleted these skills.
        // The durable committed marker proves that only this journal's trash remains.
        cleanupCommitted(journal, journalFile);
    }

    /**
     * Finishes a journal whose directories were already swapped but whose committed marker was not
     * written.
     *
     * @param journal journal to recover
     * @param journalFile journal location
     * @param current manifest currently on disk
     * @throws IOException when the swapped manifest is inconsistent
     */
    private void recoverAlreadySwappedJournal(
            CommitJournal journal, Path journalFile, LocalSkillManifest current) throws IOException {
        if (!current.equals(journal.next())) {
            throw new IOException("Committed manifest does not match its transaction journal");
        }
        validateManifest(current, true);
        try {
            markJournalCommitted(journal, journalFile);
        } catch (IOException error) {
            LOG.warn("Committed skill transaction bookkeeping deferred for commit {}", journal.commitId());
            return;
        }
        cleanupCommitted(journal, journalFile);
    }

    /**
     * Reverses the directory actions of an incomplete journal so the old manifest becomes active
     * again.
     *
     * @param journal incomplete journal
     * @param journalFile journal location
     * @throws IOException when an intermediate directory state is ambiguous
     */
    private void rollbackJournal(CommitJournal journal, Path journalFile) throws IOException {
        List<DirectoryAction> reverse = new ArrayList<>(journal.actions());
        Collections.reverse(reverse);
        for (DirectoryAction action : reverse) {
            rollbackAction(action);
        }
    }

    /**
     * Reverses one directory action.
     *
     * @param action action recorded by the journal
     * @throws IOException when the intermediate state is ambiguous or incomplete
     */
    private void rollbackAction(DirectoryAction action) throws IOException {
        Path target = safety.resolveRelative(activeRoot, action.target());
        Path backup = safety.resolveRelative(managedRoot, action.backup());
        Path staged = action.staged() == null ? null : safety.resolveRelative(managedRoot, action.staged());
        boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        boolean backupExists = Files.exists(backup, LinkOption.NOFOLLOW_LINKS);
        boolean stageExists = staged != null && Files.exists(staged, LinkOption.NOFOLLOW_LINKS);
        if (action.hadOld()) {
            rollbackOldAction(new OldActionState(target, backup, staged, targetExists, backupExists, stageExists));
            return;
        }
        if (targetExists) {
            if (staged == null || stageExists) {
                throw new IOException("Ambiguous new skill while recovering old state");
            }
            Files.createDirectories(staged.getParent());
            atomicMove(target, staged, false);
            return;
        }
        if (!stageExists) {
            throw new IOException("New skill staging state is missing during recovery");
        }
    }

    /**
     * Restores one replaced old directory.
     *
     * @param state paths and existence flags recorded for the old action
     * @throws IOException when the intermediate state is ambiguous or incomplete
     */
    private void rollbackOldAction(OldActionState state) throws IOException {
        Path target = state.target();
        Path backup = state.backup();
        Path staged = state.staged();
        if (!state.backupExists()) {
            if (!state.targetExists() || staged != null && !state.stageExists()) {
                throw new IOException("Old skill cannot be proven complete during recovery");
            }
            return;
        }
        if (state.targetExists()) {
            if (staged == null || state.stageExists()) {
                throw new IOException("Ambiguous replacement while recovering old state");
            }
            Files.createDirectories(staged.getParent());
            atomicMove(target, staged, false);
        }
        Files.createDirectories(target.getParent());
        atomicMove(backup, target, false);
    }

    private record OldActionState(
            Path target, Path backup, Path staged, boolean targetExists, boolean backupExists,
            boolean stageExists) {
    }

    private void validateJournal(CommitJournal journal, Path journalFile) throws IOException {
        if (
                journal == null || journal.commitId() == null || !journal.commitId().matches("[a-f0-9-]{36}")
                || !journalFile.getFileName().toString().equals(journal.commitId() + ".json")
                        || !journal.commitId().equals(journal.next().commitId())
                                || journal.next().revision() != journal.previous().revision() + 1) {
            throw new IOException("Invalid skill transaction journal");
        }
        validateManifest(journal.previous(), false);
        validateManifest(journal.next(), false);
        Map<String, LocalSkillRecord> oldById = index(journal.previous().records());
        Map<String, LocalSkillRecord> nextById = index(journal.next().records());
        Set<String> expected = new HashSet<>();
        Set<String> all = new HashSet<>(oldById.keySet());
        all.addAll(nextById.keySet());
        for (String id : all) {
            LocalSkillRecord old = oldById.get(id);
            LocalSkillRecord next = nextById.get(id);
            if (old == null || next == null || !old.contentDigest().equals(next.contentDigest())) {
                expected.add(id);
            }
        }
        Set<String> actual = new HashSet<>();
        for (DirectoryAction action : journal.actions()) {
            if (!actual.add(action.skillId())) {
                throw new IOException("Duplicate action in transaction journal");
            }
            LocalSkillRecord old = oldById.get(action.skillId());
            LocalSkillRecord next = nextById.get(action.skillId());
            String expectedTarget = next == null ? (old == null ? null : old.relativePath()) : next.relativePath();
            if (
                    !Objects.equals(action.target(), expectedTarget) || action.hadOld() != (old != null)
                    || !action.backup().equals("trash/" + journal.commitId() + "/" + action.target())
                            || (next == null) != (action.staged() == null)) {
                throw new IOException("Journal action does not match its manifest records");
            }
            safety.resolveRelative(activeRoot, action.target());
            safety.resolveRelative(managedRoot, action.backup());
            if (action.staged() != null) {
                Path staged = safety.resolveRelative(managedRoot, action.staged());
                safety.requireUnder(managedRoot.resolve("staging"), staged);
            }
        }
        if (!actual.equals(expected)) {
            throw new IOException("Transaction journal does not contain the complete action set");
        }
    }

    private boolean cleanupCommitted(CommitJournal journal, Path journalFile) {
        try {
            faultInjector.after("cleanup");
            Path trash = safety.resolveRelative(managedRoot.resolve("trash"), journal.commitId());
            deleteManagedTree(trash, managedRoot.resolve("trash"));
            Files.deleteIfExists(journalFile);
            forceDirectory(journalFile.getParent());
            return true;
        } catch (IOException | RuntimeException error) {
            LOG.warn("Committed skill transaction cleanup deferred for commit {}", journal.commitId());
            return false;
        }
    }

    private void markJournalCommitted(CommitJournal journal, Path journalFile) throws IOException {
        CommitJournal committed = new CommitJournal(
                journal.commitId(), journal.previous(), journal.next(), journal.actions(), true);
        Path temporary = journalFile.resolveSibling(journalFile.getFileName() + ".tmp");
        writeDurable(temporary, JSON.writeValueAsBytes(committed), false);
        atomicMove(temporary, journalFile, true);
    }

    /**
     * Builds the failure used for every unusable manifest shape.
     *
     * @return IOException describing a schema, ownership or counter problem
     */
    private static IOException invalidManifest() {
        return new IOException("Manifest schema, adapter ownership or counters are invalid");
    }

    /**
     * Builds the failure used for every unusable record shape.
     *
     * @return IOException describing a malformed or colliding installed record
     */
    private static IOException invalidRecord() {
        return new IOException("Invalid or colliding installed skill record");
    }

    /**
     * Rejects an installed record that is malformed, collides with another entry, or disagrees with
     * the derived directory key, local name and relative path.
     *
     * @param record installed record to validate
     * @param ids skill identifiers seen so far
     * @param keys directory keys seen so far
     * @param names lower-cased local names seen so far
     * @throws IOException when the record is invalid or collides with an earlier one
     */
    private void validateRecord(LocalSkillRecord record, Set<String> ids, Set<String> keys, Set<String> names)
            throws IOException {
        if (record == null || !adapterType.equals(record.adapterType()) || record.skillId() == null
                || record.directoryKey() == null || record.localName() == null) {
            throw invalidRecord();
        }
        boolean nameUsable = record.localName().matches("sk-[a-z0-9-]{1,61}")
                && record.localName().endsWith("-" + record.directoryKey()) && record.localName().length() <= 64;
        boolean digestUsable = record.contentDigest() != null && record.contentDigest().matches("[0-9a-f]{64}");
        boolean descriptionUsable = record.description() != null && !record.description().isBlank();
        if (!nameUsable || !digestUsable || !descriptionUsable) {
            throw invalidRecord();
        }
        boolean derivedKeyMatches = Objects.equals(record.directoryKey(),
                safety.directoryKey(adapterType, record.skillId()));
        boolean pathMatches = Objects.equals(record.relativePath(), record.directoryKey() + "/" + record.localName());
        if (!derivedKeyMatches || !pathMatches || !ids.add(record.skillId()) || !keys.add(record.directoryKey())
                || !names.add(record.localName().toLowerCase(Locale.ROOT))) {
            throw invalidRecord();
        }
    }

    private void validateManifest(LocalSkillManifest manifest, boolean verifyContent) throws IOException {
        if (manifest == null || manifest.schemaVersion() != SCHEMA_VERSION
                || !adapterType.equals(manifest.adapterType())) {
            throw invalidManifest();
        }
        boolean countersUsable = manifest.revision() >= 0 && manifest.generation() >= 0;
        boolean commitIdUsable = manifest.commitId() != null && !manifest.commitId().isBlank();
        if (!countersUsable || !commitIdUsable) {
            throw invalidManifest();
        }
        Set<String> ids = new HashSet<>();
        Set<String> keys = new HashSet<>();
        Set<String> names = new HashSet<>();
        Set<Path> expectedRoots = new HashSet<>();
        for (LocalSkillRecord record : manifest.records()) {
            validateRecord(record, ids, keys, names);

            Path root = safety.resolveRelative(activeRoot, record.relativePath());
            expectedRoots.add(root);
            if (verifyContent) {
                SkillPathSafety.SkillContent content = safety.inspectSkill(root);
                if (
                        !record.contentDigest().equals(content.contentDigest())
                        || !record.description().equals(content.description())
                                || record.skillMdMtime() != content.skillMdMtime()) {
                    throw new IOException("Installed skill content does not match its manifest");
                }
            }
        }
        if (!fingerprint(manifest.records()).equals(manifest.installedFingerprint())) {
            throw new IOException("Installed skill manifest fingerprint is invalid");
        }
        if (verifyContent) {
            try (var paths = Files.walk(activeRoot)) {
                for (Path path : paths.toList()) {
                    safety.requireUnder(activeRoot, path);
                    if (
                            !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                            && expectedRoots.stream().noneMatch(path::startsWith)) {
                        throw new IOException("Untracked content is present in the active scan tree");
                    }
                }
            }
        }
    }

    /**
     * Stable across order, timestamps, instances and metadata-only version changes.
     *
     * @param records records to digest
     * @return stable digest of the given records
     */
    public static String fingerprint(List<LocalSkillRecord> records) {
        MessageDigest digest = SkillPathSafety.digest();
        records.stream().sorted(Comparator.comparing(LocalSkillRecord::skillId)).forEach(record -> {
            for (
                    String field
                    : List.of(
                    record.adapterType(), record.skillId(), record.directoryKey(), record.localName(),
                    record.relativePath(), record.contentDigest())) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
        });
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Map<String, LocalSkillRecord> index(List<LocalSkillRecord> records) throws IOException {
        Map<String, LocalSkillRecord> result = new LinkedHashMap<>();
        for (LocalSkillRecord record : records) {
            if (record == null || result.put(record.skillId(), record) != null) {
                throw new IOException("Duplicate or missing skill record");
            }
        }
        return result;
    }

    private LocalSkillManifest emptyManifest() {
        return new LocalSkillManifest(SCHEMA_VERSION, adapterType, 0, "initial", 0, fingerprint(List.of()), List.of());
    }

    private LocalSkillManifest readManifest() throws IOException {
        safety.requireUnder(managedRoot, manifestPath);
        return JSON.readValue(manifestPath.toFile(), LocalSkillManifest.class);
    }

    private void writeManifest(LocalSkillManifest manifest) throws IOException {
        Path temporary = safety.requireUnder(managedRoot, managedRoot.resolve("manifest.json.tmp"));
        writeDurable(temporary, JSON.writeValueAsBytes(manifest), false);
        atomicMove(temporary, manifestPath, true);
    }

    private void verifyAtomicMoves() throws IOException {
        Path first = managedRoot.resolve(".atomic-" + UUID.randomUUID());
        Path second = managedRoot.resolve(".atomic-" + UUID.randomUUID());
        try {
            Files.write(first, new byte[] {1}, StandardOpenOption.CREATE_NEW);
            Files.write(second, new byte[] {2}, StandardOpenOption.CREATE_NEW);
            atomicMove(first, second, true);
        } finally {
            Files.deleteIfExists(first);
            Files.deleteIfExists(second);
        }
    }

    private void requireSameFileStore(Path path) throws IOException {
        if (!Files.getFileStore(managedRoot).equals(Files.getFileStore(path))) {
            throw new IOException("Skill staging must use the managed directory filesystem");
        }
    }

    private void forceSkillTree(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                safety.requireUnder(root, path);
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    try (FileChannel file = FileChannel.open(path, StandardOpenOption.WRITE)) {
                        file.force(true);
                    }
                } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    forceDirectory(path);
                } else {
                    throw new IOException("Invalid staged filesystem entry");
                }
            }
        }
    }

    private void atomicMove(Path source, Path target, boolean replace) throws IOException {
        safety.requireUnder(managedRoot, source);
        safety.requireUnder(managedRoot, target);
        if (replace) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } else {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Atomic move destination already exists");
            }
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        }
        forceDirectory(source.getParent());
        if (!source.getParent().equals(target.getParent())) {
            forceDirectory(target.getParent());
        }
    }

    private void writeNewDurable(Path path, byte[] bytes) throws IOException {
        writeDurable(path, bytes, true);
    }

    private void writeDurable(Path path, byte[] bytes, boolean createNew) throws IOException {
        safety.requireUnder(managedRoot, path);
        StandardOpenOption creation = createNew ? StandardOpenOption.CREATE_NEW : StandardOpenOption.CREATE;
        try (
                FileChannel file = FileChannel
                .open(path, creation, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                file.write(buffer);
            }
            file.force(true);
        }
        forceDirectory(path.getParent());
    }

    private static void forceDirectory(Path directory) throws IOException {
        // Windows does not expose directory fsync through FileChannel. File force and
        // atomic replace remain mandatory; arbitrary power-loss durability is not claimed.
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /**
     * Retry committed trash cleanup outside the exclusive publication window.
     *
     * @return true when no committed trash is left
     * @throws IOException when the file system cannot be read or written
     */
    public synchronized boolean retryCleanup() throws IOException {
        requireOwner();
        recoverIncompleteCommit(false);
        try (var journals = Files.list(managedRoot.resolve("journal"))) {
            return journals.findAny().isEmpty();
        }
    }

    /**
     * Removes a staging directory after a failed or abandoned round.
     *
     * @param staging staging directory created by this store
     * @throws IOException when the directory cannot be removed
     */
    public synchronized void discardStaging(Path staging) throws IOException {
        requireOwner();
        if (!retryCleanup()) {
            try (var journals = Files.list(managedRoot.resolve("journal"))) {
                for (Path file : journals.toList()) {
                    safety.requireUnder(managedRoot.resolve("journal"), file);
                    if (
                            !file.getFileName().toString().endsWith(".json")
                            || !JSON.readValue(file.toFile(), CommitJournal.class).committed()) {
                        throw new IOException("Staging is retained while an incomplete transaction requires recovery");
                    }
                }
            }
        }
        deleteManagedTree(staging, managedRoot.resolve("staging"));
    }

    private void deleteManagedTree(Path tree, Path allowedRoot) throws IOException {
        Path target = safety.requireUnder(allowedRoot, tree);
        if (target.equals(allowedRoot.toAbsolutePath().normalize())) {
            throw new IOException("Refusing to delete an entire managed resource root");
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(target)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                safety.requireUnder(allowedRoot, path);
                Files.delete(path);
            }
        }
    }

    void requireOwner() {
        if (ownerLock == null || !ownerLock.isValid()) {
            throw new IllegalStateException("Managed skill directory process ownership is required");
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (this) {
            if (ownerLock == null) {
                return;
            }
        }
        try {
            if (!coordinator.awaitShutdown(Duration.ofSeconds(60))) {
                throw new IOException("Active skill calls have not drained; process ownership remains held");
            }
        } catch (InterruptedException error) {
            // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
            throw new IOException("Skill shutdown interrupted; process ownership remains held", error);
        }
        synchronized (this) {
            releaseOwnership();
        }
    }

    private void releaseOwnership() throws IOException {
        try {
            if (ownerLock != null) {
                ownerLock.release();
            }
        } finally {
            ownerLock = null;
            if (ownerChannel != null) {
                ownerChannel.close();
                ownerChannel = null;
            }
        }
    }

    /**
     * Test hook invoked at every durability boundary of a manifest commit.
     *
     * @since 2026-10-23
     */
    @FunctionalInterface
    public interface FaultInjector {
        /**
         * Runs after the named durable write or move.
         *
         * @param crashPoint boundary reached by the commit
         * @throws IOException when the injected fault should fail the commit
         */
        void after(String crashPoint) throws IOException;
    }

    public record DirectoryAction(String skillId, String target, String staged, String backup, boolean hadOld) {
    }

    public record CommitJournal(
            String commitId, LocalSkillManifest previous, LocalSkillManifest next, List<DirectoryAction> actions,
            boolean committed) {
        public CommitJournal {
            actions = List.copyOf(actions);
        }
    }
}
