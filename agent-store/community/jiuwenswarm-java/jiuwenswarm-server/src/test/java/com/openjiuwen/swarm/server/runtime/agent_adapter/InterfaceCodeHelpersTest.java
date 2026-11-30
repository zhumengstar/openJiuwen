/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.agent_adapter.fixtures.StubToolCard;

/**
 * Tests for the migrated free helpers in {@link InterfaceCodeHelpers}.
 */
class InterfaceCodeHelpersTest {

    @Nested
    @DisplayName("toolCardIdentity")
    class ToolCardIdentity {

        @Test
        void identityFromStub() {
            StubToolCard card = new StubToolCard("id-A", "name-A");
            Map.Entry<String, String> id = InterfaceCodeHelpers.toolCardIdentity(card);
            assertThat(id.getKey()).isEqualTo("id-A");
            assertThat(id.getValue()).isEqualTo("name-A");
        }

        @Test
        void identityWithNullCardReturnsEmpty() {
            Map.Entry<String, String> id = InterfaceCodeHelpers.toolCardIdentity(null);
            assertThat(id.getKey()).isEmpty();
            assertThat(id.getValue()).isEmpty();
        }
    }

    @Nested
    @DisplayName("iterAgentRails")
    class IterAgentRails {

        @Test
        void emptyWhenAgentHasNoRails() {
            Object agent = new Object();
            assertThat(InterfaceCodeHelpers.iterAgentRails(agent)).isEmpty();
        }
    }

    @Nested
    @DisplayName("agentHasRailType")
    class AgentHasRailType {

        @Test
        void nullAgentReturnsFalse() {
            assertThat(InterfaceCodeHelpers.agentHasRailType(null, new Object())).isFalse();
        }

        @Test
        void nullRailReturnsFalse() {
            assertThat(InterfaceCodeHelpers.agentHasRailType(new Object(), null)).isFalse();
        }
    }

    @Nested
    @DisplayName("queueRailIfMissing")
    class QueueRailIfMissing {

        @Test
        void nullRailReturnsFalse() {
            assertThat(InterfaceCodeHelpers.queueRailIfMissing(new Object(), null)).isFalse();
        }
    }

    @Nested
    @DisplayName("mergeToolCards")
    class MergeToolCards {

        @Test
        void nullAgentReturnsZero() {
            assertThat(InterfaceCodeHelpers.mergeToolCards(null, List.of())).isZero();
        }

        @Test
        void nullListReturnsZero() {
            assertThat(InterfaceCodeHelpers.mergeToolCards(new Object(), null)).isZero();
        }
    }

    @Nested
    @DisplayName("mergeSubagents")
    class MergeSubagents {

        @Test
        void emptyListReturnsZero() {
            assertThat(InterfaceCodeHelpers.mergeSubagents(new Object(), List.of())).isZero();
        }

        @Test
        void nullListReturnsZero() {
            assertThat(InterfaceCodeHelpers.mergeSubagents(new Object(), null)).isZero();
        }
    }

    @Nested
    @DisplayName("resolveMemberWorkspaceRoot")
    class ResolveMemberWorkspaceRoot {

        @Test
        void nullAgentReturnsNull() {
            assertThat(InterfaceCodeHelpers.resolveMemberWorkspaceRoot(null)).isNull();
        }
    }

    @Nested
    @DisplayName("subagentName")
    class SubagentName {

        @Test
        void nullSpecReturnsEmpty() {
            assertThat(InterfaceCodeHelpers.subagentName(null)).isEmpty();
        }
    }
}
