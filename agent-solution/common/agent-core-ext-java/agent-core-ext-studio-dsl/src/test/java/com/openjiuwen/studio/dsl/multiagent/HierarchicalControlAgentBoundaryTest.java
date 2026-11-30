/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.control.AgentSelection;
import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;
import com.openjiuwen.studio.dsl.multiagent.state.AgentGroupState;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Port of studio {@code tests/unit_tests/controller/test_control_agent_boundary.py} —
 * {@code _select_agent_with_cycle_check} {@code >=} → {@code >} boundary regression
 * (agent-runtime commit 2fe87a9): "exactly reaching the maximum call count" is a normal
 * completion and must not enter the cycle-check branch.
 *
 * <p>The Python cases mock {@code select_agent}/{@code _detect_cycle}; here a recording
 * subclass observes {@code selectAgent} invocations while the real {@code detectCycle} runs —
 * the seeded histories (empty or {@code [agent-a, agent-b, agent-a, agent-b]}) make the real
 * detector reproduce the mocked {@code False}/{@code True} outcomes. The Python tuple
 * {@code (result_agent_id, has_cycle)} maps to {@link AgentSelection#agentId()} /
 * {@link AgentSelection#forceDefault()}.</p>
 *
 * @since 0.1.1
 */
class HierarchicalControlAgentBoundaryTest {
    /**
     * Recording subclass — the Java counterpart of the Python {@code AsyncMock(select_agent)}:
     * counts invocations and returns a scripted id without touching member lookup.
     */
    private static final class RecordingControlAgent extends HierarchicalControlAgent {
        private final AtomicInteger selectAgentCalls = new AtomicInteger();
        private final String selectAgentResult;

        private RecordingControlAgent(AgentGroupConfig config, StandaloneRunner runner,
                String selectAgentResult) {
            super(Set.of(config.getMainAgent().getId()), config, runner);
            this.selectAgentResult = selectAgentResult;
        }

        @Override
        public String selectAgent(Map<String, Object> inputs) {
            selectAgentCalls.incrementAndGet();
            return selectAgentResult;
        }
    }

    private static AgentGroupConfig config(int maxAgentCalls) {
        return AgentGroupConfig.builder()
                .groupId("g1")
                .groupName("boundary-group")
                .description("test_control_agent_boundary port")
                .mainAgent(AgentConfig.builder().id("main-agent-id").build())
                .maxAgentCalls(maxAgentCalls)
                .build();
    }

    private static AgentGroupState stateWithCalls(int calls) {
        AgentGroupState state = new AgentGroupState();
        state.setCurrentAgentCallsCount(calls);
        return state;
    }

    @Test
    void countEqualMaxShouldNotTriggerCycleCheck() {
        // count == max → the cycle branch is skipped, select_agent runs normally
        RecordingControlAgent agent = new RecordingControlAgent(config(5), new StandaloneRunner(), "agent-1");
        agent.loadState(stateWithCalls(5));

        AgentSelection selection = agent.selectWithCycleCheck(Map.of());

        // pre-fix (>=): count=5 >= max=5 → cycle check → (None, False)
        // post-fix (>): count=5 > max=5 is false → select_agent returns "agent-1"
        assertThat(selection.agentId()).isEqualTo("agent-1");
        assertThat(selection.forceDefault()).isFalse();
        assertThat(agent.selectAgentCalls.get()).isEqualTo(1);
    }

    @Test
    void countGreaterThanMaxTriggersCycleCheck() {
        RecordingControlAgent agent = new RecordingControlAgent(config(5), new StandaloneRunner(), "agent-1");
        agent.loadState(stateWithCalls(6));

        // empty history → no cycle → (None, False); select_agent must not be consulted
        AgentSelection selection = agent.selectWithCycleCheck(Map.of());

        assertThat(selection.agentId()).isNull();
        assertThat(selection.forceDefault()).isFalse();
        assertThat(agent.selectAgentCalls.get()).isEqualTo(0);
    }

    @Test
    void countGreaterThanMaxWithCycleDetectedForcesMainAgent() {
        RecordingControlAgent agent = new RecordingControlAgent(config(3), new StandaloneRunner(), "agent-1");
        agent.loadState(stateWithCalls(4));
        agent.getCallAgentHistory().addAll(List.of("agent-a", "agent-b", "agent-a", "agent-b"));

        AgentSelection selection = agent.selectWithCycleCheck(Map.of());

        assertThat(selection.agentId()).isEqualTo("main-agent-id");
        assertThat(selection.forceDefault()).isTrue();
        assertThat(agent.selectAgentCalls.get()).isEqualTo(0);
    }

    @Test
    void countLessThanMaxNormalFlow() {
        RecordingControlAgent agent = new RecordingControlAgent(config(10), new StandaloneRunner(), "agent-2");
        agent.loadState(stateWithCalls(3));

        AgentSelection selection = agent.selectWithCycleCheck(Map.of());

        assertThat(selection.agentId()).isEqualTo("agent-2");
        assertThat(selection.forceDefault()).isFalse();
        assertThat(agent.selectAgentCalls.get()).isEqualTo(1);
    }

    @Test
    void countEqualMaxWithMinimalMax() {
        // boundary: the Python case used max_agent_calls=0, which the Java builder rejects
        // (L2 §2.3, issue #425: explicit maxAgentCalls must be >= 1), so the smallest
        // constructible max is 1 — count=1 == max=1 → equal, not greater → normal selection
        RecordingControlAgent agent = new RecordingControlAgent(config(1), new StandaloneRunner(), "agent-x");
        agent.loadState(stateWithCalls(1));

        AgentSelection selection = agent.selectWithCycleCheck(Map.of());

        assertThat(selection.agentId()).isEqualTo("agent-x");
        assertThat(selection.forceDefault()).isFalse();
        assertThat(agent.selectAgentCalls.get()).isEqualTo(1);
    }
}
