/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.state;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Task queue state snapshot, mirroring the Python
 * {@code jiuwen/controller/common/state.py:TaskQueueState} dataclass (also duplicated in
 * {@code task_queue.py:TaskQueueState}).
 *
 * @since 0.1.1
 */
public class TaskQueueState {
    private List<TaskState> pendingTasks;
    private List<TaskState> runningTasks;
    private List<TaskState> completedTasks;
    private List<TaskState> failedTasks;
    private Map<String, TaskState> taskMaps;
    private Map<String, String> statusMaps; // TaskStatus enum string values

    /**
     * Field parity with the Python dataclass.
     *
     * @param pendingTasks pending task states
     * @param runningTasks running task states
     * @param completedTasks completed task states
     * @param failedTasks failed task states
     * @param taskMaps task id → task state
     * @param statusMaps task id → status string
     * @since 0.1.1
     */
    public TaskQueueState(List<TaskState> pendingTasks, List<TaskState> runningTasks,
            List<TaskState> completedTasks, List<TaskState> failedTasks,
            Map<String, TaskState> taskMaps, Map<String, String> statusMaps) {
        this.pendingTasks = pendingTasks == null ? new ArrayList<>() : pendingTasks;
        this.runningTasks = runningTasks == null ? new ArrayList<>() : runningTasks;
        this.completedTasks = completedTasks == null ? new ArrayList<>() : completedTasks;
        this.failedTasks = failedTasks == null ? new ArrayList<>() : failedTasks;
        this.taskMaps = taskMaps == null ? new LinkedHashMap<>() : taskMaps;
        this.statusMaps = statusMaps == null ? new LinkedHashMap<>() : statusMaps;
    }

    /**
     * pendingTasks.
     *
     * @return pending task states
     * @since 0.1.1
     */
    public List<TaskState> getPendingTasks() {
        return pendingTasks;
    }

    /**
     * runningTasks.
     *
     * @return running task states
     * @since 0.1.1
     */
    public List<TaskState> getRunningTasks() {
        return runningTasks;
    }

    /**
     * completedTasks.
     *
     * @return completed task states
     * @since 0.1.1
     */
    public List<TaskState> getCompletedTasks() {
        return completedTasks;
    }

    /**
     * failedTasks.
     *
     * @return failed task states
     * @since 0.1.1
     */
    public List<TaskState> getFailedTasks() {
        return failedTasks;
    }

    /**
     * taskMaps.
     *
     * @return task id → task state
     * @since 0.1.1
     */
    public Map<String, TaskState> getTaskMaps() {
        return taskMaps;
    }

    /**
     * statusMaps.
     *
     * @return task id → status string
     * @since 0.1.1
     */
    public Map<String, String> getStatusMaps() {
        return statusMaps;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("pending_tasks", toListDicts(pendingTasks));
        map.put("running_tasks", toListDicts(runningTasks));
        map.put("completed_tasks", toListDicts(completedTasks));
        map.put("failed_tasks", toListDicts(failedTasks));
        Map<String, Object> taskMapsDict = new LinkedHashMap<>();
        for (Map.Entry<String, TaskState> entry : taskMaps.entrySet()) {
            taskMapsDict.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().toDict());
        }
        map.put("task_maps", taskMapsDict);
        map.put("status_maps", new LinkedHashMap<>(statusMaps));
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized map, may be null
     * @return restored state (defaults when null)
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static TaskQueueState fromDict(Map<String, Object> map) {
        if (map == null) {
            return new TaskQueueState(null, null, null, null, null, null);
        }
        List<TaskState> pending = toTaskStates(map.get("pending_tasks"));
        List<TaskState> running = toTaskStates(map.get("running_tasks"));
        List<TaskState> completed = toTaskStates(map.get("completed_tasks"));
        List<TaskState> failed = toTaskStates(map.get("failed_tasks"));
        Map<String, TaskState> taskMaps = new LinkedHashMap<>();
        Object rawTaskMaps = map.get("task_maps");
        if (rawTaskMaps instanceof Map<?, ?> taskMap) {
            restoreTaskMapEntries(taskMaps, taskMap);
        }
        Map<String, String> statusMaps = new LinkedHashMap<>();
        Object rawStatusMaps = map.get("status_maps");
        if (rawStatusMaps instanceof Map<?, ?> statusMap) {
            for (Map.Entry<?, ?> entry : statusMap.entrySet()) {
                statusMaps.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return new TaskQueueState(pending, running, completed, failed, taskMaps, statusMaps);
    }

    private static void restoreTaskMapEntries(Map<String, TaskState> taskMaps, Map<?, ?> taskMap) {
        for (Map.Entry<?, ?> entry : taskMap.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> stateMap)) {
                continue;
            }
            Optional<TaskState> taskState = TaskState.fromDict((Map<String, Object>) stateMap);
            taskState.ifPresent(state -> taskMaps.put(String.valueOf(entry.getKey()), state));
        }
    }

    private static List<Map<String, Object>> toListDicts(List<TaskState> states) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (TaskState state : states) {
            result.add(state == null ? null : state.toDict());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<TaskState> toTaskStates(Object raw) {
        List<TaskState> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    TaskState.fromDict((Map<String, Object>) map).ifPresent(result::add);
                }
            }
        }
        return result;
    }
}
