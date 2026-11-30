/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskStatus;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.state.TaskQueueState;
import com.openjiuwen.studio.dsl.controller.state.TaskState;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * {@link TaskQueue} semantics against the Python oracle
 * {@code task_planner/task_queue.py}: LIFO pop, workflow-id dedup re-queue, status transitions
 * and the state round trip.
 *
 * @since 0.1.1
 */
class TaskQueueTest {
    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        return config;
    }

    private static ControllerConfig controllerConfigWithGeneral(String... names) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        for (String name : names) {
            config.getWorkflows().add(workflow(name));
        }
        return config;
    }

    private static Task workflowTask(ContextManager contextManager, String name) {
        com.openjiuwen.studio.dsl.controller.context.WorkflowContext wf =
                contextManager.getWorkflowContextById("wf-" + name, WorkflowType.GENERAL);
        Map<String, Object> inputData = Map.of("query", "q");
        return new Task(TaskType.WORKFLOW_START, inputData, wf, null, null, null, null,
                com.openjiuwen.studio.dsl.controller.common.TaskSubType.STARTED_FROM_CONTROLLER, false);
    }

    @Test
    void popsLifoFromPendingTail() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a", "b"));
        TaskQueue queue = new TaskQueue(cm);
        queue.addTask(workflowTask(cm, "a"));
        queue.addTask(workflowTask(cm, "b"));

        Task first = queue.getNextTask().orElseThrow();
        Task second = queue.getNextTask().orElseThrow();

        assertThat(first.workflowId()).contains("wf-b");
        assertThat(second.workflowId()).contains("wf-a");
        assertThat(queue.isPendingTaskEmpty()).isTrue();
        assertThat(queue.getTaskStatus(first.getId())).isEqualTo(TaskStatus.RUNNING);
    }

    @Test
    void addTaskDedupRequeuesSameWorkflowIdToTail() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a", "b"));
        TaskQueue queue = new TaskQueue(cm);
        queue.addTask(workflowTask(cm, "a"));
        queue.addTask(workflowTask(cm, "b"));
        // re-add a — the pending "a" task must move to the tail, not duplicate
        queue.addTask(workflowTask(cm, "a"));

        assertThat(queue.getLatestIntent()).contains("a");
        assertThat(queue.getNextTask().orElseThrow().workflowId().orElseThrow()).isEqualTo("wf-a");
        assertThat(queue.getNextTask().orElseThrow().workflowId().orElseThrow()).isEqualTo("wf-b");
        assertThat(queue.getNextTask()).isEmpty();
    }

    @Test
    void getLatestIntentReadsPendingTailWorkflowName() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a", "b"));
        TaskQueue queue = new TaskQueue(cm);
        assertThat(queue.getLatestIntent()).isEmpty();

        queue.addTask(workflowTask(cm, "a"));
        queue.addTask(workflowTask(cm, "b"));
        assertThat(queue.getLatestIntent()).contains("b");
    }

    @Test
    void markTaskCompletedMovesFromRunningToCompleted() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a"));
        TaskQueue queue = new TaskQueue(cm);
        Task task = workflowTask(cm, "a");
        queue.addTask(task);
        queue.getNextTask();

        assertThat(queue.markTaskCompleted(task.getId())).isTrue();
        assertThat(queue.getTaskStatus(task.getId())).isEqualTo(TaskStatus.COMPLETED);
        assertThat(queue.markTaskCompleted(task.getId())).isTrue(); // idempotent
    }

    @Test
    void markTaskFailedMovesFromPendingWithError() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a"));
        TaskQueue queue = new TaskQueue(cm);
        Task task = workflowTask(cm, "a");
        queue.addTask(task);

        assertThat(queue.markTaskFailed(task.getId(), "boom")).isTrue();
        assertThat(queue.getTaskStatus(task.getId())).isEqualTo(TaskStatus.FAILED);
        assertThat(queue.getTaskResult(task.getId()).orElseThrow()).isEqualTo("boom");
    }

    @Test
    void markAllTasksCompletedCompletesEveryBucket() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a", "b"));
        TaskQueue queue = new TaskQueue(cm);
        Task pendingA = workflowTask(cm, "a");
        Task pendingB = workflowTask(cm, "b");
        queue.addTask(pendingA);
        queue.addTask(pendingB);
        Task running = queue.getNextTask().orElseThrow();

        int marked = queue.markAllTasksCompleted();

        assertThat(marked).isEqualTo(2);
        assertThat(queue.getTaskStatus(running.getId())).isEqualTo(TaskStatus.COMPLETED);
        assertThat(queue.getTaskStatus(pendingA.getId())).isEqualTo(TaskStatus.COMPLETED);
    }

    @Test
    void stateRoundTripRestoresLifoQueue() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a", "b"));
        TaskQueue queue = new TaskQueue(cm);
        queue.addTask(workflowTask(cm, "a"));
        queue.addTask(workflowTask(cm, "b"));

        TaskQueueState state = queue.getState();
        TaskQueue restored = new TaskQueue(cm);
        restored.loadState(state);

        assertThat(restored.getNextTask().orElseThrow().workflowId().orElseThrow()).isEqualTo("wf-b");
        assertThat(restored.getNextTask().orElseThrow().workflowId().orElseThrow()).isEqualTo("wf-a");
        assertThat(restored.isPendingTaskEmpty()).isTrue();

        // task maps carry the restored flag
        TaskState firstState = state.getTaskMaps().values().iterator().next();
        assertThat(firstState.isRestored()).isFalse();
    }

    @Test
    void unknownTaskStatusReturnsUnknownNotPending() {
        TaskQueue queue = new TaskQueue(new ContextManager(null));
        assertThat(queue.getTaskStatus("不存在")).isEqualTo(TaskStatus.UNKNOWN);
        // fromString keeps its PENDING default — it serves deserialization tolerance, not lookups
        assertThat(TaskStatus.fromString("unknown")).isEqualTo(TaskStatus.UNKNOWN);
        assertThat(TaskStatus.fromString("no-such-status")).isEqualTo(TaskStatus.PENDING);
    }

    @Test
    void unknownTaskStatusDefaultsToUnknown() {
        ContextManager cm = new ContextManager(controllerConfigWithGeneral("a"));
        TaskQueue queue = new TaskQueue(cm);
        assertThat(queue.getTaskStatus("ghost")).isEqualTo(TaskStatus.UNKNOWN);
        assertThat(queue.markTaskCompleted("ghost")).isFalse();
        assertThat(queue.markTaskPending("ghost")).isFalse();
        assertThat(queue.markTaskFailed("ghost", null)).isFalse();
    }
}
