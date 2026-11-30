/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.state;

import com.openjiuwen.studio.dsl.multiagent.control.HierarchicalControlAgent;
import com.openjiuwen.studio.dsl.multiagent.runner.StandaloneRunner;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Two-layer group state (L2 §4.6, Python {@code agent_group/group_state.py:AgentGroupState}):
 * control-agent state (call count + interrupt stack) nested with the {@link RunState} carrying
 * queue and member snapshots.
 *
 * <p>Hosts persist this object by {@code conversationId} via FEAT-003; cross-conversation history
 * stitching is OUT of this slice.</p>
 *
 * @since 0.1.1
 */
public class AgentGroupState {
    private String currentAgentId;
    private List<String> interruptedAgents = new ArrayList<>();
    private int currentAgentCallsCount;
    private RunState runState = new RunState();
    private String lastUpdatedAt = Instant.now().toString();

    /**
     * Python {@code restore_agent_group_state} parity — restores runner state first, then the
     * control-agent state (L2 §3.7 order).
     *
     * @param runner runner to restore into
     * @param controlAgent control agent to restore into
     * @since 0.1.1
     */
    public void restoreAgentGroupState(StandaloneRunner runner, HierarchicalControlAgent controlAgent) {
        runner.loadState(runState);
        controlAgent.loadState(this);
    }

    /**
     * Python {@code save_agent_group_state} parity — snapshots the runner (members + queue), the
     * interrupt stack and the control-agent call count (L2 §4.6/§5.4): a resumed conversation
     * keeps its consumed budget, and the count survives the persisted {@code toDict()} form.
     *
     * @param runner runner to snapshot
     * @param controlAgent control agent to snapshot
     * @since 0.1.1
     */
    public void saveAgentGroupState(StandaloneRunner runner, HierarchicalControlAgent controlAgent) {
        RunState saved = runner == null ? null : runner.getState();
        runState = saved != null ? saved : new RunState();
        interruptedAgents = new ArrayList<>(controlAgent.getInterruptedAgents());
        currentAgentCallsCount = controlAgent.getCurrentAgentCallsCount();
        currentAgentId = controlAgent.getCurrentAgentId();
        lastUpdatedAt = Instant.now().toString();
    }

    /**
     * currentAgentId.
     *
     * @return last agent id, may be null (Python never writes it either)
     * @since 0.1.1
     */
    public String getCurrentAgentId() {
        return currentAgentId;
    }

    /**
     * Sets currentAgentId.
     *
     * @param currentAgentId last agent id
     * @since 0.1.1
     */
    public void setCurrentAgentId(String currentAgentId) {
        this.currentAgentId = currentAgentId;
    }

    /**
     * interruptedAgents.
     *
     * @return LIFO interrupt stack (tail = most recent)
     * @since 0.1.1
     */
    public List<String> getInterruptedAgents() {
        return interruptedAgents;
    }

    /**
     * Sets interruptedAgents.
     *
     * @param interruptedAgents LIFO interrupt stack
     * @since 0.1.1
     */
    public void setInterruptedAgents(List<String> interruptedAgents) {
        this.interruptedAgents = interruptedAgents == null ? new ArrayList<>() : new ArrayList<>(interruptedAgents);
    }

    /**
     * currentAgentCallsCount.
     *
     * @return call counter
     * @since 0.1.1
     */
    public int getCurrentAgentCallsCount() {
        return currentAgentCallsCount;
    }

    /**
     * Sets currentAgentCallsCount.
     *
     * @param currentAgentCallsCount call counter
     * @since 0.1.1
     */
    public void setCurrentAgentCallsCount(int currentAgentCallsCount) {
        this.currentAgentCallsCount = currentAgentCallsCount;
    }

    /**
     * runState.
     *
     * @return nested runner state
     * @since 0.1.1
     */
    public RunState getRunState() {
        return runState;
    }

    /**
     * Sets runState.
     *
     * @param runState nested runner state
     * @since 0.1.1
     */
    public void setRunState(RunState runState) {
        this.runState = runState == null ? new RunState() : runState;
    }

    /**
     * lastUpdatedAt.
     *
     * @return ISO timestamp
     * @since 0.1.1
     */
    public String getLastUpdatedAt() {
        return lastUpdatedAt;
    }

    /**
     * Sets lastUpdatedAt.
     *
     * @param lastUpdatedAt ISO timestamp
     * @since 0.1.1
     */
    public void setLastUpdatedAt(String lastUpdatedAt) {
        this.lastUpdatedAt = lastUpdatedAt;
    }

    /**
     * Python pickle-parity serializable map (host persists it via FEAT-003 by conversationId).
     * The call count is part of the persisted form (L2 §4.6); legacy snapshots without the
     * {@code current_agent_calls_count} key are still read back by {@link #fromDict} and fall
     * back to the zero budget.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("current_agent_id", currentAgentId);
        map.put("interrupted_agents", new ArrayList<>(interruptedAgents));
        map.put("current_agent_calls_count", currentAgentCallsCount);
        map.put("run_state", runState == null ? null : runState.toDict());
        map.put("last_updated_at", lastUpdatedAt);
        return map;
    }

    /**
     * Restores from a serialized map.
     *
     * @param data serialized map
     * @return restored group state
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static AgentGroupState fromDict(Map<String, Object> data) {
        AgentGroupState state = new AgentGroupState();
        if (data == null) {
            return state;
        }
        state.currentAgentId = data.get("current_agent_id") == null ? null
                : String.valueOf(data.get("current_agent_id"));
        Object interrupted = data.get("interrupted_agents");
        if (interrupted instanceof List<?> list) {
            state.interruptedAgents = new ArrayList<>();
            for (Object item : list) {
                state.interruptedAgents.add(String.valueOf(item));
            }
        }
        Object calls = data.get("current_agent_calls_count");
        if (calls instanceof Number number) {
            state.currentAgentCallsCount = number.intValue();
        }
        Object runState = data.get("run_state");
        if (runState instanceof Map<?, ?> runStateMap) {
            state.runState = RunState.fromDict((Map<String, Object>) runStateMap);
        }
        state.lastUpdatedAt = data.get("last_updated_at") == null ? Instant.now().toString()
                : String.valueOf(data.get("last_updated_at"));
        return state;
    }
}
