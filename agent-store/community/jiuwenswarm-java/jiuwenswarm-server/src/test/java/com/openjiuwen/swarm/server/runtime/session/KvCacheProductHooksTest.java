/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.session.KvCacheProductHooks.SessionSwitchContext;

/**
 * Tests for the migrated {@link KvCacheProductHooks}. The class
 * currently exposes only the {@link SessionSwitchContext} record.
 */
class KvCacheProductHooksTest {

    @Nested
    @DisplayName("SessionSwitchContext")
    class Context {

        @Test
        void preservesAllFields() {
            SessionSwitchContext c = new SessionSwitchContext(
                    true, false, "team", true);
            assertThat(c.targetIsTeam()).isTrue();
            assertThat(c.previousIsTeam()).isFalse();
            assertThat(c.resolvedMode()).isEqualTo("team");
            assertThat(c.affinityEnabled()).isTrue();
        }

        @Test
        void supportsAllFalse() {
            SessionSwitchContext c = new SessionSwitchContext(
                    false, false, "agent", false);
            assertThat(c.targetIsTeam()).isFalse();
            assertThat(c.affinityEnabled()).isFalse();
        }

        @Test
        void supportsNullMode() {
            SessionSwitchContext c = new SessionSwitchContext(
                    true, true, null, false);
            assertThat(c.resolvedMode()).isNull();
        }

        @Test
        void recordEqualityAndHashCode() {
            SessionSwitchContext a = new SessionSwitchContext(
                    true, false, "team", true);
            SessionSwitchContext b = new SessionSwitchContext(
                    true, false, "team", true);
            assertThat(a).isEqualTo(b);
            assertThat(a.hashCode()).isEqualTo(b.hashCode());
        }
    }
}
