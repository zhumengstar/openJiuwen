/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.state.TaskState;
import com.openjiuwen.studio.dsl.controller.state.WorkflowContextState;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Task dispatched by the controller, mirroring the Python
 * {@code jiuwen/controller/common/task.py:Task} dataclass.
 *
 * <p>Workflow-related tasks must carry a {@link WorkflowContext} (Python
 * {@code __post_init__} validation). {@code toState} produces the slim
 * {@code TaskState} snapshot used by {@code TaskQueue.getState()}.</p>
 *
 * @since 0.1.1
 */
public class Task {
    private TaskType taskType;
    private Map<String, Object> inputData = new LinkedHashMap<>();
    private WorkflowContext workflowContext;
    private String id;
    private String status = "pending";
    private double createdAt;
    private Object result;
    private Object error;
    private TaskSubType subTaskType = TaskSubType.NONE;
    private boolean restored;

    /**
     * Python {@code Task(task_type, input_data, workflow_context, id, status, created_at,
     * result, error, sub_task_type, is_restored)} parity.
     *
     * @param taskType task type
     * @param inputData input data map, may be null
     * @param workflowContext workflow context, required for workflow tasks
     * @param id task id, generated when null
     * @param status status string, defaults to {@code "pending"}
     * @param result result, may be null
     * @param error error, may be null
     * @param subTaskType sub task type
     * @param restored restored flag
     * @since 0.1.1
     */
    public Task(TaskType taskType, Map<String, Object> inputData, WorkflowContext workflowContext, String id,
            String status, Object result, Object error, TaskSubType subTaskType, boolean restored) {
        this.taskType = taskType;
        if (inputData != null) {
            this.inputData = new LinkedHashMap<>(inputData);
        }
        this.workflowContext = workflowContext;
        this.id = id == null ? generateId() : id;
        this.status = status == null ? "pending" : status;
        this.createdAt = System.currentTimeMillis() / 1000.0;
        this.result = result;
        this.error = error;
        this.subTaskType = subTaskType == null ? TaskSubType.NONE : subTaskType;
        this.restored = restored;
        if (requiresWorkflowContext(taskType) && workflowContext == null) {
            throw new IllegalArgumentException(
                    "Workflow related task must have workflow_context: " + taskType);
        }
    }

    /**
     * Convenience constructor for non-workflow tasks.
     *
     * @param taskType task type
     * @param inputData input data map, may be null
     * @since 0.1.1
     */
    public Task(TaskType taskType, Map<String, Object> inputData) {
        this(taskType, inputData, null, null, null, null, null, TaskSubType.NONE, false);
    }

    /**
     * Deviation: Python's {@code __post_init__} validates every workflow task (including
     * WORKFLOW_INTERRUPT) to carry a workflow context, but the interrupt-ask tasks built by
     * {@code RuleModule.create_plugin_param_miss_task} etc. pass {@code workflow_id=...} (not a
     * Task field → TypeError) and no context — the oracle path is broken twice. This port fixes
     * the defect (deviation #5): only START/RESUME/COMPLETION tasks require a context;
     * WORKFLOW_INTERRUPT ask-user tasks legitimately travel without one.
     *
     * @param taskType task type
     * @return whether the task requires a workflow context
     * @since 0.1.1
     */
    private static boolean requiresWorkflowContext(TaskType taskType) {
        return taskType == TaskType.WORKFLOW_START
                || taskType == TaskType.WORKFLOW_RESUME
                || taskType == TaskType.WORKFLOW_COMPLETION;
    }

    /**
     * workflowId.
     *
     * @return workflow id from the workflow context, or empty
     * @since 0.1.1
     */
    public Optional<String> workflowId() {
        return workflowContext == null ? Optional.empty() : Optional.of(workflowContext.getWorkflowId());
    }

    /**
     * Python {@code Task.generate_id} parity.
     *
     * @return a fresh UUID string
     * @since 0.1.1
     */
    public static String generateId() {
        return UUID.randomUUID().toString();
    }

    /**
     * Python {@code is_workflow_task} parity.
     *
     * @return whether the task is workflow-related
     * @since 0.1.1
     */
    public boolean isWorkflowTask() {
        return taskType == TaskType.WORKFLOW_START
                || taskType == TaskType.WORKFLOW_INTERRUPT
                || taskType == TaskType.WORKFLOW_RESUME
                || taskType == TaskType.WORKFLOW_COMPLETION;
    }

    /**
     * taskType.
     *
     * @return task type
     * @since 0.1.1
     */
    public TaskType getTaskType() {
        return taskType;
    }

    /**
     * Sets taskType.
     *
     * @param taskType task type
     * @since 0.1.1
     */
    public void setTaskType(TaskType taskType) {
        this.taskType = taskType;
    }

    /**
     * inputData.
     *
     * @return input data map (live)
     * @since 0.1.1
     */
    public Map<String, Object> getInputData() {
        return inputData;
    }

    /**
     * Sets inputData.
     *
     * @param inputData input data map
     * @since 0.1.1
     */
    public void setInputData(Map<String, Object> inputData) {
        this.inputData = inputData == null ? new LinkedHashMap<>() : inputData;
    }

    /**
     * workflowContext.
     *
     * @return workflow context, may be null
     * @since 0.1.1
     */
    public WorkflowContext getWorkflowContext() {
        return workflowContext;
    }

    /**
     * Sets workflowContext.
     *
     * @param workflowContext workflow context, may be null
     * @since 0.1.1
     */
    public void setWorkflowContext(WorkflowContext workflowContext) {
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
     * Sets id.
     *
     * @param id task id
     * @since 0.1.1
     */
    public void setId(String id) {
        this.id = id;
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
     * Sets status.
     *
     * @param status status string
     * @since 0.1.1
     */
    public void setStatus(String status) {
        this.status = status;
    }

    /**
     * createdAt.
     *
     * @return epoch seconds (Python {@code task.py: created_at = time.time()})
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
     * result.
     *
     * @return result, may be null
     * @since 0.1.1
     */
    public Object getResult() {
        return result;
    }

    /**
     * Sets result.
     *
     * @param result result, may be null
     * @since 0.1.1
     */
    public void setResult(Object result) {
        this.result = result;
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
     * Sets error.
     *
     * @param error error, may be null
     * @since 0.1.1
     */
    public void setError(Object error) {
        this.error = error;
    }

    /**
     * subTaskType.
     *
     * @return sub task type
     * @since 0.1.1
     */
    public TaskSubType getSubTaskType() {
        return subTaskType;
    }

    /**
     * Sets subTaskType.
     *
     * @param subTaskType sub task type
     * @since 0.1.1
     */
    public void setSubTaskType(TaskSubType subTaskType) {
        this.subTaskType = subTaskType == null ? TaskSubType.NONE : subTaskType;
    }

    /**
     * restored.
     *
     * @return whether this task was restored from state
     * @since 0.1.1
     */
    public boolean isRestored() {
        return restored;
    }

    /**
     * Sets restored.
     *
     * @param restored restored flag
     * @since 0.1.1
     */
    public void setRestored(boolean restored) {
        this.restored = restored;
    }

    /**
     * Python {@code get_state} parity — filters {@code trace_handlers} out of input data and
     * carries a slim workflow context snapshot.
     *
     * @return task state snapshot
     * @since 0.1.1
     */
    public TaskState getState() {
        return new TaskState(id, taskType.getValue(), subTaskType.getValue(),
                filterInputData(inputData), status, createdAt, result, error, restored,
                workflowContext == null ? null
                        : WorkflowContextState.fromWorkflowContext(workflowContext));
    }

    /**
     * Python {@code filter_input_data} parity — drops {@code trace_handlers} from nested
     * {@code runtime_data}.
     *
     * @param inputData input data
     * @return filtered copy
     * @since 0.1.1
     */
    public static Map<String, Object> filterInputData(Map<String, Object> inputData) {
        if (inputData == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : inputData.entrySet()) {
            if ("runtime_data".equals(entry.getKey()) && entry.getValue() instanceof Map<?, ?> runtimeData) {
                filtered.put(entry.getKey(), filterRuntimeData(runtimeData));
            } else {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        return filtered;
    }

    private static Map<String, Object> filterRuntimeData(Map<?, ?> runtimeData) {
        Map<String, Object> filteredRuntime = new LinkedHashMap<>();
        for (Map.Entry<?, ?> inner : runtimeData.entrySet()) {
            if (!"trace_handlers".equals(String.valueOf(inner.getKey()))) {
                filteredRuntime.put(String.valueOf(inner.getKey()), inner.getValue());
            }
        }
        return filteredRuntime;
    }
}
