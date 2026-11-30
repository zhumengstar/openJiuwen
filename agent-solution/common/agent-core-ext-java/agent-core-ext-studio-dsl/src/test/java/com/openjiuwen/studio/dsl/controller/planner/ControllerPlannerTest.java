/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageConverter;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link ControllerPlanner} decision chain against the Python oracle
 * {@code task_planner/planners/controller_planner.py}: first sequence workflow → intent
 * detection (LLM) → default workflow → sequential workflows → end workflow → mark task end.
 *
 * @since 0.1.1
 */
class ControllerPlannerTest {
    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        return config;
    }

    private static ControllerConfig configWith(String... generalNames) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        for (String name : generalNames) {
            config.getWorkflows().add(workflow(name));
        }
        return config;
    }

    private static Message userInput(String query) {
        return new Message(MessageType.USER_INPUT, query, Map.of(), null);
    }

    private static Message userInputWithSequence(String query, List<String> sequence) {
        Map<String, Object> reqParams = Map.of(
                "workflow_sequence", sequence,
                "enable_history", true);
        Map<String, Object> awc = Map.of("workflow_req_params", reqParams);
        Map<String, Object> runtimeContext = Map.of(
                "conversation_id", "conv-1",
                "agent_workflow_context", awc);
        return new Message(MessageType.USER_INPUT, query,
                Map.of("runtime_context", runtimeContext), null);
    }

    private static Message completionFor(String workflowName) {
        return MessageConverter.createWorkflowCompletionMessage(
                workflowName, "wf-" + workflowName,
                String.valueOf(WorkflowType.GENERAL.getValue()),
                Map.of("answer", "done"), Map.of());
    }

    private static IntentDetectionLlmDetector.ModelInvoker classify(String json) {
        return messages -> json;
    }

    private static void completeWorkflow(ContextManager cm, String workflowId) {
        cm.updateWorkflowStatus(workflowId, WorkflowType.GENERAL, WorkflowStatus.COMPLETED, null);
    }

    private static Task asTask(Object result) {
        if (result instanceof Task task) {
            return task;
        }
        throw new AssertionError("planner.stream 结果不是 Task: " + result);
    }

    @Test
    void firstSequenceWorkflowRunsFirst() {
        ContextManager cm = new ContextManager(configWith("a", "b"));
        ControllerPlanner planner = new ControllerPlanner(
                configWith("a", "b"), classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), cm, "task-1", null);

        Object result = planner.stream(userInputWithSequence("帮我做A", List.of("wf-a", "wf-b")));

        assertThat(result).isInstanceOf(Task.class);
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId().orElseThrow()).isEqualTo("wf-a");
        assertThat(task.getSubTaskType()).isEqualTo(TaskSubType.STARTED_FROM_CONTROLLER);
    }

    @Test
    void sequentialWorkflowsAdvanceOnlyAfterPreviousCompletes() {
        ContextManager cm = new ContextManager(configWith("a", "b"));
        ControllerPlanner planner = new ControllerPlanner(
                configWith("a", "b"), classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), cm, "task-1", null);

        Task first = asTask(planner.stream(
                userInputWithSequence("帮我做A", List.of("wf-a", "wf-b"))));
        assertThat(first.workflowId().orElseThrow()).isEqualTo("wf-a");

        // previous not completed — stays on wf-a
        Object again = planner.stream(userInputWithSequence("继续", List.of("wf-a", "wf-b")));
        assertThat(again).isInstanceOf(Task.class);
        assertThat(asTask(again).workflowId().orElseThrow()).isEqualTo("wf-a");

        completeWorkflow(cm, "wf-a");
        Object next = planner.stream(completionFor("a"));
        assertThat(next).isInstanceOf(Task.class);
        assertThat(asTask(next).workflowId().orElseThrow()).isEqualTo("wf-b");
    }

    @Test
    void intentDetectionRoutesToWorkflowByName() {
        ContextManager cm = new ContextManager(configWith("a", "b"));
        ControllerPlanner planner = new ControllerPlanner(
                configWith("a", "b"), classify("{\"class\": \"分类3\", \"reason\": \"想要B\"}"), cm, "task-1", null);

        Object result = planner.stream(userInput("我想要做B"));

        assertThat(result).isInstanceOf(Task.class);
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId().orElseThrow()).isEqualTo("wf-b");
    }

    @Test
    void intentDetectionRoutesToGlobalIntent() {
        ControllerConfig config = configWith("a");
        GlobalIntentConfig global = new GlobalIntentConfig(
                "开账户", "intent-1", "开户流程", HandlerType.WORKFLOW,
                Map.of("name", "a"), false, ActionAfterCompletionType.WAITING_USER_INPUT);
        config.getGlobalIntents().add(global);

        ContextManager cm = new ContextManager(config);
        // 分类2 is the global intent in the mapping table (category index 2 = first global intent)
        ControllerPlanner planner = new ControllerPlanner(
                config, classify("{\"class\": \"分类2\", \"reason\": \"开户\"}"), cm, "task-1", null);

        Object result = planner.stream(userInput("我要开户"));

        assertThat(result).isInstanceOf(Task.class);
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId().orElseThrow()).isEqualTo("wf-a");
    }

    @Test
    void intentDetectionRoutesToChildAgentByCategory() {
        ControllerConfig config = configWith("a");
        AgentMetadata child = new AgentMetadata();
        child.setId("child-1");
        child.setName("子代理");
        child.setDescription("专门处理退款");
        config.getChildAgentsMetadata().add(child);

        ContextManager cm = new ContextManager(config);
        // category 分类2 = first child agent (after default + no global intents + workflow a)
        ControllerPlanner planner = new ControllerPlanner(
                config, classify("{\"class\": \"分类3\", \"reason\": \"退款\"}"), cm, "task-1", null);

        Object result = planner.stream(userInput("我要退款"));

        assertThat(result).isInstanceOf(Task.class);
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.AGENT_HANDOFF);
        assertThat(task.getSubTaskType()).isEqualTo(TaskSubType.HANDOFF_TO_CHILD);
        assertThat(task.getInputData().get("child_agent_id")).isEqualTo("child-1");
    }

    @Test
    void defaultWorkflowRunsWhenIntentUnclear() {
        ControllerConfig config = configWith("a");
        config.setDefaultWorkflow(workflow("default"));

        ContextManager cm = new ContextManager(config);
        ControllerPlanner planner = new ControllerPlanner(
                config, classify("{\"class\": \"分类1\", \"reason\": \"无法确定\"}"), cm, "task-1", null);

        Object result = planner.stream(userInput("随便问问"));

        assertThat(result).isInstanceOf(Task.class);
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId().orElseThrow()).isEqualTo("wf-default");
    }

    @Test
    void endWorkflowRunsAndMarksTaskEndWhenSequenceExhausted() {
        ControllerConfig config = configWith("a", "b");
        config.setEndWorkflow(workflow("end"));
        ContextManager cm = new ContextManager(config);
        ControllerPlanner planner = new ControllerPlanner(
                config, classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), cm, "task-1", null);

        Task first = asTask(planner.stream(
                userInputWithSequence("帮我做A", List.of("wf-a", "wf-b"))));
        assertThat(first.workflowId().orElseThrow()).isEqualTo("wf-a");
        completeWorkflow(cm, "wf-a");
        Task second = asTask(planner.stream(completionFor("a")));
        assertThat(second.workflowId().orElseThrow()).isEqualTo("wf-b");
        completeWorkflow(cm, "wf-b");

        Object end = planner.stream(completionFor("b"));
        assertThat(end).isInstanceOf(Task.class);
        assertThat(asTask(end).workflowId().orElseThrow()).isEqualTo("wf-end");
        // oracle: mark_end_workflow_executed only fires in the all-sequences-completed branch,
        // not when the index reaches the sequence end — assert task end only after completion
        assertThat(cm.isTaskEnd()).isFalse();

        completeWorkflow(cm, "wf-end");
        Object finalResult = planner.stream(completionFor("end"));
        assertThat(finalResult).isNull();
        assertThat(cm.isTaskEnd()).isTrue();
    }

    @Test
    void taskQueueStateRoundTripsThroughPlannerLoadState() {
        ContextManager cm = new ContextManager(configWith("a"));
        ControllerPlanner planner = new ControllerPlanner(
                configWith("a"), classify("{\"class\": \"分类2\", \"reason\": \"x\"}"), cm, "task-1", null);

        Task task = asTask(planner.stream(userInputWithSequence("做A", List.of("wf-a"))));
        assertThat(task).isNotNull();

        ControllerPlanner restored = new ControllerPlanner(
                configWith("a"), classify("{\"class\": \"分类2\", \"reason\": \"x\"}"),
                cm, "task-1", null);
        restored.loadState(planner.getTaskQueue().orElseThrow().getState());

        assertThat(restored.getTaskQueue().orElseThrow().isPendingTaskEmpty()).isTrue();
        assertThat(restored.getState().getCurrentWorkflowIndex()).isEqualTo(0);
    }

    @Test
    void restoredInterruptedWorkflowWinsOverIntentDetection() {
        ControllerConfig config = configWith("转账");
        ContextManager cm = new ContextManager(config);

        // 首轮：意图分类 → wf-转账 启动任务
        ControllerPlanner first = new ControllerPlanner(
                config, classify("{\"class\": \"分类2\", \"reason\": \"转账\"}"), cm, "task-1", null);
        Task started = asTask(first.stream(userInput("从储蓄卡转转账200元")));
        assertThat(started.workflowId().orElseThrow()).isEqualTo("wf-转账");

        // questioner 挂起：入队 → 派发（running）→ 中断回 pending，工作流置 INTERRUPTED
        first.getTaskQueue().orElseThrow().addTask(started);
        first.getTaskQueue().orElseThrow().getNextTask();
        first.getTaskQueue().orElseThrow().markTaskPending(started.getId());
        cm.updateWorkflowStatus("wf-转账", WorkflowType.GENERAL, WorkflowStatus.INTERRUPTED, null);

        // 恢复轮：新 planner 从 task queue 快照恢复。分类器即使给出别的意图也必须被跳过
        // （Python 平台恢复轮带 inputs.intent=LATEST，Java 侧以 pending 工作流名等价复用）。
        AtomicInteger classifyCalls = new AtomicInteger();
        IntentDetectionLlmDetector.ModelInvoker classifier = messages -> {
            classifyCalls.incrementAndGet();
            return "{\"class\": \"分类1\", \"reason\": \"other\"}";
        };
        ControllerPlanner resumed = new ControllerPlanner(config, classifier, cm, "task-1", null);
        resumed.loadState(first.getTaskQueue().orElseThrow().getState());
        assertThat(resumed.getTaskQueue().orElseThrow().getLatestIntent()).contains("转账");

        Task resumedTask = asTask(resumed.stream(userInput("{\"payeeInfoList\": []}")));

        assertThat(resumedTask.workflowId().orElseThrow()).isEqualTo("wf-转账");
        assertThat(classifyCalls).hasValue(0);
    }
}
