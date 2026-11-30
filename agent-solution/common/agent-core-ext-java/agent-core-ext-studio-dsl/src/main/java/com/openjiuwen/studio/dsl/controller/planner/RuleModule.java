/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import com.openjiuwen.studio.dsl.controller.common.ControllerExecutionException;
import com.openjiuwen.studio.dsl.controller.common.HandlerType;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.TaskSubType;
import com.openjiuwen.studio.dsl.controller.common.TaskType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Rule module of the controller planner, mirroring the Python
 * {@code jiuwen/controller/task_planner/rule_modules/rule_module.py:RuleModule}.
 *
 * <p>Five predefined rules run in order ({@code apply_rules} short-circuits on the first
 * non-null result):</p>
 * <ol>
 *   <li>{@code workflow_completion} — completion bookkeeping (start/end workflow marking).</li>
 *   <li>{@code plugin_param_miss} — plugin parameter missing interrupt → task.</li>
 *   <li>{@code plugin_call_confirm} — plugin call confirmation interrupt → task.</li>
 *   <li>{@code start_workflow} — first user input before start-workflow ran → start task
 *       (only when a start workflow is configured).</li>
 *   <li>{@code global_intent} — global intent interrupt → task (only when global intents are
 *       configured).</li>
 * </ol>
 *
 * <p>Deviation: Python's {@code create_plugin_param_miss_task} passes {@code workflow_id=...}
 * into the {@code Task} constructor, which has no such field (TypeError at rule_module.py:81);
 * this port stores the workflow id under {@code input_data["workflow_id"]} (documented
 * deviation #5).</p>
 *
 * @since 0.1.1
 */
public class RuleModule {
    private final List<Rule> rules = new ArrayList<>();
    private final ControllerConfig controllerConfig;
    private final ContextManager contextManager;
    private final String taskId;

    /**
     * Python {@code RuleModule(controller_config, context_manager)} parity.
     *
     * @param controllerConfig controller config
     * @param contextManager context manager
     * @since 0.1.1
     */
    public RuleModule(ControllerConfig controllerConfig, ContextManager contextManager) {
        this.controllerConfig = controllerConfig;
        this.contextManager = contextManager;
        this.taskId = controllerConfig == null ? null : controllerConfig.getTaskId();
        initializeRules();
    }

    /**
     * Python {@code create_plugin_param_miss_task} parity (workflow id fixed into input_data).
     *
     * @param msg message
     * @return interrupt task
     * @since 0.1.1
     */
    public static Task createPluginParamMissTask(Message msg) {
        Map<String, Object> inputData = new LinkedHashMap<>();
        inputData.put("reason", "插件参数缺失");
        inputData.put("interrupt_type", "plugin_param_miss");
        inputData.put("message", msg.getContent());
        inputData.put("plugin_name", msg.getRuntimeData().get("plugin_name"));
        inputData.put("missing_params", msg.getRuntimeData().getOrDefault("missing_params", List.of()));
        inputData.put("workflow_id", msg.getRuntimeData().get("workflow_id"));
        return new Task(TaskType.WORKFLOW_INTERRUPT, inputData, null, null, null, null, null,
                TaskSubType.ASK_USER_FOR_PARAM, false);
    }

    /**
     * Python {@code create_plugin_call_confirm_task} parity.
     *
     * @param msg message
     * @return interrupt task
     * @since 0.1.1
     */
    public static Task createPluginCallConfirmTask(Message msg) {
        Map<String, Object> inputData = new LinkedHashMap<>();
        inputData.put("reason", "插件调用需要确认");
        inputData.put("interrupt_type", "plugin_call_confirm");
        inputData.put("message", msg.getContent());
        inputData.put("plugin_name", msg.getRuntimeData().get("plugin_name"));
        inputData.put("plugin_params", msg.getRuntimeData().getOrDefault("params", Map.of()));
        inputData.put("confirmation_type", msg.getRuntimeData().getOrDefault("confirmation_type", "standard"));
        inputData.put("workflow_id", msg.getRuntimeData().get("workflow_id"));
        return new Task(TaskType.WORKFLOW_INTERRUPT, inputData, null, null, null, null, null,
                TaskSubType.PLUGIN_PARAM_REVISE, false);
    }

    /**
     * Python {@code handle_workflow_completion} parity — marks start/end workflow completed by
     * name match.
     *
     * @param msg workflow completion message
     * @return empty (bookkeeping only)
     * @since 0.1.1
     */
    public Optional<Object> handleWorkflowCompletion(Message msg) {
        Optional<WorkflowContext> startWorkflowContext = contextManager.getStartWorkflowContexts();
        Optional<WorkflowContext> endWorkflowContext = contextManager.getEndWorkflowContexts();
        if (msg.getContent() instanceof Map<?, ?> content) {
            Object workflowName = content.get("workflow_name");
            if (startWorkflowContext.isPresent()
                    && workflowName != null
                    && workflowName.equals(startWorkflowContext.get().getWorkflowName())) {
                contextManager.markStartWorkflowCompleted();
            }
            if (endWorkflowContext.isPresent()
                    && workflowName != null
                    && workflowName.equals(endWorkflowContext.get().getWorkflowName())) {
                contextManager.markEndWorkflowCompleted();
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code handle_start_workflow} parity — creates the start workflow task.
     *
     * <p>Deviation (W9 fix): the oracle marks {@code start_workflow_executed} before task
     * creation; if creation then fails (no start-workflow context / missing workflow id) the
     * agent is permanently stuck in the start-waiting branch. This port marks executed only
     * after the task is actually created, so failures retry on the next message.</p>
     *
     * @param msg user input message
     * @return start workflow task, or empty when the start workflow cannot be created
     * @since 0.1.1
     */
    public Object handleStartWorkflow(Message msg) {
        Optional<WorkflowContext> startWorkflowContext = contextManager.getStartWorkflowContexts();
        if (startWorkflowContext.isEmpty()) {
            // start_workflow 配置未解析出 WorkflowContext（ContextManager instanceof 跳过）—
            // 不标记已执行，让后续消息重试而不是永久卡死在 start-waiting 分支
            return Optional.empty();
        }
        Optional<Task> task = createWorkflowStartTask(
                msg, startWorkflowContext.get().getWorkflowId(), WorkflowType.START);
        if (task.isPresent()) {
            contextManager.markStartWorkflowExecuted();
        }
        return task;
    }

    /**
     * Python {@code create_workflow_start_task} parity.
     *
     * @param msg message
     * @param workflowId workflow id
     * @param workflowType workflow type
     * @return workflow start task, or empty on failure
     * @since 0.1.1
     */
    public Optional<Task> createWorkflowStartTask(Message msg, String workflowId, WorkflowType workflowType) {
        try {
            String taskUniqueId = taskId + "_workflow_" + workflowId + "_" + randomToken();
            Object workflowReqParams = contextManager.getGlobalVariables(
                    WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of());
            Map<String, Object> reqParams = new LinkedHashMap<>();
            if (workflowReqParams instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    reqParams.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            if (controllerConfig != null) {
                reqParams.put("global_intents", controllerConfig.getGlobalIntents());
            }
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("query", contextManager.getLatestUserContent());
            inputData.put("workflow_req_params", reqParams);

            WorkflowContext workflowContext = contextManager.getWorkflowContextById(workflowId, workflowType);
            if (workflowContext == null) {
                return Optional.empty();
            }
            contextManager.addIntentToLatestUserMessage(workflowContext.getWorkflowName());
            return Optional.of(new Task(TaskType.WORKFLOW_START, inputData, workflowContext, taskUniqueId,
                    null, null, null, TaskSubType.STARTED_FROM_CONTROLLER, false));
        } catch (IllegalStateException | ControllerExecutionException e) {
            // oracle catch Exception → None：无有效 query 的带码异常同样吞掉
            return Optional.empty();
        }
    }

    /**
     * Python {@code create_global_intent_task_by_interrupt_message} parity — parses the JSON
     * intent from the message content and resolves the global intent config.
     *
     * @param msg interrupt message
     * @return global intent task or empty
     * @since 0.1.1
     */
    public Optional<Task> createGlobalIntentTaskByInterruptMessage(Message msg) {
        try {
            String content = String.valueOf(msg.getContent());
            Map<String, Object> parsed = parseJsonObject(content);
            String intentId = null;
            if (parsed.get("intent") instanceof Map<?, ?> intentMap) {
                Object id = intentMap.get("intent_id");
                intentId = id == null ? null : String.valueOf(id);
            }
            GlobalIntentConfig globalIntent = null;
            if (controllerConfig != null && controllerConfig.getGlobalIntents() != null) {
                for (GlobalIntentConfig config : controllerConfig.getGlobalIntents()) {
                    if (intentId != null && intentId.equals(config.getIntentId())) {
                        globalIntent = config;
                        break;
                    }
                }
            }
            return createGlobalIntentTask(globalIntent, "task");
        } catch (IllegalStateException | ControllerExecutionException e) {
            // oracle catch Exception → None：无有效 query 的带码异常同样吞掉
            return Optional.empty();
        }
    }

    /**
     * Python {@code create_global_intent_task} parity — WORKFLOW handler resolves a workflow
     * context by config name; TEXT handler creates a fixed-response workflow message task.
     *
     * @param globalIntent global intent config
     * @param taskId task id
     * @return task or empty
     * @since 0.1.1
     */
    public Optional<Task> createGlobalIntentTask(GlobalIntentConfig globalIntent, String taskId) {
        String intentId = globalIntent == null ? null : globalIntent.getIntentId();
        if (globalIntent != null && globalIntent.getHandlerType() == HandlerType.WORKFLOW
                && globalIntent.getHandler() instanceof Map<?, ?> handlerMap) {
            Object name = handlerMap.get("name");
            String workflowConfigName = name == null ? null : String.valueOf(name);
            if (workflowConfigName != null) {
                String taskUniqueId = taskId + "_workflow_intent_" + intentId + "_" + randomToken();
                Object workflowReqParams = contextManager.getGlobalVariables(
                        WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, Map.of());
                Map<String, Object> inputData = new LinkedHashMap<>();
                inputData.put("query", contextManager.getLatestUserContent());
                inputData.put("workflow_req_params", workflowReqParams);
                Optional<WorkflowContext> workflowContext =
                        contextManager.getWorkflowContextByConfigName(workflowConfigName);
                if (workflowContext.isPresent()) {
                    contextManager.addIntentToLatestUserMessage(workflowContext.get().getWorkflowName());
                    return Optional.of(new Task(TaskType.WORKFLOW_START, inputData, workflowContext.get(),
                            taskUniqueId, null, null, null, TaskSubType.STARTED_FROM_CONTROLLER, false));
                }
            }
        }
        if (globalIntent != null && globalIntent.getHandlerType() == HandlerType.TEXT) {
            String taskUniqueId = taskId + "_workflow_intent_固定话术_" + randomToken();
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("response", globalIntent.getHandler());
            inputData.put("termination", globalIntent.isTermination());
            // W6: 必须写字符串值（"Continue"/"WaitUserInput"/"Terminal"）而不是枚举对象 —
            // ControllerMode.handleWorkflowMessage 只认 String 的 action。
            inputData.put("action", globalIntent.getActionAfterCompletion() == null ? null
                    : globalIntent.getActionAfterCompletion().getValue());
            return Optional.of(new Task(TaskType.WORKFLOW_MESSAGE, inputData, null, taskUniqueId, null, null, null,
                    TaskSubType.NONE, false));
        }
        return Optional.empty();
    }

    /**
     * Python {@code create_handoff_father_agent_task} parity.
     *
     * @param taskId task id
     * @return handoff task or empty
     * @since 0.1.1
     */
    public Optional<Task> createHandoffFatherAgentTask(String taskId) {
        try {
            AgentMetadata fatherAgent = controllerConfig == null ? null : controllerConfig.getParentAgentMetadata();
            if (fatherAgent == null) {
                return Optional.empty();
            }
            String taskUniqueId = taskId + "_agent_handoff_father_" + randomToken();
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("father_agent_id", fatherAgent.getId());
            inputData.put("father_agent_name", fatherAgent.getName());
            inputData.put("father_agent_description", fatherAgent.getDescription());
            inputData.put("query", contextManager.getLatestUserContent());
            return Optional.of(new Task(TaskType.AGENT_HANDOFF, inputData, null, taskUniqueId, null, null, null,
                    TaskSubType.HANDOFF_TO_FATHER, false));
        } catch (IllegalStateException | ControllerExecutionException e) {
            // oracle catch Exception → None：无有效 query 的带码异常同样吞掉
            return Optional.empty();
        }
    }

    /**
     * Python {@code create_handoff_child_agent_task} parity.
     *
     * @param childAgent child agent metadata
     * @param taskId task id
     * @return handoff task or empty
     * @since 0.1.1
     */
    public Optional<Task> createHandoffChildAgentTask(AgentMetadata childAgent, String taskId) {
        try {
            String taskUniqueId = taskId + "_agent_handoff_" + childAgent.getId() + "_" + randomToken();
            Map<String, Object> inputData = new LinkedHashMap<>();
            inputData.put("child_agent_id", childAgent.getId());
            inputData.put("child_agent_name", childAgent.getName());
            inputData.put("child_agent_description", childAgent.getDescription());
            inputData.put("child_agent_ir_path", childAgent.getIrPath());
            inputData.put("child_agent_mode", childAgent.getMode());
            inputData.put("query", contextManager.getLatestUserContent());
            return Optional.of(new Task(TaskType.AGENT_HANDOFF, inputData, null, taskUniqueId, null, null, null,
                    TaskSubType.HANDOFF_TO_CHILD, false));
        } catch (IllegalStateException | ControllerExecutionException e) {
            // oracle catch Exception → None：无有效 query 的带码异常同样吞掉
            return Optional.empty();
        }
    }

    /**
     * Python {@code add_rule} parity.
     *
     * @param rule rule
     * @since 0.1.1
     */
    public void addRule(Rule rule) {
        rules.add(rule);
    }

    /**
     * Python {@code remove_rule} parity.
     *
     * @param ruleId rule id
     * @since 0.1.1
     */
    public void removeRule(String ruleId) {
        rules.removeIf(rule -> rule.ruleId.equals(ruleId));
    }

    /**
     * Python {@code apply_rules} parity — first matching rule result.
     *
     * @param message message
     * @return task or message, or empty
     * @since 0.1.1
     */
    public Optional<Object> applyRules(Message message) {
        for (Rule rule : rules) {
            Optional<Object> result = rule.apply(message);
            if (result.isPresent()) {
                return result;
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code is_start_workflow_executed} parity.
     *
     * @return whether the start workflow ran
     * @since 0.1.1
     */
    public boolean isStartWorkflowExecuted() {
        return contextManager.isStartWorkflowExecuted();
    }

    /**
     * Python {@code is_new_user_input_before_workflow_start} parity.
     *
     * @param msg message
     * @return whether this is a new user input before the start workflow ran
     * @since 0.1.1
     */
    public boolean isNewUserInputBeforeWorkflowStart(Message msg) {
        return msg.getMessageType() == MessageType.USER_INPUT && !isStartWorkflowExecuted();
    }

    /**
     * Python {@code load_predefined_rules} parity — five rules in oracle order; start_workflow
     * and global_intent only when configured.
     *
     * @since 0.1.1
     */
    public void loadPredefinedRules() {
        initializeRules();
    }

    /**
     * Single rule: id + condition + action (Python {@code Rule} class).
     *
     * @since 0.1.1
     */
    public static class Rule {
        private final String ruleId;
        private final Function<Message, Boolean> condition;
        private final Function<Message, Object> action;

        /**
         * Rule.
         *
         * @param ruleId rule id
         * @param condition condition
         * @param action action
         * @since 0.1.1
         */
        public Rule(String ruleId, Function<Message, Boolean> condition, Function<Message, Object> action) {
            this.ruleId = ruleId;
            this.condition = condition;
            this.action = action;
        }

        /**
         * Python {@code Rule.apply} parity.
         *
         * @param message message
         * @return action result or empty
         * @since 0.1.1
         */
        @SuppressWarnings("unchecked")
        public Optional<Object> apply(Message message) {
            if (Boolean.TRUE.equals(condition.apply(message))) {
                Object result = action.apply(message);
                if (result instanceof Optional<?> optional) {
                    return (Optional<Object>) optional;
                }
                return Optional.ofNullable(result);
            }
            return Optional.empty();
        }
    }

    private void initializeRules() {
        addRule(new Rule("workflow_completion",
                RuleModule::conditionIsWorkflowCompletion,
                this::handleWorkflowCompletion));
        addRule(new Rule("plugin_param_miss",
                RuleModule::conditionIsPluginParamMiss,
                RuleModule::createPluginParamMissTask));
        addRule(new Rule("plugin_call_confirm",
                RuleModule::conditionIsPluginCallConfirm,
                RuleModule::createPluginCallConfirmTask));
        if (controllerConfig != null && controllerConfig.getStartWorkflow() != null) {
            addRule(new Rule("start_workflow",
                    this::isNewUserInputBeforeWorkflowStart,
                    this::handleStartWorkflow));
        }
        if (controllerConfig != null && controllerConfig.getGlobalIntents() != null
                && !controllerConfig.getGlobalIntents().isEmpty()) {
            addRule(new Rule("global_intent",
                    RuleModule::conditionIsGlobalIntent,
                    this::createGlobalIntentTaskByInterruptMessage));
        }
    }

    private static boolean conditionIsWorkflowCompletion(Message msg) {
        return msg.isWorkflowCompletion();
    }

    private static boolean conditionIsPluginParamMiss(Message msg) {
        return msg.isPluginParamMiss();
    }

    private static boolean conditionIsPluginCallConfirm(Message msg) {
        return msg.isPluginCallConfirm();
    }

    private static boolean conditionIsGlobalIntent(Message msg) {
        return msg.isGlobalIntent();
    }

    private static String randomToken() {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        return uuid.substring(0, Math.min(8, uuid.length()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObject(String content) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (content == null || content.isBlank()) {
            return result;
        }
        String trimmed = content.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            // minimal JSON object parse for {"intent": {"intent_id": "..."}} shapes
            String inner = trimmed.substring(1, trimmed.length() - 1);
            for (String part : splitTopLevel(inner)) {
                int colon = part.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = stripQuotes(part.substring(0, colon).trim());
                String value = part.substring(colon + 1).trim();
                result.put(key, parseValue(value));
            }
        }
        return result;
    }

    private static List<String> splitTopLevel(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inString = !inString;
            }
            if (!inString && (c == '{' || c == '[')) {
                depth++;
            }
            if (!inString && (c == '}' || c == ']')) {
                depth--;
            }
            if (!inString && c == ',' && depth == 0) {
                parts.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        return parts;
    }

    private static Object parseValue(String value) {
        String v = value.trim();
        if (v.startsWith("{") && v.endsWith("}")) {
            Map<String, Object> nested = new LinkedHashMap<>();
            for (String part : splitTopLevel(v.substring(1, v.length() - 1))) {
                int colon = part.indexOf(':');
                if (colon > 0) {
                    nested.put(stripQuotes(part.substring(0, colon).trim()), parseValue(part.substring(colon + 1)));
                }
            }
            return nested;
        }
        return stripQuotes(v);
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
