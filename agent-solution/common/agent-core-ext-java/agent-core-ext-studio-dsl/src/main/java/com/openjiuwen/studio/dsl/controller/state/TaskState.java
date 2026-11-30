/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.state;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Task state snapshot used by {@code TaskQueue.getState()}, mirroring the Python
 * {@code jiuwen/controller/common/state.py:TaskState} dataclass.
 *
 * @since 0.1.1
 */
public class TaskState {
    private String id;
    private String taskType; // enum string value
    private String subTaskType; // enum string value
    private Map<String, Object> inputData;
    private String status;
    private double createdAt;
    private Object result;
    private Object error;
    private boolean restored;
    private WorkflowContextState workflowContext;

    /**
     * Field parity with the Python dataclass.
     *
     * @param id task id
     * @param taskType task type string value
     * @param subTaskType sub task type string value
     * @param inputData filtered input data
     * @param status status string
     * @param createdAt epoch seconds (Python {@code state.py: created_at: float})
     * @param result result, may be null
     * @param error error, may be null
     * @param restored restored flag
     * @param workflowContext workflow context snapshot, may be null
     * @since 0.1.1
     */
    public TaskState(String id, String taskType, String subTaskType, Map<String, Object> inputData,
            String status, double createdAt, Object result, Object error, boolean restored,
            WorkflowContextState workflowContext) {
        this.id = id;
        this.taskType = taskType;
        this.subTaskType = subTaskType;
        this.inputData = inputData;
        this.status = status;
        this.createdAt = createdAt;
        this.result = result;
        this.error = error;
        this.restored = restored;
        this.workflowContext = workflowContext;
    }

    /**
     * id.
     *
     * @return task id
     * @since 0.1.1
     */
    public String getId() {
        return id;
    }

    /**
     * taskType.
     *
     * @return task type string value
     * @since 0.1.1
     */
    public String getTaskType() {
        return taskType;
    }

    /**
     * subTaskType.
     *
     * @return sub task type string value
     * @since 0.1.1
     */
    public String getSubTaskType() {
        return subTaskType;
    }

    /**
     * inputData.
     *
     * @return filtered input data
     * @since 0.1.1
     */
    public Map<String, Object> getInputData() {
        return inputData;
    }

    /**
     * status.
     *
     * @return status string
     * @since 0.1.1
     */
    public String getStatus() {
        return status;
    }

    /**
     * createdAt.
     *
     * @return epoch seconds
     * @since 0.1.1
     */
    public double getCreatedAt() {
        return createdAt;
    }

    /**
     * result.
     *
     * @return result, may be null
     * @since 0.1.1
     */
    public Object getResult() {
        return result;
    }

    /**
     * error.
     *
     * @return error, may be null
     * @since 0.1.1
     */
    public Object getError() {
        return error;
    }

    /**
     * restored.
     *
     * @return restored flag
     * @since 0.1.1
     */
    public boolean isRestored() {
        return restored;
    }

    /**
     * workflowContext.
     *
     * @return workflow context snapshot, may be null
     * @since 0.1.1
     */
    public WorkflowContextState getWorkflowContext() {
        return workflowContext;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("task_type", taskType);
        map.put("sub_task_type", subTaskType);
        map.put("input_data", inputData);
        map.put("status", status);
        map.put("created_at", createdAt);
        map.put("result", result);
        map.put("error", error);
        map.put("is_restored", restored);
        map.put("workflow_context", workflowContext == null ? null : workflowContext.toDict());
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized map, may be null
     * @return restored state or empty
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Optional<TaskState> fromDict(Map<String, Object> map) {
        if (map == null) {
            return Optional.empty();
        }
        Map<String, Object> inputData = map.get("input_data") instanceof Map<?, ?> data
                ? (Map<String, Object>) data : null;
        Map<String, Object> wfMap = map.get("workflow_context") instanceof Map<?, ?> wf
                ? (Map<String, Object>) wf : null;
        Object createdAt = map.get("created_at");
        return Optional.of(new TaskState(
                str(map.get("id")).orElse(null),
                str(map.get("task_type")).orElse(null),
                str(map.get("sub_task_type")).orElse(null),
                inputData,
                str(map.get("status")).orElse(null),
                createdAt instanceof Number number ? number.doubleValue() : 0.0,
                map.get("result"),
                map.get("error"),
                Boolean.TRUE.equals(map.get("is_restored")),
                WorkflowContextState.fromDict(wfMap).orElse(null)));
    }

    private static Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }
}
