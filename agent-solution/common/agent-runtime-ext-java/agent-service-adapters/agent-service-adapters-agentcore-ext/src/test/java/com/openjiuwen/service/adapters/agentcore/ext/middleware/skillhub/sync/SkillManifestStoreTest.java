/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Manifest commit boundaries, recovery after a real child process halt, readiness blocking on
 * broken content and staging cleanup after the publication permit is released.
 *
 * @since 2026-10-23
 */
class SkillManifestStoreTest {
    @TempDir
    Path temporary;

    /**
     * Waits for a forcibly destroyed fixture process to leave the process table.
     *
     * @param child child process that was already destroyed forcibly
     */
    private static void awaitDestroyed(Process child) {
        try {
            child.onExit().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException failure) {
            throw new AssertionError("Crash fixture did not terminate after being destroyed", failure);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"journal", "old:a", "new:a", "old:b", "new:c", "manifest", "journal-committed"})
    void recoversAfterRealChildProcessHaltAtEveryCommitBoundary(String crashPoint) throws Exception {
        LocalSkillManifest before = createBaselineManifest();
        runCrashWorker(crashPoint);
        assertRecoveredManifest(before, crashPoint);
    }

    private LocalSkillManifest createBaselineManifest() throws Exception {
        SkillPublicationCoordinator firstCoordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore first = new SkillManifestStore(temporary, "test", firstCoordinator)) {
            first.initialize();
            Path staging = first.createStaging("baseline");
            Path a = skill(staging.resolve("a"), "old-a");
            Path b = skill(staging.resolve("b"), "old-b");
            commit(first, firstCoordinator, List.of(record("a", a), record("b", b)), Map.of("a", a, "b", b));
            return first.snapshot().manifest();
        }
    }

    private void runCrashWorker(String crashPoint) throws Exception {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        // Only the test JVM is trusted here. The child is limited to the same classpath and
        // redirects output to a file so a full pipe can never deadlock the parent or child.
        Path childOutput = Files.createTempFile("skillhub-crash-worker", ".log");
        Process child = new ProcessBuilder(
                executable, "-cp", classpath, CrashWorker.class.getName(), temporary.toString(), crashPoint)
                .redirectErrorStream(true)
                .redirectOutput(childOutput.toFile())
                .start();
        try {
            child.onExit().get(30, TimeUnit.SECONDS);
            assertTrue(Files.exists(temporary.resolve("crash-marker")), Files.readString(childOutput));
        } catch (TimeoutException timeout) {
            throw new AssertionError("Crash fixture did not terminate", timeout);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                awaitDestroyed(child);
            }
            Files.deleteIfExists(childOutput);
        }
    }

    private void assertRecoveredManifest(LocalSkillManifest before, String crashPoint) throws Exception {
        SkillPublicationCoordinator recoveredCoordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore recovered = new SkillManifestStore(temporary, "test", recoveredCoordinator)) {
            recovered.initialize();
            PublishedSkillSnapshot snapshot = recovered.loadAndValidate();
            boolean committed = "manifest".equals(crashPoint) || "journal-committed".equals(crashPoint);
            assertEquals(before.revision() + (committed ? 1 : 0), snapshot.revision());
            assertEquals(before.generation() + (committed ? 1 : 0), snapshot.generation());
            assertEquals(
                    committed ? List.of("a", "c")
                    : List.of("a", "b"), snapshot.records().stream().map(LocalSkillRecord::skillId).toList());
            LocalSkillRecord a = snapshot.records().get(0);
            assertEquals(committed ? "new-a" : "old-a", a.description());
            assertEquals(
                    committed ? "new-a"
                    : "old-a", Files.readString(snapshot.activeRoot().resolve(a.relativePath()).resolve("script.txt")));
            if (committed) {
                assertNotEquals(before.records().get(0).skillMdMtime(), a.skillMdMtime());
            }
            try (var journal = Files.list(recovered.managedRoot().resolve("journal"))) {
                assertEquals(0, journal.count());
            }
        }
    }

    @Test
    void metadataOnlyCommitAdvancesRevisionKeepsTree() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            Path staging = store.createStaging("first");
            Path source = skill(staging.resolve("a"), "original");
            commit(store, coordinator, List.of(record("a", source)), Map.of("a", source));
            PublishedSkillSnapshot before = store.snapshot();
            LocalSkillRecord old = before.records().get(0);
            LocalSkillRecord metadata = new LocalSkillRecord(
                    old.adapterType(), old.skillId(), old.directoryKey(), old.localName(), old.relativePath(),
                    "Renamed in catalog", old.description(), "pinned-older-version", "new-package-checksum",
                    old.contentDigest(), -1, old.landedAt(), old.source());
            commit(store, coordinator, List.of(metadata), Map.of());
            PublishedSkillSnapshot after = store.loadAndValidate();
            assertEquals(before.revision() + 1, after.revision());
            assertEquals(before.generation(), after.generation());
            assertEquals(before.installedFingerprint(), after.installedFingerprint());
            assertEquals(old.skillMdMtime(), after.records().get(0).skillMdMtime());
            assertEquals("pinned-older-version", after.records().get(0).resolvedVersion());
            assertEquals(old.localName(), after.records().get(0).localName());
        }
    }

    @Test
    void rejectsASecondProcessOwnerAndWrongAdapterWithoutTouchingOriginal() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore first = new SkillManifestStore(temporary, "test", coordinator)) {
            first.initialize();
            try (
                    SkillManifestStore second = new SkillManifestStore(
                    temporary, "test", new SkillPublicationCoordinator())) {
                assertThrows(IOException.class, second::initialize);
            }
            assertTrue(coordinator.isReady());
        }
        try (SkillManifestStore wrong = new SkillManifestStore(temporary, "other", new SkillPublicationCoordinator())) {
            assertThrows(IOException.class, wrong::initialize);
        }
    }

    @Test
    void aPostManifestFailureRetainsCommitAndRecoveryFinishesCleanup() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator, point -> {
            if ("manifest".equals(point)) {
                throw new IOException("injected post-commit failure");
            }
        })) {
            store.initialize();
            Path source = skill(store.createStaging("first").resolve("a"), "committed");
            CommitResult result = commit(store, coordinator, List.of(record("a", source)), Map.of("a", source));
            assertTrue(result.committed());
            assertTrue(result.cleanupPending());
            assertEquals(1, store.snapshot().records().size());
            // A crash while writing the committed marker can leave this sibling.
            // Recovery rewrites/moves it before reaching the captured temp entry.
            try (var journals = Files.list(store.managedRoot().resolve("journal"))) {
                Path journal = journals.filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
                Files.writeString(journal.resolveSibling(journal.getFileName() + ".tmp"), "{partial-marker");
            }
        }
        try (
                SkillManifestStore recovered = new SkillManifestStore(
                temporary, "test", new SkillPublicationCoordinator())) {
            recovered.initialize();
            assertEquals("committed", recovered.snapshot().records().get(0).description());
            try (var journals = Files.list(recovered.managedRoot().resolve("journal"))) {
                assertEquals(0, journals.count());
            }
        }
    }

    @Test
    void preparationFailurePreservesPublishedSetAndStalePlansCannotCommit() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            Path original = skill(store.createStaging("first").resolve("a"), "original");
            commit(store, coordinator, List.of(record("a", original)), Map.of("a", original));
            LocalSkillManifest before = store.snapshot().manifest();
            Path next = skill(store.createStaging("second").resolve("a"), "new");
            LocalSkillRecord prepared = record("a", next);
            Files.writeString(next.resolve("script.txt"), "changed after preparation");
            assertThrows(IOException.class, () -> commit(store, coordinator, List.of(prepared), Map.of("a", next)));
            assertEquals(before, store.loadAndValidate().manifest());
            try (var permit = coordinator.awaitPublication(Duration.ofSeconds(2)).orElseThrow()) {
                assertThrows(IOException.class, () -> store.commit(new PreparedSkillPlan(0, before, Map.of()), permit));
            }
            assertEquals(before, store.loadAndValidate().manifest());
        }
    }

    @Test
    void deletingSkillRemovesEmptyParentDirectory() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            Path source = skill(store.createStaging("delete-parent").resolve("a"), "installed");
            LocalSkillRecord record = record("a", source);
            commit(store, coordinator, List.of(record), Map.of("a", source));
            Path parent = store.activeRoot().resolve(record.relativePath()).getParent();
            assertTrue(Files.isDirectory(parent));

            commit(store, coordinator, List.of(), Map.of());

            assertFalse(Files.exists(parent));
            assertTrue(store.snapshot().records().isEmpty());
        }
    }

    @Test
    void incompleteJournalTemporaryFileIsDiscardedWithoutChangingManifest() throws Exception {
        try (SkillManifestStore first = new SkillManifestStore(temporary, "test", new SkillPublicationCoordinator())) {
            first.initialize();
            Files.writeString(first.managedRoot().resolve("journal/partial.json.tmp"), "{incomplete");
        }
        try (
                SkillManifestStore recovered = new SkillManifestStore(
                temporary, "test", new SkillPublicationCoordinator())) {
            recovered.initialize();
            assertEquals(0, recovered.snapshot().revision());
            assertFalse(Files.exists(recovered.managedRoot().resolve("journal/partial.json.tmp")));
        }
    }

    @Test
    void cleanupFailureOnlyDefersCleanupAndNeverRollsBackTheCommit() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator, point -> {
            if ("cleanup".equals(point)) {
                throw new IOException("injected cleanup failure");
            }
        })) {
            store.initialize();
            Path source = skill(store.createStaging("first").resolve("a"), "installed");
            CommitResult result = commit(store, coordinator, List.of(record("a", source)), Map.of("a", source));
            assertTrue(result.committed());
            assertTrue(result.cleanupPending());
            assertEquals("installed", store.loadAndValidate().records().get(0).description());
            assertFalse(store.retryCleanup());
            assertTrue(coordinator.isReady());
            Path replacement = skill(store.createStaging("second").resolve("a"), "replacement");
            CommitResult later = commit(
                    store, coordinator, List.of(record("a", replacement)), Map.of("a", replacement));
            assertTrue(later.committed());
            assertEquals("replacement", store.loadAndValidate().records().get(0).description());
            assertFalse(store.retryCleanup());
        }
        try (
                SkillManifestStore recovered = new SkillManifestStore(
                temporary, "test", new SkillPublicationCoordinator())) {
            recovered.initialize();
            assertEquals("replacement", recovered.snapshot().records().get(0).description());
        }
    }

    @Test
    void brokenPublishedContentBlocksReadinessAndServing() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator)) {
            store.initialize();
            Path source = skill(store.createStaging("first").resolve("a"), "original");
            commit(store, coordinator, List.of(record("a", source)), Map.of("a", source));
            Files.writeString(
                    store.activeRoot().resolve(store.snapshot().records().get(0).relativePath()).resolve("script.txt"),
                    "corrupted outside coordinator");
            assertThrows(IOException.class, store::loadAndValidate);
            assertFalse(coordinator.isReady());
            assertThrows(IllegalStateException.class, () -> coordinator.acquireUsage(Duration.ZERO));
        }
        SkillPublicationCoordinator reloaded = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", reloaded)) {
            assertThrows(IOException.class, store::initialize);
            assertFalse(reloaded.isReady());
        }
    }

    @Test
    void cleanupRunsAfterPermitReleaseAndAllowsStagingRemoval() throws Exception {
        SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
        try (SkillManifestStore store = new SkillManifestStore(temporary, "test", coordinator, point -> {
            if ("cleanup".equals(point)) {
                try (var usage = coordinator.acquireUsage(Duration.ZERO)) {
                    // Cleanup must not retain the directory publication permit, so the permit is
                    // available here and released again by the try-with-resources block.
                    assertNotNull(usage);
                } catch (InterruptedException | TimeoutException error) {
                    throw new IOException("Cleanup ran in the exclusive directory publication window", error);
                }
            }
        })) {
            store.initialize();
            Path staging = store.createStaging("first");
            Path source = skill(staging.resolve("a"), "original");
            CommitResult result = commit(store, coordinator, List.of(record("a", source)), Map.of("a", source));
            assertTrue(result.committed());
            assertTrue(result.cleanupPending());
            store.discardStaging(staging);
            assertFalse(Files.exists(staging));
            assertTrue(store.retryCleanup());
            assertEquals("original", store.loadAndValidate().records().get(0).description());
        }
    }

    static Path skill(Path root, String description) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("SKILL.md"), "---\ndescription: " + description + "\n---\nSkill content\n");
        Files.writeString(root.resolve("script.txt"), description);
        return root;
    }

    static LocalSkillRecord record(String id, Path staged) throws IOException {
        SkillPathSafety safety = new SkillPathSafety();
        String key = safety.directoryKey("test", id);
        String name = safety.localName("Skill " + id, key);
        SkillPathSafety.SkillContent content = safety.inspectSkill(staged);
        return new LocalSkillRecord(
                "test", id, key, name, key + "/" + name, "Skill "
                + id, content.description(), "v1", "package-sha256", content.contentDigest(), content.skillMdMtime(),
                "2026-10-23T00:00:00Z", "hub");
    }

    static CommitResult commit(
            SkillManifestStore store, SkillPublicationCoordinator coordinator, List<LocalSkillRecord> records,
            Map<String, Path> staging) throws Exception {
        LocalSkillManifest candidate = new LocalSkillManifest(1, "test", 0, "prepared", 0, "", records);
        try (var permit = coordinator.awaitPublication(Duration.ofSeconds(2)).orElseThrow()) {
            return store.commit(new PreparedSkillPlan(store.snapshot().revision(), candidate, staging), permit);
        }
    }

    /** Separate JVM intentionally skips finally blocks and filesystem unlock. */
    public static final class CrashWorker {
        public static void main(String[] arguments) throws Exception {
            Path root = Path.of(arguments[0]);
            String crashPoint = arguments[1];
            SkillPublicationCoordinator coordinator = new SkillPublicationCoordinator();
            SkillManifestStore store = new SkillManifestStore(root, "test", coordinator, point -> {
                if (point.equals(crashPoint)) {
                    Files.createFile(root.resolve("crash-marker"));
                    Runtime.getRuntime().halt(73);
                }
            });
            store.initialize();
            Path staging = store.createStaging("crash");
            Path a = skill(staging.resolve("a"), "new-a");
            Path c = skill(staging.resolve("c"), "new-c");
            List<LocalSkillRecord> records = new ArrayList<>(List.of(record("a", a), record("c", c)));
            commit(store, coordinator, records, Map.of("a", a, "c", c));
            throw new IllegalStateException("Requested crash boundary was not reached");
        }
    }
}
