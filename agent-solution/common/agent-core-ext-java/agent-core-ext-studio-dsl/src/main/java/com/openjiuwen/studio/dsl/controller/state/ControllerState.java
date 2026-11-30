/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.state;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Controller planner state, mirroring the Python
 * {@code jiuwen/controller/task_planner/planners/controller_planner.py:ControllerState} dataclass.
 *
 * <p>This is the {@code controller_state} carried by {@code AgentState} (Python
 * {@code agent.py:AgentState.controller_state}); the plan-execute variant is out of scope for
 * this Controller-only slice.</p>
 *
 * @since 0.1.1
 */
public class ControllerState {
    private int currentWorkflowIndex;
    private boolean startWorkflowExecuted;
    private boolean startWorkflowCompleted;
    private boolean endWorkflowExecuted;
    private boolean endWorkflowCompleted;
    private int globalIterationCount;
    private Set<String> processedWorkflowNames = new LinkedHashSet<>();
    private boolean taskEnd;
    private String taskId = "";

    /**
     * currentWorkflowIndex.
     *
     * @return current workflow index
     * @since 0.1.1
     */
    public int getCurrentWorkflowIndex() {
        return currentWorkflowIndex;
    }

    /**
     * Sets currentWorkflowIndex.
     *
     * @param currentWorkflowIndex current workflow index
     * @since 0.1.1
     */
    public void setCurrentWorkflowIndex(int currentWorkflowIndex) {
        this.currentWorkflowIndex = currentWorkflowIndex;
    }

    /**
     * startWorkflowExecuted.
     *
     * @return whether the start workflow ran
     * @since 0.1.1
     */
    public boolean isStartWorkflowExecuted() {
        return startWorkflowExecuted;
    }

    /**
     * Sets startWorkflowExecuted.
     *
     * @param startWorkflowExecuted whether the start workflow ran
     * @since 0.1.1
     */
    public void setStartWorkflowExecuted(boolean startWorkflowExecuted) {
        this.startWorkflowExecuted = startWorkflowExecuted;
    }

    /**
     * startWorkflowCompleted.
     *
     * @return whether the start workflow completed
     * @since 0.1.1
     */
    public boolean isStartWorkflowCompleted() {
        return startWorkflowCompleted;
    }

    /**
     * Sets startWorkflowCompleted.
     *
     * @param startWorkflowCompleted whether the start workflow completed
     * @since 0.1.1
     */
    public void setStartWorkflowCompleted(boolean startWorkflowCompleted) {
        this.startWorkflowCompleted = startWorkflowCompleted;
    }

    /**
     * endWorkflowExecuted.
     *
     * @return whether the end workflow ran
     * @since 0.1.1
     */
    public boolean isEndWorkflowExecuted() {
        return endWorkflowExecuted;
    }

    /**
     * Sets endWorkflowExecuted.
     *
     * @param endWorkflowExecuted whether the end workflow ran
     * @since 0.1.1
     */
    public void setEndWorkflowExecuted(boolean endWorkflowExecuted) {
        this.endWorkflowExecuted = endWorkflowExecuted;
    }

    /**
     * endWorkflowCompleted.
     *
     * @return whether the end workflow completed
     * @since 0.1.1
     */
    public boolean isEndWorkflowCompleted() {
        return endWorkflowCompleted;
    }

    /**
     * Sets endWorkflowCompleted.
     *
     * @param endWorkflowCompleted whether the end workflow completed
     * @since 0.1.1
     */
    public void setEndWorkflowCompleted(boolean endWorkflowCompleted) {
        this.endWorkflowCompleted = endWorkflowCompleted;
    }

    /**
     * globalIterationCount.
     *
     * @return global iteration count
     * @since 0.1.1
     */
    public int getGlobalIterationCount() {
        return globalIterationCount;
    }

    /**
     * Sets globalIterationCount.
     *
     * @param globalIterationCount global iteration count
     * @since 0.1.1
     */
    public void setGlobalIterationCount(int globalIterationCount) {
        this.globalIterationCount = globalIterationCount;
    }

    /**
     * processedWorkflowNames.
     *
     * @return processed workflow names
     * @since 0.1.1
     */
    public Set<String> getProcessedWorkflowNames() {
        return processedWorkflowNames;
    }

    /**
     * Sets processedWorkflowNames.
     *
     * @param processedWorkflowNames processed workflow names
     * @since 0.1.1
     */
    public void setProcessedWorkflowNames(Set<String> processedWorkflowNames) {
        this.processedWorkflowNames = processedWorkflowNames == null
                ? new LinkedHashSet<>() : processedWorkflowNames;
    }

    /**
     * taskEnd.
     *
     * @return whether the task ended
     * @since 0.1.1
     */
    public boolean isTaskEnd() {
        return taskEnd;
    }

    /**
     * Sets taskEnd.
     *
     * @param taskEnd whether the task ended
     * @since 0.1.1
     */
    public void setTaskEnd(boolean taskEnd) {
        this.taskEnd = taskEnd;
    }

    /**
     * taskId.
     *
     * @return task id
     * @since 0.1.1
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * Sets taskId.
     *
     * @param taskId task id
     * @since 0.1.1
     */
    public void setTaskId(String taskId) {
        this.taskId = taskId == null ? "" : taskId;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("current_workflow_index", currentWorkflowIndex);
        map.put("start_workflow_executed", startWorkflowExecuted);
        map.put("start_workflow_completed", startWorkflowCompleted);
        map.put("end_workflow_executed", endWorkflowExecuted);
        map.put("end_workflow_completed", endWorkflowCompleted);
        map.put("global_iteration_count", globalIterationCount);
        map.put("processed_workflow_names", new LinkedHashSet<>(processedWorkflowNames));
        map.put("task_end", taskEnd);
        map.put("task_id", taskId);
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized state, may be null
     * @return restored state (defaults when null)
     * @since 0.1.1
     */
    public static ControllerState fromDict(Map<String, Object> map) {
        ControllerState state = new ControllerState();
        if (map == null) {
            return state;
        }
        state.currentWorkflowIndex = asInt(map.get("current_workflow_index"));
        state.startWorkflowExecuted = asBool(map.get("start_workflow_executed"));
        state.startWorkflowCompleted = asBool(map.get("start_workflow_completed"));
        state.endWorkflowExecuted = asBool(map.get("end_workflow_executed"));
        state.endWorkflowCompleted = asBool(map.get("end_workflow_completed"));
        state.globalIterationCount = asInt(map.get("global_iteration_count"));
        Object processed = map.get("processed_workflow_names");
        if (processed instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                state.processedWorkflowNames.add(String.valueOf(item));
            }
        }
        state.taskEnd = asBool(map.get("task_end"));
        Object taskId = map.get("task_id");
        state.taskId = taskId == null ? "" : String.valueOf(taskId);
        return state;
    }

    private static int asInt(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static boolean asBool(Object value) {
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value));
    }
}
