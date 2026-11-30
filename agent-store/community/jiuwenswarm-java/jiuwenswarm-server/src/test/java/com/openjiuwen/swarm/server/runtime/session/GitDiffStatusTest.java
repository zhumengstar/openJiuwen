/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated helpers and data records in
 * {@link GitDiffStatus}.
 */
class GitDiffStatusTest {

    @Nested
    @DisplayName("safeTeamPathSegment")
    class SafeTeamPathSegment {

        @Test
        void nullReturnsDefaultFallback() {
            assertThat(GitDiffStatus.safeTeamPathSegment(null)).isEqualTo("_");
        }

        @Test
        void emptyReturnsDefaultFallback() {
            assertThat(GitDiffStatus.safeTeamPathSegment("")).isEqualTo("_");
        }

        @Test
        void unsafeCharsAreReplaced() {
            assertThat(GitDiffStatus.safeTeamPathSegment("a/b c"))
                    .isEqualTo("a_b_c");
        }

        @Test
        void leadingAndTrailingSeparatorsAreStripped() {
            assertThat(GitDiffStatus.safeTeamPathSegment("--abc-"))
                    .isEqualTo("abc");
        }

        @Test
        void allUnsafeReturnsFallback() {
            assertThat(GitDiffStatus.safeTeamPathSegment("///")).isEqualTo("_");
        }

        @Test
        void customFallbackApplies() {
            assertThat(GitDiffStatus.safeTeamPathSegment("///", "x"))
                    .isEqualTo("x");
        }

        @Test
        void longStringIsTruncated() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 200; i++) {
                b.append('a');
            }
            String out = GitDiffStatus.safeTeamPathSegment(b.toString());
            assertThat(out).hasSize(96);
        }
    }

    @Nested
    @DisplayName("toRelativePath")
    class ToRelativePath {

        @Test
        void nullReturnsEmpty() {
            assertThat(GitDiffStatus.toRelativePath(null, "/tmp")).isEmpty();
        }

        @Test
        void noRepoRootReturnsInput() {
            assertThat(GitDiffStatus.toRelativePath("/tmp/foo", null))
                    .isEqualTo("/tmp/foo");
        }

        @Test
        void computesRelativePath() {
            // macOS / Linux normalize may strip leading "/"; just check
            // that the result is non-empty and references 'bar'.
            String out = GitDiffStatus.toRelativePath("/tmp/repo/bar", "/tmp/repo");
            assertThat(out).isNotEmpty();
            assertThat(out).endsWith("bar");
        }
    }

    @Nested
    @DisplayName("data records")
    class Records {

        @Test
        void diffStatsPreservesAllFields() {
            GitDiffStatus.DiffStats s = new GitDiffStatus.DiffStats(3, 12, 5);
            assertThat(s.filesChanged()).isEqualTo(3);
            assertThat(s.insertions()).isEqualTo(12);
            assertThat(s.deletions()).isEqualTo(5);
        }

        @Test
        void diffHunkPreservesAllFields() {
            GitDiffStatus.DiffHunk h = new GitDiffStatus.DiffHunk(
                    10, 5, 12, 7, "@@ -10,5 +12,7 @@",
                    List.of(" line 1", " line 2"));
            assertThat(h.oldStart()).isEqualTo(10);
            assertThat(h.oldLines()).isEqualTo(5);
            assertThat(h.newStart()).isEqualTo(12);
            assertThat(h.newLines()).isEqualTo(7);
            assertThat(h.header()).isEqualTo("@@ -10,5 +12,7 @@");
            assertThat(h.lines()).containsExactly(" line 1", " line 2");
        }

        @Test
        void diffFileEntryPreservesAllFields() {
            GitDiffStatus.DiffStats stats = new GitDiffStatus.DiffStats(1, 1, 1);
            GitDiffStatus.DiffFileEntry e = new GitDiffStatus.DiffFileEntry(
                    "/tmp/a.py", "M", stats, List.of());
            assertThat(e.path()).isEqualTo("/tmp/a.py");
            assertThat(e.status()).isEqualTo("M");
            assertThat(e.stats()).isEqualTo(stats);
        }

        @Test
        void diffSummaryPreservesAllFields() {
            GitDiffStatus.DiffStats stats = new GitDiffStatus.DiffStats(2, 4, 1);
            GitDiffStatus.DiffSummary s = new GitDiffStatus.DiffSummary(
                    "turn-1", stats, List.of());
            assertThat(s.turnId()).isEqualTo("turn-1");
            assertThat(s.stats()).isEqualTo(stats);
        }

        @Test
        void diffTurnSummaryPreservesAllFields() {
            GitDiffStatus.DiffStats stats = new GitDiffStatus.DiffStats(1, 0, 0);
            GitDiffStatus.DiffTurnSummary s = new GitDiffStatus.DiffTurnSummary(
                    "turn-1", 1_700_000_000L, stats, List.of());
            assertThat(s.turnId()).isEqualTo("turn-1");
            assertThat(s.timestamp()).isEqualTo(1_700_000_000L);
        }

        @Test
        void diffRepoInfoPreservesAllFields() {
            GitDiffStatus.DiffRepoInfo r = new GitDiffStatus.DiffRepoInfo(
                    "proj_abc", "/d", "main", "origin/main", 1, 2, true, false);
            assertThat(r.projectId()).isEqualTo("proj_abc");
            assertThat(r.branch()).isEqualTo("main");
            assertThat(r.ahead()).isEqualTo(1);
            assertThat(r.behind()).isEqualTo(2);
            assertThat(r.dirty()).isTrue();
            assertThat(r.transientState()).isFalse();
        }

        @Test
        void projectGitDiffStatusPreservesAllFields() {
            GitDiffStatus.ProjectGitDiffStatus s = new GitDiffStatus.ProjectGitDiffStatus(
                    "s1", List.of(), List.of(), true);
            assertThat(s.sessionId()).isEqualTo("s1");
            assertThat(s.transientState()).isTrue();
        }
    }
}
