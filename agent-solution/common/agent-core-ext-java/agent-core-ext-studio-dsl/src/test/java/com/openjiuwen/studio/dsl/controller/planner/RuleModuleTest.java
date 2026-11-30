/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageConverter;
import com.openjiuwen.studio.dsl.controller.common.MessageSubType;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link RuleModule} five-rule chain against the Python oracle
 * {@code task_planner/rule_modules/rule_module.py}: workflow_completion (bookkeeping, no task),
 * plugin_param_miss, plugin_call_confirm, start_workflow, global_intent — first match wins.
 *
 * @since 0.1.1
 */
class RuleModuleTest {
    private static WorkflowConfig workflow(String name) {
        WorkflowConfig config = new WorkflowConfig();
        config.setConfigName(name);
        config.setWorkflowIr(Map.of("workflowId", "wf-" + name, "workflowName", name));
        return config;
    }

    private static ControllerConfig configWithStartWorkflow() {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        config.setStartWorkflow(workflow("start"));
        return config;
    }

    private static Task asTask(Optional<Object> result) {
        if (result.isPresent() && result.get() instanceof Task task) {
            return task;
        }
        throw new AssertionError("applyRules 结果不是 Task: " + result);
    }

    @Test
    void workflowCompletionRuleMarksStartWorkflowCompleted() {
        ContextManager cm = new ContextManager(configWithStartWorkflow());
        RuleModule module = new RuleModule(configWithStartWorkflow(), cm);

        Message completion = MessageConverter.createWorkflowCompletionMessage(
                "start", "wf-start", String.valueOf(WorkflowType.START.getValue()),
                Map.of("answer", "done"), Map.of());
        Optional<Object> result = module.applyRules(completion);

        assertThat(result).isNotPresent(); // bookkeeping only — does not short-circuit
        assertThat(cm.isStartWorkflowCompleted()).isTrue();
    }

    @Test
    void pluginParamMissRuleCreatesAskUserForParamTask() {
        ContextManager cm = new ContextManager(configWithStartWorkflow());
        RuleModule module = new RuleModule(configWithStartWorkflow(), cm);

        Message miss = new Message(MessageType.WORKFLOW_INTERRUPT, "缺少参数",
                Map.of("plugin_name", "calc", "missing_params", List.of("a")),
                MessageSubType.PLUGIN_PARAM_MISS);
        Optional<Object> result = module.applyRules(miss);

        assertThat(result).isPresent();
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_INTERRUPT);
        assertThat(task.getSubTaskType()).isEqualTo(TaskSubType.ASK_USER_FOR_PARAM);
        assertThat(task.getInputData().get("plugin_name")).isEqualTo("calc");
        // deviation #5: workflow_id travels in input_data (Python TypeError fixed here)
        assertThat(task.getInputData().containsKey("workflow_id")).isTrue();
    }

    @Test
    void pluginCallConfirmRuleCreatesPluginParamReviseTask() {
        ContextManager cm = new ContextManager(configWithStartWorkflow());
        RuleModule module = new RuleModule(configWithStartWorkflow(), cm);

        Message confirm = new Message(MessageType.WORKFLOW_INTERRUPT, "需要确认",
                Map.of("plugin_name", "pay", "params", Map.of("amount", 100)),
                MessageSubType.PLUGIN_CALL_CONFIRM);
        Optional<Object> result = module.applyRules(confirm);

        assertThat(result).isPresent();
        Task task = asTask(result);
        assertThat(task.getSubTaskType()).isEqualTo(TaskSubType.PLUGIN_PARAM_REVISE);
        assertThat(task.getInputData().get("plugin_name")).isEqualTo("pay");
    }

    @Test
    void startWorkflowRuleFiresOnFirstUserInput() {
        ContextManager cm = new ContextManager(configWithStartWorkflow());
        RuleModule module = new RuleModule(configWithStartWorkflow(), cm);
        cm.addUserMessage("帮我开个户", null, true);

        Message userInput = new Message(MessageType.USER_INPUT, "帮我开个户", Map.of(), null);
        Optional<Object> result = module.applyRules(userInput);

        assertThat(result).isPresent();
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId()).contains("wf-start");
        assertThat(cm.isStartWorkflowExecuted()).isTrue();
    }

    @Test
    void startWorkflowRuleSilentAfterStartWorkflowRan() {
        ContextManager cm = new ContextManager(configWithStartWorkflow());
        RuleModule module = new RuleModule(configWithStartWorkflow(), cm);
        cm.markStartWorkflowExecuted();

        Message userInput = new Message(MessageType.USER_INPUT, "继续", Map.of(), null);
        Optional<Object> result = module.applyRules(userInput);

        assertThat(result).isNotPresent();
    }

    @Test
    void globalIntentRuleCreatesWorkflowIntentTask() {
        ControllerConfig config = configWithStartWorkflow();
        WorkflowConfig target = workflow("target");
        config.getWorkflows().add(target);
        GlobalIntentConfig intent = new GlobalIntentConfig(
                "开账户", "intent-1", "开户流程", HandlerType.WORKFLOW,
                Map.of("name", "target"), false, ActionAfterCompletionType.WAITING_USER_INPUT);
        config.getGlobalIntents().add(intent);

        ContextManager cm = new ContextManager(config);
        RuleModule module = new RuleModule(config, cm);
        cm.addUserMessage("我要开户", null, true);

        Message interrupt = new Message(MessageType.WORKFLOW_INTERRUPT,
                "{\"intent\": {\"intent_id\": \"intent-1\"}}", Map.of(),
                MessageSubType.GLOBAL_INTENT);
        Optional<Object> result = module.applyRules(interrupt);

        assertThat(result).isPresent();
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_START);
        assertThat(task.workflowId()).contains("wf-target");
    }

    @Test
    void globalIntentTextHandlerCreatesFixedResponseMessageTask() {
        ControllerConfig config = configWithStartWorkflow();
        GlobalIntentConfig intent = new GlobalIntentConfig(
                "问候", "intent-2", "打招呼", HandlerType.TEXT,
                "您好，请问有什么可以帮您？", true, ActionAfterCompletionType.TERMINATE);
        config.getGlobalIntents().add(intent);

        ContextManager cm = new ContextManager(config);
        RuleModule module = new RuleModule(config, cm);

        Message interrupt = new Message(MessageType.WORKFLOW_INTERRUPT,
                "{\"intent\": {\"intent_id\": \"intent-2\"}}", Map.of(),
                MessageSubType.GLOBAL_INTENT);
        Optional<Object> result = module.applyRules(interrupt);

        assertThat(result).isPresent();
        Task task = asTask(result);
        assertThat(task.getTaskType()).isEqualTo(TaskType.WORKFLOW_MESSAGE);
        assertThat(task.getInputData().get("response")).isEqualTo("您好，请问有什么可以帮您？");
    }
}
