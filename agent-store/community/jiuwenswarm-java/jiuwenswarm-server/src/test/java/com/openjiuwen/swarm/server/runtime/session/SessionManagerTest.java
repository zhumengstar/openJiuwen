/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the migrated static helpers in {@link SessionManager}.
 */
class SessionManagerTest {

    @Nested
    @DisplayName("getSessionId")
    class GetSessionId {

        @Test
        void nullReturnsDefault() {
            assertThat(SessionManager.getSessionId(null)).isEqualTo("default");
        }

        @Test
        void emptyReturnsDefault() {
            assertThat(SessionManager.getSessionId("")).isEqualTo("default");
        }

        @Test
        void valuePassesThrough() {
            assertThat(SessionManager.getSessionId("abc")).isEqualTo("abc");
        }
    }

    @Nested
    @DisplayName("isOneshotSession")
    class IsOneshotSession {

        @Test
        void nullReturnsFalse() {
            assertThat(SessionManager.isOneshotSession(null)).isFalse();
        }

        @Test
        void heartbeatPrefixReturnsTrue() {
            assertThat(SessionManager.isOneshotSession("heartbeat_42")).isTrue();
        }

        @Test
        void cronPrefixReturnsTrue() {
            assertThat(SessionManager.isOneshotSession("cron_morning")).isTrue();
        }

        @Test
        void otherPrefixReturnsFalse() {
            assertThat(SessionManager.isOneshotSession("web_42")).isFalse();
            assertThat(SessionManager.isOneshotSession("team_session")).isFalse();
        }
    }
}
