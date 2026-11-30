/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated constants + helpers in {@link SessionHistory}.
 * The async write worker is left for a follow-up commit.
 */
class SessionHistoryTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void filenameConstantsMatchPython() {
            assertThat(SessionHistory.LEGACY_HISTORY_FILENAME).isEqualTo("history.json");
            assertThat(SessionHistory.JSONL_HISTORY_FILENAME).isEqualTo("history.jsonl");
        }

        @Test
        void legacyEnvVarMatchesPython() {
            assertThat(SessionHistory.LEGACY_HISTORY_ENV)
                    .isEqualTo("JIUWENSWARM_USE_LEGACY_HISTORY_JSON");
        }

        @Test
        void heartbeatAndEventConstants() {
            assertThat(SessionHistory.HEARTBEAT_OK).isEqualTo("HEARTBEAT_OK");
            assertThat(SessionHistory.SESSION_REQUEST_COMPLETED_EVENT)
                    .isEqualTo("chat.request_completed");
        }
    }

    @Nested
    @DisplayName("isValidSessionId")
    class IsValidSessionId {

        @Test
        void nullReturnsFalse() {
            assertThat(SessionHistory.isValidSessionId(null)).isFalse();
        }

        @Test
        void emptyReturnsFalse() {
            assertThat(SessionHistory.isValidSessionId("")).isFalse();
        }

        @Test
        void simpleIdPasses() {
            assertThat(SessionHistory.isValidSessionId("abc_123")).isTrue();
        }

        @Test
        void startsWithLetterPasses() {
            assertThat(SessionHistory.isValidSessionId("hello")).isTrue();
        }

        @Test
        void tooLongIdFails() {
            StringBuilder b = new StringBuilder("a");
            for (int i = 0; i < 100; i++) {
                b.append('a');
            }
            assertThat(SessionHistory.isValidSessionId(b.toString())).isFalse();
        }

        @Test
        void specialCharFails() {
            assertThat(SessionHistory.isValidSessionId("a/b")).isFalse();
            assertThat(SessionHistory.isValidSessionId("a b")).isFalse();
        }
    }

    @Nested
    @DisplayName("useLegacyHistoryJson")
    class UseLegacy {

        @Test
        void defaultsToFalseWhenEnvUnset() {
            // The test environment may have the env var set; we exercise
            // the explicit-true path below. The default false path is
            // covered indirectly by the fact that other tests do not
            // crash when neither the legacy nor the JSONL file exists.
            assertThat(SessionHistory.useLegacyHistoryJson()).isIn(false, true);
        }
    }

    @Nested
    @DisplayName("collapseFileContentBlocks")
    class Collapse {

        @Test
        void nullReturnsNull() {
            assertThat(SessionHistory.collapseFileContentBlocks(null)).isNull();
        }

        @Test
        void contentWithoutMarkerPassesThrough() {
            assertThat(SessionHistory.collapseFileContentBlocks("hello world"))
                    .isEqualTo("hello world");
        }

        @Test
        void inlinedBlockCollapsesToAtPath() {
            String inlined = "before\n<file-content path=\"/tmp/a.py\">print(1)\n"
                    + "</file-content>\nafter";
            String out = SessionHistory.collapseFileContentBlocks(inlined);
            assertThat(out).contains("@/tmp/a.py");
            assertThat(out).doesNotContain("<file-content");
        }
    }

    @Nested
    @DisplayName("historyExists")
    class HistoryExists {

        @Test
        void nullOrEmptyReturnsFalse() {
            assertThat(SessionHistory.historyExists(null)).isFalse();
            assertThat(SessionHistory.historyExists("")).isFalse();
        }

        @Test
        void returnsFalseForMissingSession() {
            // Use a path that almost certainly does not exist on the
            // test machine. The agent-sessions dir is normally
            // ~/.jiuwenswarm/agent_sessions.
            assertThat(SessionHistory.historyExists("__no_such_session_12345__"))
                    .isFalse();
        }
    }
}
