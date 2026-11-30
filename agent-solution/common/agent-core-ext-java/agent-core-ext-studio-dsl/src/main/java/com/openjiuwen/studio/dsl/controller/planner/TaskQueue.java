/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskStatus;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.state.TaskQueueState;
import com.openjiuwen.studio.dsl.controller.state.TaskState;
import com.openjiuwen.studio.dsl.controller.state.WorkflowContextState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Task queue of the controller planner, mirroring the Python
 * {@code jiuwen/controller/task_planner/task_queue.py:TaskQueue}.
 *
 * <p>Key semantics carried over verbatim from the oracle:</p>
 * <ul>
 *   <li>{@link #addTask}: a pending/running/failed task with the same {@code workflow_id} is
 *       moved to the end of the pending queue (dedup re-queue, status preserved) instead of
 *       adding a new task; only completed tasks are skipped.</li>
 *   <li>{@link #getNextTask}: LIFO — pops the last pending task.</li>
 *   <li>{@link #getLatestIntent}: the pending task at the tail is the "interrupt stack" head
 *       used by intent detection.</li>
 * </ul>
 *
 * @since 0.1.1
 */
public class TaskQueue {
    private final List<Task> pendingTasks = new ArrayList<>();
    private final List<Task> runningTasks = new ArrayList<>();
    private final List<Task> completedTasks = new ArrayList<>();
    private final List<Task> failedTasks = new ArrayList<>();

    private final Map<String, Task> taskMaps = new LinkedHashMap<>();
    private final Map<String, TaskStatus> statusMaps = new LinkedHashMap<>();

    private final ContextManager contextManager;

    /**
     * Python {@code TaskQueue(context_manager)} parity.
     *
     * @param contextManager context manager, used to restore full workflow contexts
     * @since 0.1.1
     */
    public TaskQueue(ContextManager contextManager) {
        this.contextManager = contextManager;
    }

    /**
     * Python {@code add_task} parity — dedup re-queue by workflow id.
     *
     * @param task task to add
     * @since 0.1.1
     */
    public void addTask(Task task) {
        Optional<String> workflowId = task.getWorkflowContext() == null ? Optional.empty() : task.workflowId();
        if (workflowId.isPresent()) {
            Optional<Task> existingTask = findTaskByWorkflowId(workflowId.get());
            if (existingTask.isPresent()) {
                reQueueExistingTask(existingTask.get(), task);
                return;
            }
        }
        pendingTasks.add(task);
        taskMaps.put(task.getId(), task);
        statusMaps.put(task.getId(), TaskStatus.PENDING);
    }

    private Optional<Task> findTaskByWorkflowId(String workflowId) {
        for (Task existingTask : taskMaps.values()) {
            if (existingTask.getWorkflowContext() != null
                    && workflowId.equals(existingTask.workflowId().orElse(null))) {
                return Optional.of(existingTask);
            }
        }
        return Optional.empty();
    }

    private void reQueueExistingTask(Task existingTask, Task incomingTask) {
        TaskStatus existingStatus = statusMaps.get(existingTask.getId());
        if (existingStatus == TaskStatus.COMPLETED) {
            return;
        }
        if (existingStatus == TaskStatus.PENDING) {
            pendingTasks.remove(existingTask);
        } else if (existingStatus == TaskStatus.RUNNING) {
            runningTasks.remove(existingTask);
        } else if (existingStatus == TaskStatus.FAILED) {
            failedTasks.remove(existingTask);
        } else {
            completedTasks.remove(existingTask);
        }
        pendingTasks.add(existingTask);
        statusMaps.put(existingTask.getId(), TaskStatus.PENDING);
        // 重挂时刷新 query：入队的是同一 workflow 的新任务（携最新用户输入），旧任务
        // input_data 里的 query 已过期 — 中断恢复（USER_RESPONSE 注入）读的就是它。
        // （Python parity 缺失点：oracle 重挂旧任务不刷新 query，恢复会拿到上一轮输入。）
        if (existingTask.getInputData() != null && incomingTask != null
                && incomingTask.getInputData() != null
                && incomingTask.getInputData().get("query") != null) {
            existingTask.getInputData().put("query", incomingTask.getInputData().get("query"));
        }
    }

    /**
     * Python {@code get_latest_intent} parity — workflow name of the tail pending task.
     *
     * @return latest intent or empty
     * @since 0.1.1
     */
    public Optional<String> getLatestIntent() {
        if (!pendingTasks.isEmpty()) {
            Task pendingTask = pendingTasks.get(pendingTasks.size() - 1);
            // WORKFLOW_INTERRUPT 任务（plugin_param_miss 等）没有 workflowContext —
            // 只取有上下文的 workflow 任务，否则 NPE（W3）。
            if (pendingTask.isWorkflowTask() && pendingTask.getWorkflowContext() != null) {
                return Optional.of(pendingTask.getWorkflowContext().getWorkflowName());
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code get_next_task} parity — LIFO pop from the pending tail.
     *
     * @return next task or empty
     * @since 0.1.1
     */
    public Optional<Task> getNextTask() {
        if (pendingTasks.isEmpty()) {
            return Optional.empty();
        }
        Task task = pendingTasks.remove(pendingTasks.size() - 1);
        runningTasks.add(task);
        statusMaps.put(task.getId(), TaskStatus.RUNNING);
        return Optional.of(task);
    }

    /**
     * Python {@code is_pending_task_empty} parity.
     *
     * @return whether pending is empty
     * @since 0.1.1
     */
    public boolean isPendingTaskEmpty() {
        return pendingTasks.isEmpty();
    }

    /**
     * pendingTasks (live list, Python {@code pending_tasks} attribute parity).
     *
     * @return pending task list
     * @since 0.1.1
     */
    public List<Task> getPendingTasks() {
        return pendingTasks;
    }

    /**
     * Python {@code remove_current_task} parity — completes the earliest running task.
     *
     * @return whether a task was completed
     * @since 0.1.1
     */
    public boolean removeCurrentTask() {
        if (!runningTasks.isEmpty()) {
            Task completedTask = runningTasks.remove(0);
            completedTasks.add(completedTask);
            statusMaps.put(completedTask.getId(), TaskStatus.COMPLETED);
            return true;
        }
        return false;
    }

    /**
     * Python {@code mark_task_failed} parity — moves a task (running/pending/completed) to
     * failed, optionally setting its result to the error.
     *
     * @param taskId task id
     * @param error error, may be null
     * @return whether the task was marked failed
     * @since 0.1.1
     */
    public boolean markTaskFailed(String taskId, Object error) {
        if (!taskMaps.containsKey(taskId)) {
            return false;
        }
        TaskStatus status = statusMaps.get(taskId);
        if (status == TaskStatus.RUNNING) {
            return removeTaskById(runningTasks, taskId, error).isPresent();
        }
        if (status == TaskStatus.PENDING) {
            return removeTaskById(pendingTasks, taskId, error).isPresent();
        }
        if (status == TaskStatus.COMPLETED) {
            return removeTaskById(completedTasks, taskId, error).isPresent();
        }
        return false;
    }

    private Optional<Task> removeTaskById(List<Task> tasks, String taskId, Object error) {
        for (int i = 0; i < tasks.size(); i++) {
            Task task = tasks.get(i);
            if (taskId.equals(task.getId())) {
                Task failedTask = tasks.remove(i);
                if (error != null) {
                    failedTask.setResult(error);
                }
                failedTasks.add(failedTask);
                statusMaps.put(taskId, TaskStatus.FAILED);
                return Optional.of(failedTask);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code mark_task_completed} parity — moves a task from any state to completed.
     *
     * @param taskId task id
     * @return whether the task was marked completed
     * @since 0.1.1
     */
    public boolean markTaskCompleted(String taskId) {
        if (!taskMaps.containsKey(taskId)) {
            return false;
        }
        TaskStatus status = statusMaps.get(taskId);
        if (status == TaskStatus.COMPLETED) {
            return true;
        }
        Optional<Task> removedTask;
        if (status == TaskStatus.RUNNING) {
            removedTask = removeTaskById(runningTasks, taskId);
        } else if (status == TaskStatus.PENDING) {
            removedTask = removeTaskById(pendingTasks, taskId);
        } else if (status == TaskStatus.FAILED) {
            removedTask = removeTaskById(failedTasks, taskId);
        } else {
            removedTask = removeTaskById(completedTasks, taskId);
        }
        if (removedTask.isPresent()) {
            completedTasks.add(removedTask.get());
            statusMaps.put(taskId, TaskStatus.COMPLETED);
            return true;
        }
        return false;
    }

    private Optional<Task> removeTaskById(List<Task> tasks, String taskId) {
        for (int i = 0; i < tasks.size(); i++) {
            if (taskId.equals(tasks.get(i).getId())) {
                return Optional.of(tasks.remove(i));
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code mark_task_pending} parity — moves a task back to pending.
     *
     * @param taskId task id
     * @return whether the task was marked pending
     * @since 0.1.1
     */
    public boolean markTaskPending(String taskId) {
        if (!taskMaps.containsKey(taskId)) {
            return false;
        }
        TaskStatus status = statusMaps.get(taskId);
        if (status == TaskStatus.PENDING) {
            return true;
        }
        Optional<Task> removedTask;
        if (status == TaskStatus.RUNNING) {
            removedTask = removeTaskById(runningTasks, taskId);
        } else if (status == TaskStatus.COMPLETED) {
            removedTask = removeTaskById(completedTasks, taskId);
        } else if (status == TaskStatus.FAILED) {
            removedTask = removeTaskById(failedTasks, taskId);
        } else {
            removedTask = removeTaskById(pendingTasks, taskId);
        }
        if (removedTask.isPresent()) {
            pendingTasks.add(removedTask.get());
            statusMaps.put(taskId, TaskStatus.PENDING);
            return true;
        }
        return false;
    }

    /**
     * Python {@code mark_all_tasks_completed} parity.
     *
     * @return count of tasks marked completed
     * @since 0.1.1
     */
    public int markAllTasksCompleted() {
        int markedCount = 0;
        for (Task task : new ArrayList<>(pendingTasks)) {
            pendingTasks.remove(task);
            completedTasks.add(task);
            statusMaps.put(task.getId(), TaskStatus.COMPLETED);
            markedCount++;
        }
        for (Task task : new ArrayList<>(runningTasks)) {
            runningTasks.remove(task);
            completedTasks.add(task);
            statusMaps.put(task.getId(), TaskStatus.COMPLETED);
            markedCount++;
        }
        for (Task task : new ArrayList<>(failedTasks)) {
            failedTasks.remove(task);
            completedTasks.add(task);
            statusMaps.put(task.getId(), TaskStatus.COMPLETED);
            markedCount++;
        }
        return markedCount;
    }

    /**
     * Python {@code get_task_status} parity.
     *
     * @param taskId task id
     * @return task status, {@link TaskStatus#UNKNOWN} when unknown
     * @since 0.1.1
     */
    public TaskStatus getTaskStatus(String taskId) {
        return statusMaps.getOrDefault(taskId, TaskStatus.UNKNOWN);
    }

    /**
     * Python {@code get_task_result} parity.
     *
     * @param taskId task id
     * @return task result or empty
     * @since 0.1.1
     */
    public Optional<Object> getTaskResult(String taskId) {
        Task task = taskMaps.get(taskId);
        return task == null ? Optional.empty() : Optional.ofNullable(task.getResult());
    }

    /**
     * Python {@code clear_all_tasks} parity.
     *
     * @return count of cleared tasks
     * @since 0.1.1
     */
    public int clearAllTasks() {
        int clearedCount = taskMaps.size();
        pendingTasks.clear();
        runningTasks.clear();
        completedTasks.clear();
        failedTasks.clear();
        taskMaps.clear();
        statusMaps.clear();
        return clearedCount;
    }

    /**
     * Python {@code get_state} parity.
     *
     * @return task queue state snapshot
     * @since 0.1.1
     */
    public TaskQueueState getState() {
        Map<String, TaskState> taskMapsStates = new LinkedHashMap<>();
        for (Map.Entry<String, Task> entry : taskMaps.entrySet()) {
            taskMapsStates.put(entry.getKey(), entry.getValue().getState());
        }
        Map<String, String> statusMapsStr = new LinkedHashMap<>();
        for (Map.Entry<String, TaskStatus> entry : statusMaps.entrySet()) {
            statusMapsStr.put(entry.getKey(), entry.getValue().getValue());
        }
        return new TaskQueueState(
                toStates(pendingTasks),
                toStates(runningTasks),
                toStates(completedTasks),
                toStates(failedTasks),
                taskMapsStates,
                statusMapsStr);
    }

    /**
     * Python {@code load_state} parity — restores task lists and maps, re-attaching full
     * workflow contexts from the context manager.
     *
     * @param state task queue state snapshot
     * @since 0.1.1
     */
    public void loadState(TaskQueueState state) {
        if (state == null) {
            return;
        }
        restoreTaskList(pendingTasks, state.getPendingTasks());
        restoreTaskList(runningTasks, state.getRunningTasks());
        restoreTaskList(completedTasks, state.getCompletedTasks());
        restoreTaskList(failedTasks, state.getFailedTasks());

        taskMaps.clear();
        for (Map.Entry<String, TaskState> entry : state.getTaskMaps().entrySet()) {
            Optional<Task> existing = findTaskById(entry.getKey());
            if (existing.isPresent()) {
                taskMaps.put(entry.getKey(), existing.get());
            } else {
                Optional<Task> task = createTaskFromState(entry.getValue());
                if (task.isPresent()) {
                    taskMaps.put(entry.getKey(), task.get());
                }
            }
        }

        statusMaps.clear();
        for (Map.Entry<String, String> entry : state.getStatusMaps().entrySet()) {
            statusMaps.put(entry.getKey(), TaskStatus.fromString(entry.getValue()));
        }
    }

    private void restoreTaskList(List<Task> target, List<TaskState> taskStates) {
        target.clear();
        if (taskStates == null) {
            return;
        }
        for (TaskState taskState : taskStates) {
            Optional<Task> task = createTaskFromState(taskState);
            if (task.isPresent()) {
                target.add(task.get());
            }
        }
    }

    private Optional<Task> createTaskFromState(TaskState taskState) {
        if (taskState == null) {
            return Optional.empty();
        }
        WorkflowContextState wfState = taskState.getWorkflowContext();
        com.openjiuwen.studio.dsl.controller.context.WorkflowContext workflowContext = null;
        if (wfState != null && contextManager != null) {
            workflowContext = contextManager.getWorkflowContextById(
                    wfState.getWorkflowId(), wfState.resolveType());
            if (workflowContext != null && wfState.getStatus() != null) {
                workflowContext.setStatus(
                        com.openjiuwen.studio.dsl.controller.context.WorkflowStatus
                                .fromString(wfState.getStatus()));
            }
        }
        try {
            return Optional.of(new Task(
                    TaskType.fromString(taskState.getTaskType()),
                    taskState.getInputData(),
                    workflowContext,
                    taskState.getId(),
                    taskState.getStatus(),
                    taskState.getResult(),
                    taskState.getError(),
                    com.openjiuwen.studio.dsl.controller.common.TaskSubType
                            .fromString(taskState.getSubTaskType()),
                    true));
        } catch (IllegalArgumentException e) {
            // invalid task type / missing workflow context for a workflow task — skip
            return Optional.empty();
        }
    }

    private Optional<Task> findTaskById(String taskId) {
        for (Task task : pendingTasks) {
            if (taskId.equals(task.getId())) {
                return Optional.of(task);
            }
        }
        for (Task task : runningTasks) {
            if (taskId.equals(task.getId())) {
                return Optional.of(task);
            }
        }
        for (Task task : completedTasks) {
            if (taskId.equals(task.getId())) {
                return Optional.of(task);
            }
        }
        for (Task task : failedTasks) {
            if (taskId.equals(task.getId())) {
                return Optional.of(task);
            }
        }
        return Optional.empty();
    }

    private static List<TaskState> toStates(List<Task> tasks) {
        List<TaskState> states = new ArrayList<>();
        for (Task task : tasks) {
            states.add(task.getState());
        }
        return states;
    }
}
