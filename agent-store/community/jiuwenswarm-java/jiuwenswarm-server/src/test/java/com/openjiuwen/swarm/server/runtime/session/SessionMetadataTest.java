/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated constants + small pure helpers in
 * {@link SessionMetadata}.
 */
class SessionMetadataTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void titleMaxLenMatchesPython() {
            assertThat(SessionMetadata.TITLE_MAX_LEN).isEqualTo(50);
        }

        @Test
        void heartbeatSessionPrefixMatchesPython() {
            assertThat(SessionMetadata.HEARTBEAT_SESSION_PREFIX).isEqualTo("heartbeat_");
        }

        @Test
        void deliveryKindServerPushMatchesPython() {
            assertThat(SessionMetadata.DELIVERY_KIND_SERVER_PUSH).isEqualTo("server_push");
        }
    }

    @Nested
    @DisplayName("sanitizeTitle")
    class Sanitize {

        @Test
        void nullReturnsEmpty() {
            assertThat(SessionMetadata.sanitizeTitle(null)).isEmpty();
        }

        @Test
        void plainTitlePassesThrough() {
            assertThat(SessionMetadata.sanitizeTitle("My Session"))
                    .isEqualTo("My Session");
        }

        @Test
        void stripsCompleteInjectedTag() {
            String dirty = "before <system-reminder>x</system-reminder>\nafter";
            String out = SessionMetadata.sanitizeTitle(dirty);
            assertThat(out).doesNotContain("<system-reminder>");
            assertThat(out).contains("before").contains("after");
        }

        @Test
        void truncatesToMaxLen() {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 100; i++) {
                b.append('a');
            }
            String out = SessionMetadata.sanitizeTitle(b.toString());
            assertThat(out).hasSize(SessionMetadata.TITLE_MAX_LEN);
        }

        @Test
        void stripsTruncatedOpeningTag() {
            // A title truncated at the 50-char boundary may leave an
            // opening <system-reminder> without a matching close.
            String dirty = "prefix-<system-reminder>rest of the title that gets cut";
            String out = SessionMetadata.sanitizeTitle(dirty);
            assertThat(out).doesNotContain("<system-reminder");
        }
    }

    @Nested
    @DisplayName("hasValidWorkMode")
    class HasValidWorkMode {

        @Test
        void nullReturnsFalse() {
            assertThat(SessionMetadata.hasValidWorkMode(null)).isFalse();
        }

        @Test
        void nonStringReturnsFalse() {
            assertThat(SessionMetadata.hasValidWorkMode(42)).isFalse();
        }

        @Test
        void codeIsValid() {
            assertThat(SessionMetadata.hasValidWorkMode("code")).isTrue();
            assertThat(SessionMetadata.hasValidWorkMode("  CODE  ")).isTrue();
        }

        @Test
        void workIsValid() {
            assertThat(SessionMetadata.hasValidWorkMode("work")).isTrue();
        }

        @Test
        void unknownValueReturnsFalse() {
            assertThat(SessionMetadata.hasValidWorkMode("production")).isFalse();
        }
    }

    @Nested
    @DisplayName("normalizePathForMatchSafe")
    class Normalize {

        @Test
        void nullReturnsEmpty() {
            assertThat(SessionMetadata.normalizePathForMatchSafe(null)).isEmpty();
        }

        @Test
        void emptyReturnsEmpty() {
            assertThat(SessionMetadata.normalizePathForMatchSafe("")).isEmpty();
        }

        @Test
        void absolutePathNormalised() {
            String out = SessionMetadata.normalizePathForMatchSafe("/tmp/./foo/../bar");
            assertThat(out).isNotNull();
            assertThat(out).doesNotContain("/./").doesNotContain("/../");
        }
    }

    @Nested
    @DisplayName("currentTimestamp")
    class CurrentTimestamp {

        @Test
        void returnsEpochSeconds() {
            double t = SessionMetadata.currentTimestamp();
            // Sanity: should be > 2020-01-01 and < 2100-01-01
            assertThat(t).isBetween(1.5e9, 4.0e9);
        }
    }
}
