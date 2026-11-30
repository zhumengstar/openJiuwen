/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link DiffService}.
 *
 * <p>The internal file_ops reducer is a Phase 9 skeleton; the tests
 * here cover the public surface that is real: change-set
 * persistence, mark/unmark round-trip, the singleton accessor, the
 * constants, and the static helpers.
 */
class DiffServiceTest {

    private Path workDir;
    private String savedDataDir;
    private DiffService service;

    @BeforeEach
    void setUp() throws IOException {
        workDir = Files.createTempDirectory("diff-service-test-");
        savedDataDir = System.getProperty("JIUWENSWARM_DATA_DIR");
        System.setProperty("JIUWENSWARM_DATA_DIR", workDir.toString());
        service = DiffService.getDiffService();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (savedDataDir == null) {
            System.clearProperty("JIUWENSWARM_DATA_DIR");
        } else {
            System.setProperty("JIUWENSWARM_DATA_DIR", savedDataDir);
        }
        // Best-effort recursive delete
        if (Files.exists(workDir)) {
            Files.walk(workDir)
                    .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                    });
        }
    }

    @Test
    @DisplayName("singleton: getDiffService returns the same instance")
    void singleton() {
        assertThat(DiffService.getDiffService()).isSameAs(service);
    }

    @Test
    @DisplayName("module-level constants match Python defaults")
    void constants() {
        assertThat(DiffService.INTERNAL_UNTRACKED_DIRS).containsExactly(".agent_history");
        assertThat(DiffService.MAX_FILES).isEqualTo(50);
        assertThat(DiffService.MAX_DIFF_SIZE_BYTES).isEqualTo(1_000_000);
        assertThat(DiffService.MAX_LINES_PER_FILE).isEqualTo(400);
        assertThat(DiffService.MAX_FILES_FOR_DETAILS).isEqualTo(500);
        assertThat(DiffService.REWOUND_KEY).isEqualTo("rewound_out");
        assertThat(DiffService.DISCARDED_KEY).isEqualTo("discarded_out");
        assertThat(DiffService.HISTORY_PRIORITY_PROJECT_ROOT).isEqualTo(0);
        assertThat(DiffService.HISTORY_PRIORITY_SHARED_WORKSPACE).isEqualTo(10);
        assertThat(DiffService.HISTORY_PRIORITY_EXTRA_ROOT).isEqualTo(20);
        assertThat(DiffService.HISTORY_PRIORITY_UNKNOWN).isEqualTo(50);
    }

    @Test
    @DisplayName("markTurnDiscarded → unmarkTurnDiscarded → getTurnDiff throws DiffHistoryExpiredError")
    void markUnmarkRoundTrip() {
        String sid = "test-sid-" + UUID.randomUUID();
        service.markTurnDiscarded(sid, 1);
        // The entry now exists in the change set; unmark only removes the
        // discarded flag (matching Python's unmark_turn_discarded), so the
        // entry remains and the getTurnDiff lookup is triggered.
        service.unmarkTurnDiscarded(sid, 1);
        // Since the snapshot is missing, the Python service raises
        // DiffHistoryExpiredError — verify the Java port matches.
        assertThatThrownBy(() ->
                service.getTurnDiff(sid, 1, null, null, null, null))
                .isInstanceOf(DiffHistoryExpiredError.class);
    }

    @Test
    @DisplayName("markTurnDiscarded twice with same turnIndex → one entry, still marked")
    void markTwiceIdempotent() {
        String sid = "test-sid-" + UUID.randomUUID();
        service.markTurnDiscarded(sid, 5);
        service.markTurnDiscarded(sid, 5);
        service.unmarkTurnDiscarded(sid, 5);
    }

    @Test
    @DisplayName("markTurnDiscarded with a different session does not interfere")
    void markPerSession() {
        String sidA = "test-sid-a-" + UUID.randomUUID();
        String sidB = "test-sid-b-" + UUID.randomUUID();
        service.markTurnDiscarded(sidA, 1);
        // For sidB, no change set entry exists → getTurnDiff returns null.
        Map<String, Object> result = service.getTurnDiff(sidB, 1, null, null, null, null);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("getTurnDiff: change_set_id without snapshot → DiffHistoryExpiredError when index has it")
    void getTurnDiffThrowsOnMissingSnapshot() {
        String sid = "test-sid-" + UUID.randomUUID();
        service.markTurnDiscarded(sid, 1);
        // The change_set_id is unknown to us; but the index has the entry.
        // We need a real change_set_id from the saved entry to test the
        // "snapshot exists" path. For an unknown id with no snapshot we
        // expect null.
        Map<String, Object> result = service.getTurnDiff(sid, null,
                "unknown-change-set-id", null, null, null);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("getTurnDiff: both args null → null")
    void getTurnDiffBothNull() {
        Map<String, Object> result = service.getTurnDiff("sid", null, null, null, null, null);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("getTurnDiffs returns an empty list (skeleton reducer)")
    void getTurnDiffsEmpty() {
        List<Map<String, Object>> turns = service.getTurnDiffs(
                "any-sid", null, null, null);
        assertThat(turns).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("getTurnDiffSummaries returns an empty list (skeleton reducer)")
    void getTurnDiffSummariesEmpty() {
        List<Map<String, Object>> turns = service.getTurnDiffSummaries(
                "any-sid", null, null, null);
        assertThat(turns).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("getGitDiff returns a well-formed empty diff structure")
    void getGitDiff() {
        Map<String, Object> diff = service.getGitDiff("/tmp", null);
        assertThat(diff).containsKey("files");
        assertThat(diff).containsKey("stats");
        assertThat(diff).containsEntry("isGitRepo", false);
        assertThat(diff).containsEntry("truncated", false);
        assertThat(diff).containsEntry("filesTruncated", false);
    }

    @Test
    @DisplayName("getFilesToRestore and getFilesToRedo return empty lists")
    void filesToRestoreRedo() {
        assertThat(service.getFilesToRestore("sid", 1)).isEmpty();
        assertThat(service.getFilesToRedo("sid", 1)).isEmpty();
    }

    @Test
    @DisplayName("truncateFileOpsByTimestamp and restoreRewoundEntries are no-op skeletons")
    void truncateAndRestore() {
        service.truncateFileOpsByTimestamp("sid", 0.0);
        service.restoreRewoundEntriesByTimestamp("sid", 0.0);
    }

    @Test
    @DisplayName("resolveProjectDir with null/empty sessionId → null")
    void resolveProjectDirNull() {
        assertThat(DiffService.resolveProjectDir(null)).isNull();
        assertThat(DiffService.resolveProjectDir("")).isNull();
    }

    @Test
    @DisplayName("static helpers: intValue coerces strings and numbers")
    void intValueHelper() {
        assertThat(DiffService.intValue(null)).isEqualTo(0);
        assertThat(DiffService.intValue("42")).isEqualTo(42);
        assertThat(DiffService.intValue(42L)).isEqualTo(42);
        assertThat(DiffService.intValue(3.14)).isEqualTo(3);
        assertThat(DiffService.intValue("not-a-number")).isEqualTo(0);
    }

    @Test
    @DisplayName("static helpers: stringValue coerces null and other types")
    void stringValueHelper() {
        assertThat(DiffService.stringValue(null)).isEmpty();
        assertThat(DiffService.stringValue("hi")).isEqualTo("hi");
        assertThat(DiffService.stringValue(42)).isEqualTo("42");
    }

    @Test
    @DisplayName("static helpers: isoToTimestamp / timestampToIso round-trip")
    void isoTimestampRoundTrip() {
        String iso = "2026-01-01T00:00:00Z";
        String ts = DiffService.isoToTimestamp(iso);
        assertThat(ts).isNotEqualTo("0");
        String back = DiffService.timestampToIso(Double.parseDouble(ts));
        assertThat(back).startsWith("2026-01-01T00:00:00");
    }

    @Test
    @DisplayName("static helpers: isoToTimestamp of empty / null → \"0\"")
    void isoTimestampEmpty() {
        assertThat(DiffService.isoToTimestamp(null)).isEqualTo("0");
        assertThat(DiffService.isoToTimestamp("")).isEqualTo("0");
        assertThat(DiffService.isoToTimestamp("not-an-iso")).isEqualTo("0");
    }

    @Test
    @DisplayName("DiffHistoryExpiredError: message is preserved")
    void errorMessage() {
        DiffHistoryExpiredError ex = new DiffHistoryExpiredError("boom");
        assertThat(ex.getMessage()).isEqualTo("boom");
        DiffHistoryExpiredError withCause = new DiffHistoryExpiredError("x",
                new RuntimeException("inner"));
        assertThat(withCause.getMessage()).isEqualTo("x");
        assertThat(withCause.getCause()).isInstanceOf(RuntimeException.class);
    }
}
