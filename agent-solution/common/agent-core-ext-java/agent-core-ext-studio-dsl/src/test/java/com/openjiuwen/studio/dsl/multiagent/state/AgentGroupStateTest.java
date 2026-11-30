/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.state;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-031 group-state persistence contract (L2 §4.6): the call count is part of the persisted
 * form — {@code toDict}/{@code fromDict} must round trip it unchanged, while legacy snapshots
 * lacking the key still restore (falling back to the zero budget).
 *
 * @since 0.1.1
 */
class AgentGroupStateTest {
    @Test
    void roundTripPreservesCallCountAndInterruptStack() {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(7);
        state.setCurrentAgentId("main");
        state.setInterruptedAgents(List.of("a", "b"));
        state.setLastUpdatedAt("2026-09-10T00:00:00Z");
        state.getRunState().setStartTime("2026-09-09T00:00:00Z");
        state.getRunState().setRunning(true);

        AgentGroupState restored = AgentGroupState.fromDict(state.toDict());

        assertThat(restored.getCurrentAgentCallsCount()).isEqualTo(7);
        assertThat(restored.getCurrentAgentId()).isEqualTo("main");
        assertThat(restored.getInterruptedAgents()).containsExactly("a", "b");
        assertThat(restored.getLastUpdatedAt()).isEqualTo("2026-09-10T00:00:00Z");
        assertThat(restored.getRunState().getStartTime()).isEqualTo("2026-09-09T00:00:00Z");
        assertThat(restored.getRunState().isRunning()).isTrue();
    }

    @Test
    void zeroCallCountRoundTripsAsZero() {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(0);

        AgentGroupState restored = AgentGroupState.fromDict(state.toDict());

        assertThat(restored.getCurrentAgentCallsCount()).isZero();
    }

    @Test
    void legacySnapshotWithoutCallCountKeyFallsBackToZero() {
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("current_agent_id", "main");
        legacy.put("interrupted_agents", List.of("a"));
        legacy.put("last_updated_at", "2026-09-10T00:00:00Z");

        AgentGroupState restored = AgentGroupState.fromDict(legacy);

        assertThat(restored.getCurrentAgentCallsCount()).isZero();
        assertThat(restored.getCurrentAgentId()).isEqualTo("main");
        assertThat(restored.getInterruptedAgents()).containsExactly("a");
    }
}
