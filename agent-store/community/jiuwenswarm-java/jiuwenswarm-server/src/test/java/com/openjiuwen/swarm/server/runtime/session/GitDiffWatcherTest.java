/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated constants + helpers + records in
 * {@link GitDiffWatcher}.
 */
class GitDiffWatcherTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void pollIntervalMatchesPython() {
            assertThat(GitDiffWatcher.POLL_INTERVAL_SEC).isEqualTo(2.0);
        }

        @Test
        void debounceMatchesPython() {
            assertThat(GitDiffWatcher.DEBOUNCE_SEC).isEqualTo(0.3);
        }

        @Test
        void errorBackoffMatchesPython() {
            assertThat(GitDiffWatcher.ERROR_BACKOFF_SEC).isEqualTo(5.0);
        }

        @Test
        void structuralCodesMatchPython() {
            assertThat(GitDiffWatcher.STRUCTURAL_ERROR_CODES)
                    .containsExactlyInAnyOrder(
                            "NOT_GIT_REPOSITORY",
                            "PROJECT_DIR_MISSING");
        }

        @Test
        void maxPushFailuresIsThree() {
            assertThat(GitDiffWatcher.MAX_PUSH_FAILURES).isEqualTo(3);
        }
    }

    @Nested
    @DisplayName("fingerprint helpers")
    class Fingerprints {

        @Test
        void fingerprintIsDeterministic() {
            String a = GitDiffWatcher.fingerprint("a", "b", "c");
            String b = GitDiffWatcher.fingerprint("a", "b", "c");
            assertThat(a).isEqualTo(b);
        }

        @Test
        void fingerprintChangesWithContent() {
            String a = GitDiffWatcher.fingerprint("a");
            String b = GitDiffWatcher.fingerprint("b");
            assertThat(a).isNotEqualTo(b);
        }

        @Test
        void fingerprintAcceptsNullArray() {
            assertThat(GitDiffWatcher.fingerprint((Object[]) null)).isEmpty();
        }

        @Test
        void summaryFingerprintIsOrderIndependent() {
            Map<String, Object> a = new HashMap<>();
            a.put("k1", "v1");
            a.put("k2", "v2");
            Map<String, Object> b = new HashMap<>();
            b.put("k2", "v2");
            b.put("k1", "v1");
            assertThat(GitDiffWatcher.summaryFingerprint(a))
                    .isEqualTo(GitDiffWatcher.summaryFingerprint(b));
        }

        @Test
        void detailFingerprintIncludesFilesAndSet() {
            Map<String, Object> files = Map.of("a", 1, "b", 2);
            String a = GitDiffWatcher.detailFingerprint(files, Set.of("x", "y"));
            String b = GitDiffWatcher.detailFingerprint(files, Set.of("y", "x"));
            assertThat(a).isEqualTo(b);
        }
    }

    @Nested
    @DisplayName("buildRevision")
    class BuildRevision {

        @Test
        void concatenatesPrefixAndFingerprint() {
            assertThat(GitDiffWatcher.buildRevision("ws.42", "abc123"))
                    .isEqualTo("ws.42.abc123");
        }

        @Test
        void nullPrefixYieldsDotFingerprint() {
            assertThat(GitDiffWatcher.buildRevision(null, "abc"))
                    .isEqualTo(".abc");
        }
    }

    @Nested
    @DisplayName("data records")
    class Records {

        @Test
        void gitDiffWatchPreservesAllFields() {
            GitDiffWatcher.GitDiffWatch w = new GitDiffWatcher.GitDiffWatch(
                    "w1", "p1", "s1", new Object(), "summary",
                    "current", "last_turn", Set.of("a.py"));
            assertThat(w.watchId()).isEqualTo("w1");
            assertThat(w.projectId()).isEqualTo("p1");
            assertThat(w.sessionId()).isEqualTo("s1");
            assertThat(w.scope()).isEqualTo("summary");
            assertThat(w.filesSource()).isEqualTo("current");
            assertThat(w.detailSource()).isEqualTo("last_turn");
            assertThat(w.detailFiles()).containsExactly("a.py");
        }

        @Test
        void filesStatePreservesAllFields() {
            Map<String, Object> cur = Map.of("a", 1);
            Map<String, Object> prev = Map.of("b", 2);
            GitDiffWatcher.GitDiffFilesState s = new GitDiffWatcher.GitDiffFilesState(cur, prev);
            assertThat(s.current()).containsEntry("a", 1);
            assertThat(s.lastTurn()).containsEntry("b", 2);
        }

        @Test
        void detailStatePreservesAllFields() {
            Map<String, Object> cur = Map.of("a", 1);
            Map<String, Object> prev = Map.of("b", 2);
            GitDiffWatcher.GitDiffDetailState s = new GitDiffWatcher.GitDiffDetailState(
                    cur, prev, Set.of("x.py", "y.py"));
            assertThat(s.current()).containsEntry("a", 1);
            assertThat(s.lastTurn()).containsEntry("b", 2);
            assertThat(s.detailFiles()).containsExactlyInAnyOrder("x.py", "y.py");
        }
    }
}
