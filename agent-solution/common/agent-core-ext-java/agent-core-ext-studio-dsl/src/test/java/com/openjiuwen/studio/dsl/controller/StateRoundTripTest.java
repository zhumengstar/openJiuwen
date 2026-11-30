/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.controller.state.AgentState;
import com.openjiuwen.studio.dsl.controller.state.TaskState;
import com.openjiuwen.studio.dsl.controller.state.WorkflowContextState;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link AgentState} round trip through the controller agent — an interrupted workflow
 * checkpoint, a queued task and controller flags must survive
 * {@code getState → toDict → fromDict → loadState} exactly like the Python
 * {@code agent.py:Agent.get_state/load_state} + {@code TaskQueue} state paths.
 *
 * @since 0.1.1
 */
class StateRoundTripTest {
    /**
     * 小数 created_at(1.75e9 + 0.25 = 1750000000.25):整数值无法区分 {@code doubleValue()} 与
     * {@code longValue()},故该用例必须用小数;用 BigDecimal 精确构造,避免浮点加法(G.TYP.04)。
     */
    private static final double FRACTIONAL_CREATED_AT =
            new BigDecimal("1.75e9").add(new BigDecimal("0.25")).doubleValue();

    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        config.setActionAfterCompletion(ActionAfterCompletionType.WAITING_USER_INPUT);
        return config;
    }

    private static ControllerConfig config() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        config.getWorkflows().add(workflow("a"));
        config.setStartWorkflow(workflow("start"));
        return config;
    }

    private static IntentDetectionLlmDetector.ModelInvoker llm() {
        return messages -> "{\"class\": \"分类1\", \"reason\": \"x\"}";
    }

    private static final class NoopExecutor implements ControllerWorkflowExecutor {
        @Override
        public WorkflowRun createRun(com.openjiuwen.studio.dsl.controller.context.WorkflowContext context,
                String conversationId) {
            return new NoopRun();
        }

        @Override
        public WorkflowRun resumeRun(com.openjiuwen.studio.dsl.controller.context.WorkflowContext context,
                String conversationId, Object checkpoint) {
            return new NoopRun();
        }
    }

    private static final class NoopRun implements WorkflowRun {
        @Override
        public Iterator<Object> astream(Map<String, Object> workflowInput) {
            return List.of().iterator();
        }

        @Override
        public Object getWorkflowState() {
            return null;
        }

        @Override
        public String getExecuteStatus() {
            return "running";
        }

        @Override
        public Map<String, Object> getRuntimeContext() {
            return Map.of();
        }

        @Override
        public void cleanup(boolean preserveState) {
            // no-op
        }
    }

    @Test
    void agentStateRoundTripsThroughDict() {
        ControllerConfig config = config();
        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), llm());

        // interrupt workflow a with a checkpoint
        agent.getContextManager().updateWorkflowStatus(
                "wf-a", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);
        agent.getContextManager().setWorkflowState(
                "wf-a", WorkflowType.GENERAL, Map.of("checkpoint", 7));
        agent.getContextManager().markStartWorkflowExecuted();
        agent.getContextManager().setGlobalVariables("controller_global_variables",
                Map.of("tenant", "t1"));

        // queue a workflow task
        com.openjiuwen.studio.dsl.controller.context.WorkflowContext wf =
                agent.getContextManager().getWorkflowContextById("wf-a", WorkflowType.GENERAL);
        Task task = new Task(TaskType.WORKFLOW_START, Map.of("query", "q"), wf, "task-a", null,
                null, null, TaskSubType.STARTED_FROM_CONTROLLER, false);
        agent.getControlMode().getTaskPlanner().getTaskQueue().orElseThrow().addTask(task);

        AgentState saved = agent.getState();
        Map<String, Object> dict = saved.toDict();
        AgentState restored = AgentState.fromDict(dict);

        assertThat(restored.getTaskQueueState().getPendingTasks()).hasSize(1);
        assertThat(restored.getTaskQueueState().getTaskMaps()).containsKey("task-a");
        assertThat(restored.getControllerState().isStartWorkflowExecuted()).isTrue();
        assertThat(restored.getControllerGlobalVariables()).containsEntry("tenant", "t1");
        assertThat(restored.getWorkflowStates()).containsKey("general_wf-a");

        // load into a fresh agent instance — workflow checkpoint and queue come back
        ControllerAgent fresh = ControllerAgent.fromState(config, restored, new NoopExecutor(), llm());
        assertThat(fresh.getContextManager().getWorkflowContextById("wf-a", WorkflowType.GENERAL).getStatus())
                .isEqualTo(WorkflowStatus.INTERRUPTED);
        assertThat(fresh.getContextManager().getWorkflowContextById("wf-a", WorkflowType.GENERAL).getState())
                .isNotNull();
        assertThat(fresh.getControlMode().getTaskPlanner().getTaskQueue().orElseThrow().getPendingTasks()).hasSize(1);
        assertThat(fresh.getControlMode().getTaskPlanner().getTaskQueue().orElseThrow()
                .getPendingTasks().get(0).isRestored())
                .isTrue();
    }

    @Test
    void agentStateDictRoundTripsToSameShape() {
        ControllerConfig config = config();
        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), llm());
        agent.getContextManager().markStartWorkflowCompleted();

        Map<String, Object> first = agent.getState().toDict();
        Map<String, Object> second = AgentState.fromDict(first).toDict();

        assertThat(second).containsKey("workflow_states");
        assertThat(second).containsKey("task_queue_state");
        assertThat(second).containsKey("controller_state");
        assertThat(second).containsKey("controller_global_variables");
        assertThat(second).containsKey("created_at");
        assertThat(((Map<?, ?>) second.get("controller_state")).get("start_workflow_completed"))
                .isEqualTo(true);
        assertThat(((Map<?, ?>) second.get("task_queue_state")).get("pending_tasks"))
                .isInstanceOf(List.class);
    }

    @Test
    void loadStateNullIsNoOp() {
        ControllerConfig config = config();
        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), llm());
        agent.loadState(null);
        assertThat(agent.getState()).isNotNull();
    }

    @Test
    void createdAtSerializedAsEpochSeconds() {
        ControllerConfig config = config();
        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), llm());
        com.openjiuwen.studio.dsl.controller.context.WorkflowContext wf =
                agent.getContextManager().getWorkflowContextById("wf-a", WorkflowType.GENERAL);
        Task task = new Task(TaskType.WORKFLOW_START, Map.of("query", "q"), wf, "task-a", null,
                null, null, TaskSubType.STARTED_FROM_CONTROLLER, false);

        // epoch seconds, not 13-digit millis (oracle task.py: created_at = time.time())
        assertThat(task.getCreatedAt()).isLessThan(1e11);
        assertThat(task.getState().toDict().get("created_at"))
                .isInstanceOfSatisfying(Number.class, n -> assertThat(n.doubleValue()).isLessThan(1e11));

        TaskState state = new TaskState("task-a", TaskType.WORKFLOW_START.getValue(),
                TaskSubType.STARTED_FROM_CONTROLLER.getValue(), Map.of("query", "q"), "pending",
                System.currentTimeMillis() / 1000.0, null, null, false, null);
        assertThat(state.toDict().get("created_at"))
                .isInstanceOfSatisfying(Number.class, n -> assertThat(n.doubleValue()).isLessThan(1e11));
        assertThat(TaskState.fromDict(state.toDict()).orElseThrow().getCreatedAt())
                .isEqualTo(state.getCreatedAt());

        assertThat(agent.getState().getCreatedAt()).isLessThan(1e11);
    }

    @Test
    void createdAtFromDictReadsNumberAsIs() {
        // fractional input — an integral value cannot discriminate doubleValue() from longValue()
        Map<String, Object> seconds = new LinkedHashMap<>();
        seconds.put("created_at", FRACTIONAL_CREATED_AT);
        TaskState restoredSeconds = TaskState.fromDict(seconds).orElseThrow();
        assertThat(restoredSeconds.getCreatedAt()).isEqualTo(FRACTIONAL_CREATED_AT);
        assertThat(restoredSeconds.toDict().get("created_at"))
                .isInstanceOf(Double.class)
                .isEqualTo(FRACTIONAL_CREATED_AT);

        // legacy millisecond snapshots are read verbatim — no unit conversion (cross-shape values
        // are not comparable, spec §2.1 D-22)
        Map<String, Object> millis = new LinkedHashMap<>();
        millis.put("created_at", 1_759_800_000_000L);
        assertThat(TaskState.fromDict(millis).orElseThrow().toDict().get("created_at"))
                .isInstanceOfSatisfying(Number.class, n -> assertThat(n.doubleValue()).isEqualTo(1.7598e12));
    }

    @Test
    void workflowContextTypeSerializedAsNumber() {
        ControllerConfig config = config();
        ControllerAgent agent = new ControllerAgent(config, new NoopExecutor(), llm());
        com.openjiuwen.studio.dsl.controller.context.WorkflowContext wf =
                agent.getContextManager().getWorkflowContextById("wf-a", WorkflowType.GENERAL);

        WorkflowContextState state = WorkflowContextState.fromWorkflowContext(wf);
        assertThat(state.toDict().get("type")).isInstanceOf(Number.class);
        assertThat(state.toDict().get("type")).isEqualTo(WorkflowType.GENERAL.getValue());
        assertThat(state.resolveType()).isEqualTo(WorkflowType.GENERAL);

        // dual form: numeric and string snapshots both resolve (loadState tolerance for old snapshots)
        Map<String, Object> numeric = new LinkedHashMap<>();
        numeric.put("type", WorkflowType.INTENT.getValue());
        assertThat(WorkflowContextState.fromDict(numeric).orElseThrow().resolveType())
                .isEqualTo(WorkflowType.INTENT);

        Map<String, Object> stringForm = new LinkedHashMap<>();
        stringForm.put("type", String.valueOf(WorkflowType.INTENT.getValue()));
        assertThat(WorkflowContextState.fromDict(stringForm).orElseThrow().resolveType())
                .isEqualTo(WorkflowType.INTENT);

        // missing / non-numeric types fall back to GENERAL
        assertThat(WorkflowContextState.fromDict(Map.of()).orElseThrow().resolveType())
                .isEqualTo(WorkflowType.GENERAL);
        Map<String, Object> bogus = new LinkedHashMap<>();
        bogus.put("type", "nope");
        assertThat(WorkflowContextState.fromDict(bogus).orElseThrow().resolveType())
                .isEqualTo(WorkflowType.GENERAL);
    }
}
