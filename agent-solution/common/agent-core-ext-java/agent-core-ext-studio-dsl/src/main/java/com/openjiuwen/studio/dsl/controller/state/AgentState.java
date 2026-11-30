/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.state;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent state snapshot of the controller agent, mirroring the Python
 * {@code jiuwen/controller/agent/agent.py:AgentState} dataclass
 * {@code (workflow_states, task_queue_state, controller_state, controller_global_variables,
 * created_at)}.
 *
 * <p>The plan-execute state is out of scope for this Controller-only slice. {@code toDict}/
 * {@code fromDict} keep the Python snake_case keys and {@code LinkedHashMap} ordering, matching
 * the {@code AgentGroupState} serialization style; Jackson only enters at the persistence
 * boundary (deviation #2).</p>
 *
 * @since 0.1.1
 */
public class AgentState {
    private Map<String, Object> workflowStates = new LinkedHashMap<>();
    private TaskQueueState taskQueueState = new TaskQueueState(null, null, null, null, null, null);
    private ControllerState controllerState = new ControllerState();
    private Map<String, Object> controllerGlobalVariables = new LinkedHashMap<>();
    private double createdAt = System.currentTimeMillis() / 1000.0;

    /**
     * workflowStates.
     *
     * @return interrupted workflow snapshots (unique key → snapshot map)
     * @since 0.1.1
     */
    public Map<String, Object> getWorkflowStates() {
        return workflowStates;
    }

    /**
     * Sets workflowStates.
     *
     * @param workflowStates interrupted workflow snapshots
     * @since 0.1.1
     */
    public void setWorkflowStates(Map<String, Object> workflowStates) {
        this.workflowStates = workflowStates == null ? new LinkedHashMap<>() : workflowStates;
    }

    /**
     * taskQueueState.
     *
     * @return task queue state
     * @since 0.1.1
     */
    public TaskQueueState getTaskQueueState() {
        return taskQueueState;
    }

    /**
     * Sets taskQueueState.
     *
     * @param taskQueueState task queue state
     * @since 0.1.1
     */
    public void setTaskQueueState(TaskQueueState taskQueueState) {
        this.taskQueueState = taskQueueState == null
                ? new TaskQueueState(null, null, null, null, null, null) : taskQueueState;
    }

    /**
     * controllerState.
     *
     * @return controller state
     * @since 0.1.1
     */
    public ControllerState getControllerState() {
        return controllerState;
    }

    /**
     * Sets controllerState.
     *
     * @param controllerState controller state
     * @since 0.1.1
     */
    public void setControllerState(ControllerState controllerState) {
        this.controllerState = controllerState == null ? new ControllerState() : controllerState;
    }

    /**
     * controllerGlobalVariables.
     *
     * @return controller global variables
     * @since 0.1.1
     */
    public Map<String, Object> getControllerGlobalVariables() {
        return controllerGlobalVariables;
    }

    /**
     * Sets controllerGlobalVariables.
     *
     * @param controllerGlobalVariables controller global variables
     * @since 0.1.1
     */
    public void setControllerGlobalVariables(Map<String, Object> controllerGlobalVariables) {
        this.controllerGlobalVariables = controllerGlobalVariables == null
                ? new LinkedHashMap<>() : controllerGlobalVariables;
    }

    /**
     * createdAt.
     *
     * @return epoch seconds (Python {@code agent.py: created_at = time.time()})
     * @since 0.1.1
     */
    public double getCreatedAt() {
        return createdAt;
    }

    /**
     * Sets createdAt.
     *
     * @param createdAt epoch seconds
     * @since 0.1.1
     */
    public void setCreatedAt(double createdAt) {
        this.createdAt = createdAt;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("workflow_states", workflowStates == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(workflowStates));
        map.put("task_queue_state", taskQueueState == null ? null : taskQueueState.toDict());
        map.put("controller_state", controllerState == null ? null : controllerState.toDict());
        map.put("controller_global_variables", controllerGlobalVariables == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(controllerGlobalVariables));
        map.put("created_at", createdAt);
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized agent state, may be null
     * @return restored state (defaults when null)
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static AgentState fromDict(Map<String, Object> map) {
        AgentState state = new AgentState();
        if (map == null) {
            return state;
        }
        Object workflowStates = map.get("workflow_states");
        if (workflowStates instanceof Map<?, ?> wfMap) {
            state.workflowStates = new LinkedHashMap<>((Map<String, Object>) wfMap);
        }
        Object taskQueue = map.get("task_queue_state");
        if (taskQueue instanceof Map<?, ?> tqMap) {
            state.taskQueueState = TaskQueueState.fromDict((Map<String, Object>) tqMap);
        }
        Object controller = map.get("controller_state");
        if (controller instanceof Map<?, ?> ctrlMap) {
            state.controllerState = ControllerState.fromDict((Map<String, Object>) ctrlMap);
        }
        Object globalVars = map.get("controller_global_variables");
        if (globalVars instanceof Map<?, ?> gvMap) {
            state.controllerGlobalVariables = new LinkedHashMap<>((Map<String, Object>) gvMap);
        }
        Object createdAt = map.get("created_at");
        if (createdAt instanceof Number number) {
            state.createdAt = number.doubleValue();
        }
        return state;
    }
}
