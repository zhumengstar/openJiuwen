/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.session.SessionRename.Result;
import com.openjiuwen.swarm.server.runtime.session.SessionRename.SessionMetadataOps;

/**
 * Compatibility tests for {@link SessionRename}, mirroring Python's
 * {@code jiuwenswarm/server/runtime/session/session_rename.py}.
 *
 * <p>The orchestrating logic (query / clear / set semantics) is
 * exercised through a {@link FakeMetadataOps} that records every call
 * the helper makes against the session-metadata subsystem. The Python
 * implementation is reproduced faithfully; the Java side adds a
 * {@link SessionMetadataOps} interface so the orchestrating code is
 * independent of the still-blocked session-metadata module.
 */
class SessionRenameTest {

    private final FakeMetadataOps ops = new FakeMetadataOps();

    @AfterEach
    void resetDefaultOps() {
        SessionRename.setDefaultOps(null);
    }

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void renameTitleMaxLenMatchesPython() {
            assertThat(SessionRename.RENAME_TITLE_MAX_LEN).isEqualTo(200);
        }
    }

    @Nested
    @DisplayName("query semantics (no title key)")
    class Query {

        @Test
        void nullTitleReturnsCurrentTitle() {
            ops.metadata.put("s1", metaWithTitle("old title"));
            Result r = SessionRename.applySessionRename(
                    Map.of("session_id", "s1"), null, "tui", ops);
            assertThat(r.success()).isTrue();
            assertThat(r.payload()).containsEntry("session_id", "s1");
            assertThat(r.payload()).containsEntry("title", "old title");
            assertThat(r.payload()).containsEntry("previous_title", "old title");
            assertThat(r.errorMessage()).isNull();
            assertThat(r.errorCode()).isNull();
        }

        @Test
        void nullTitleWithoutSessionIdFallsBackToConnection() {
            ops.metadata.put("c1", metaWithTitle("x"));
            Result r = SessionRename.applySessionRename(Map.of(), "c1", "tui", ops);
            assertThat(r.success()).isTrue();
            assertThat(r.payload()).containsEntry("title", "x");
        }

        @Test
        void nullTitleAndNoConnectionIdFails() {
            Result r = SessionRename.applySessionRename(Map.of(), null, "tui", ops);
            assertThat(r.success()).isFalse();
            assertThat(r.errorCode()).isEqualTo("BAD_REQUEST");
        }

        @Test
        void missingSessionReturnsEmptyTitle() {
            Result r = SessionRename.applySessionRename(
                    Map.of("session_id", "missing"), null, "tui", ops);
            assertThat(r.success()).isTrue();
            assertThat(r.payload()).containsEntry("title", "");
        }
    }

    @Nested
    @DisplayName("clear semantics (empty title)")
    class Clear {

        @Test
        void emptyStringTitleTriggersClear() {
            ops.metadata.put("s1", metaWithTitle("old title"));
            Result r = SessionRename.applySessionRename(
                    Map.of("session_id", "s1", "title", "   "), null, "tui", ops);
            assertThat(r.success()).isTrue();
            assertThat(ops.updates).hasSize(1);
            assertThat(ops.updates.get(0).clearTitle).isTrue();
        }
    }

    @Nested
    @DisplayName("set semantics (non-empty title)")
    class Set {

        @Test
        void newTitleIsApplied() {
            ops.metadata.put("s1", metaWithTitle("old"));
            Result r = SessionRename.applySessionRename(
                    Map.of("session_id", "s1", "title", "new"), null, "tui", ops);
            assertThat(r.success()).isTrue();
            assertThat(ops.updates).hasSize(1);
            assertThat(ops.updates.get(0).newTitle).isEqualTo("new");
            assertThat(ops.updates.get(0).clearTitle).isFalse();
        }

        @Test
        void tooLongTitleIsTruncated() {
            String tooLong = "a".repeat(250);
            ops.metadata.put("s1", metaWithTitle("old"));
            SessionRename.applySessionRename(
                    Map.of("session_id", "s1", "title", tooLong), null, "tui", ops);
            assertThat(ops.updates).hasSize(1);
            assertThat(ops.updates.get(0).newTitle).hasSize(200);
        }

        @Test
        void nonExistentSessionAutoInitialises() {
            // No prior metadata entry -> the helper calls init before update.
            SessionRename.applySessionRename(
                    Map.of("session_id", "new", "title", "t"), null, "tui", ops);
            assertThat(ops.inits).hasSize(1);
            assertThat(ops.updates).hasSize(1);
        }
    }

    @Nested
    @DisplayName("non-dict params")
    class BadParams {

        @Test
        void nullParamsIsTreatedAsEmpty() {
            Result r = SessionRename.applySessionRename(null, "c1", "tui", ops);
            assertThat(r.success()).isTrue();
        }

        @Test
        void stringParamsIsTreatedAsEmpty() {
            Result r = SessionRename.applySessionRename("not a dict", "c1", "tui", ops);
            assertThat(r.success()).isTrue();
        }
    }

    @Nested
    @DisplayName("Result record")
    class ResultRecord {

        @Test
        void carriesAllFields() {
            Map<String, Object> payload = Map.of("k", "v");
            Result r = new Result(false, payload, "boom", "BAD_REQUEST");
            assertThat(r.success()).isFalse();
            assertThat(r.payload()).isSameAs(payload);
            assertThat(r.errorMessage()).isEqualTo("boom");
            assertThat(r.errorCode()).isEqualTo("BAD_REQUEST");
        }
    }

    // ==================== Fake backend ====================

    private static Map<String, Object> metaWithTitle(String title) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        return m;
    }

    private static final class FakeMetadataOps implements SessionMetadataOps {
        final Map<String, Map<String, Object>> metadata = new LinkedHashMap<>();
        final List<String> inits = new ArrayList<>();
        final List<Update> updates = new ArrayList<>();

        @Override
        public Map<String, Object> getSessionMetadata(String sessionId) {
            return metadata.get(sessionId);
        }

        @Override
        public void initSessionMetadata(String sessionId, String channelId) {
            inits.add(sessionId + "@" + channelId);
            metadata.computeIfAbsent(sessionId, k -> new LinkedHashMap<>());
        }

        @Override
        public void updateSessionMetadata(String sessionId, String newTitle,
                                          boolean clearTitle) {
            updates.add(new Update(newTitle, clearTitle));
            Map<String, Object> m = metadata.computeIfAbsent(sessionId,
                    k -> new LinkedHashMap<>());
            if (clearTitle) {
                m.remove("title");
            } else if (newTitle != null) {
                m.put("title", newTitle);
            }
        }

        record Update(String newTitle, boolean clearTitle) {
        }
    }
}
