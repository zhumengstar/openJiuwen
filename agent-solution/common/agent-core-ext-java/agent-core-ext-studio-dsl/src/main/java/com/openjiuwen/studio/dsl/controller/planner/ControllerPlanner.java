/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.planner;

import com.openjiuwen.studio.dsl.controller.common.ControllerExecutionException;
import com.openjiuwen.studio.dsl.controller.common.ControllerReasonCode;
import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.MessageType;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.common.WorkflowConstants;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.AgentMetadata;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.GlobalIntentConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.controller.state.ControllerState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Controller planner, mirroring the Python
 * {@code jiuwen/controller/task_planner/planners/controller_planner.py:ControllerPlanner}.
 *
 * <p>Decision chain ({@code stream}): rule application (short-circuits) → wait for start
 * workflow → {@code _get_next_workflow}: first sequence workflow → intent detection (LLM
 * classification mapped through global-intent / child-agent / workflow tables) → default
 * workflow → wait for interrupt stack → sequential workflows → end workflow → mark task end.
 * The {@code current_workflow_index} only advances after the previous sequence workflow
 * completes (Python parity).</p>
 *
 * <p>v1 deviations: PE-agent routing and task understanding are off (return {@code null}/{@code false},
 * deviation #4); sync methods replace the Python async generators.</p>
 *
 * @since 0.1.1
 */
public class ControllerPlanner extends TaskPlanner {
    private Message lastMessage;
    private final TaskQueue taskQueue;
    private final RuleModule ruleModule;
    private final IntentionDetectModule intentionDetectModule;

    /**
     * Python {@code ControllerPlanner(plan_config, llm, plugins, workflows, context_manager,
     * task_id)} parity.
     *
     * @param planConfig controller config
     * @param llm LLM invoker for intent detection, may be null
     * @param contextManager context manager
     * @param taskId task id
     * @param workflowExecutor workflow executor for the intent workflow, may be null
     * @since 0.1.1
     */
    public ControllerPlanner(ControllerConfig planConfig,
            IntentDetectionLlmDetector.ModelInvoker llm, ContextManager contextManager, String taskId,
            ControllerWorkflowExecutor workflowExecutor) {
        super(contextManager, planConfig, taskId);
        this.taskQueue = new TaskQueue(contextManager);
        this.ruleModule = new RuleModule(planConfig, contextManager);
        this.intentionDetectModule = new IntentionDetectModule(
                planConfig, llm, contextManager, workflowExecutor);
    }

    /**
     * Python {@code get_state} parity.
     *
     * @return controller state snapshot
     * @since 0.1.1
     */
    public ControllerState getState() {
        return getContextManager().getControllerState(getTaskId());
    }

    /**
     * Python {@code load_state} parity — restores the task queue from the agent state's
     * {@code task_queue_state}.
     *
     * @param taskQueueState task queue state snapshot
     * @since 0.1.1
     */
    public void loadState(com.openjiuwen.studio.dsl.controller.state.TaskQueueState taskQueueState) {
        if (taskQueueState != null) {
            taskQueue.loadState(taskQueueState);
        }
    }

    /**
     * Python {@code stream} parity — the Python async generator yields exactly one item (rule
     * result, intent workflow task, next workflow task) and returns; this port returns that
     * single item directly.
     *
     * @param message input message
     * @return task, message or {@code null}
     * @since 0.1.1
     */
    @Override
    public Object stream(Message message) {
        this.lastMessage = message;
        this.processUserInput(message);

        Optional<Object> ruleResult = ruleModule.applyRules(message);
        if (ruleResult.isPresent()) {
            return ruleResult.get();
        }

        ControllerConfig planConfig = getPlanConfig();
        if (planConfig != null && planConfig.getStartWorkflow() != null
                && !isStartWorkflowCompleted() && !getContextManager().isTaskEnd()) {
            if (message.getMessageType() == MessageType.USER_INPUT) {
                return getIntentBasedWorkflow(new ArrayList<>(), message, true).orElse(null);
            }
            return null;
        }

        return getNextWorkflow(message).orElse(null);
    }

    /**
     * Python {@code plan} parity — Python leaves it as a pass-through; same here.
     *
     * @param message input message
     * @return {@code null}
     * @since 0.1.1
     */
    @Override
    public Object plan(Message message) {
        return null;
    }

    /**
     * isStartWorkflowExecuted.
     *
     * @return whether the start workflow ran
     * @since 0.1.1
     */
    public boolean isStartWorkflowExecuted() {
        return getContextManager().isStartWorkflowExecuted();
    }

    /**
     * isStartWorkflowCompleted.
     *
     * @return whether the start workflow completed
     * @since 0.1.1
     */
    public boolean isStartWorkflowCompleted() {
        return getContextManager().isStartWorkflowCompleted();
    }

    private void processUserInput(Message message) {
        if (message.getMessageType() != MessageType.USER_INPUT) {
            return;
        }
        Map<String, Object> runtimeContext = asMap(message.getRuntimeData().get("runtime_context"));
        Map<String, Object> workflowReqParams = collectWorkflowReqParams(runtimeContext);

        getContextManager().addUserMessage(
                message.getContent() == null ? "" : String.valueOf(message.getContent()),
                null, enableHistory(workflowReqParams));

        getContextManager().setGlobalVariables(
                WorkflowConstants.INTENT, workflowReqParams.get(WorkflowConstants.INTENT));
        getContextManager().setGlobalVariables(
                WorkflowConstants.CONVERSATION_ID, workflowReqParams.get("conversation_id"));

        if (getPlanConfig() != null) {
            workflowReqParams.put("global_intents", getPlanConfig().getGlobalIntents());
        }
        getContextManager().setGlobalVariables(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY, workflowReqParams);

        getContextManager().setGlobalVariables(WorkflowConstants.VALID_WORKFLOW_SEQUENCE_KEY, null);
        getContextManager().setGlobalVariables(WorkflowConstants.ACTIVE_WORKFLOWS_KEY, null);

        applyWorkflowSequence(
                workflowReqParams.get(WorkflowConstants.SEQUENCE_WORKFLOWS_KEY),
                WorkflowConstants.VALID_WORKFLOW_SEQUENCE_KEY);
        applyWorkflowSequence(
                workflowReqParams.get(WorkflowConstants.ACTIVE_WORKFLOWS_KEY),
                WorkflowConstants.ACTIVE_WORKFLOWS_KEY);
    }

    private static Map<String, Object> collectWorkflowReqParams(Map<String, Object> runtimeContext) {
        Map<String, Object> workflowReqParams = new LinkedHashMap<>();
        if (runtimeContext != null) {
            workflowReqParams.put("conversation_id", runtimeContext.get("conversation_id"));
            if (runtimeContext.get("agent_workflow_context") instanceof Map<?, ?> awc) {
                copyStringKeys(workflowReqParams, awc.get(WorkflowConstants.WORKFLOW_REQ_PARAMS_KEY));
            }
        }
        return workflowReqParams;
    }

    private static void copyStringKeys(Map<String, Object> target, Object rawParams) {
        if (!(rawParams instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            target.put(String.valueOf(entry.getKey()), entry.getValue());
        }
    }

    private static boolean enableHistory(Map<String, Object> workflowReqParams) {
        Object enableHistoryObj = workflowReqParams.getOrDefault("enable_history", true);
        return !Boolean.FALSE.equals(enableHistoryObj)
                && !"false".equalsIgnoreCase(String.valueOf(enableHistoryObj));
    }

    private void applyWorkflowSequence(Object rawSequence, String globalKey) {
        if (!(rawSequence instanceof List<?> sequenceList)) {
            return;
        }
        List<String> validWorkflows = new ArrayList<>();
        for (Object workflowId : sequenceList) {
            WorkflowContext workflowContext = getContextManager()
                    .getWorkflowContextById(String.valueOf(workflowId), WorkflowType.GENERAL);
            if (workflowContext != null) {
                validWorkflows.add(String.valueOf(workflowId));
            }
        }
        if (!validWorkflows.isEmpty()) {
            getContextManager().setGlobalVariables(globalKey, validWorkflows);
        }
    }

    private Optional<Task> getNextWorkflow(Message message) {
        ControllerContextRef controllerContext = new ControllerContextRef(getContextManager());
        Object validSequenceRaw = getContextManager().getGlobalVariables(
                WorkflowConstants.VALID_WORKFLOW_SEQUENCE_KEY, null);
        Object activeWorkflowsRaw = getContextManager().getGlobalVariables(
                WorkflowConstants.ACTIVE_WORKFLOWS_KEY, null);
        List<String> validSequence = toStringList(validSequenceRaw);
        List<String> activeWorkflows = toStringList(activeWorkflowsRaw);
        boolean forceDefaultWorkflow = checkForceDefaultWorkflow(message);

        Optional<Task> firstWorkflowTask = getFirstSequenceWorkflow(validSequence, controllerContext, message);
        if (firstWorkflowTask.isPresent()) {
            return firstWorkflowTask;
        }

        Optional<Task> intentResult = handleUserInputIntent(message, activeWorkflows, forceDefaultWorkflow);
        if (intentResult.isPresent()) {
            return intentResult;
        }

        Optional<Task> defaultResult = tryDefaultWorkflowForUserInput(message);
        if (defaultResult.isPresent()) {
            return defaultResult;
        }

        if (shouldWaitForInterruptWorkflow(message)) {
            return Optional.empty();
        }

        if (taskQueue.isPendingTaskEmpty()) {
            return getSequentialWorkflows(validSequence, controllerContext, message);
        }
        return Optional.empty();
    }

    private boolean checkForceDefaultWorkflow(Message message) {
        Map<String, Object> runtimeContext = asMap(message.getRuntimeData().get("runtime_context"));
        if (runtimeContext == null) {
            return false;
        }
        Object awc = runtimeContext.get("agent_workflow_context");
        if (!(awc instanceof Map<?, ?> map)) {
            return false;
        }
        Object force = map.get("force_default_workflow");
        return Boolean.TRUE.equals(force) || "true".equalsIgnoreCase(String.valueOf(force));
    }

    private Optional<Task> handleUserInputIntent(Message message, List<String> activeWorkflows,
            boolean forceDefaultWorkflow) {
        boolean isUserInputOrStartCompletion = message.getMessageType() == MessageType.USER_INPUT
                || isStartWorkflowCompletionMessage(message);
        if (!isUserInputOrStartCompletion || forceDefaultWorkflow) {
            return Optional.empty();
        }

        // v1: PE Agent routing off (deviation #4) — fall through to intent-based workflow
        Optional<Task> intentWorkflowTask = tryGetIntentWorkflow(activeWorkflows);
        if (intentWorkflowTask.isPresent()) {
            return intentWorkflowTask;
        }

        Optional<Task> defaultWorkflowTask = getDefaultWorkflow(message);
        if (defaultWorkflowTask.isPresent()) {
            return defaultWorkflowTask;
        }

        if (getPlanConfig() != null && getPlanConfig().getParentAgentMetadata() != null) {
            return ruleModule.createHandoffFatherAgentTask(getTaskId());
        }
        return Optional.empty();
    }

    private Optional<Task> tryDefaultWorkflowForUserInput(Message message) {
        if (message.getMessageType() != MessageType.USER_INPUT) {
            return Optional.empty();
        }
        return getDefaultWorkflow(message);
    }

    private boolean shouldWaitForInterruptWorkflow(Message message) {
        if (message.getMessageType() != MessageType.WORKFLOW_COMPLETION) {
            return false;
        }
        return !taskQueue.isPendingTaskEmpty();
    }

    private Optional<Task> tryGetIntentWorkflow(List<String> activeWorkflows) {
        boolean useIntent = !getContextManager().isEndWorkflowCompleted();
        boolean taskEnd = getContextManager().isTaskEnd();
        if (useIntent && !taskEnd) {
            return getIntentBasedWorkflow(activeWorkflows, lastMessage, false);
        }
        return Optional.empty();
    }

    private Optional<Task> getSequentialWorkflows(List<String> validSequence,
            ControllerContextRef controllerContext, Message message) {
        Optional<Task> workflowTask = getNextSequenceWorkflow(validSequence, controllerContext, message);
        if (workflowTask.isPresent()) {
            return workflowTask;
        }
        Optional<Task> endWorkflowTask = getEndWorkflow(validSequence, null, controllerContext, message);
        if (endWorkflowTask.isPresent()) {
            return endWorkflowTask;
        }
        getContextManager().markTaskEnd();
        return Optional.empty();
    }

    private Optional<Task> getFirstSequenceWorkflow(List<String> validSequence,
            ControllerContextRef controllerContext, Message message) {
        if (validSequence == null || validSequence.isEmpty()) {
            return Optional.empty();
        }
        if (controllerContext.getCurrentWorkflowIndex() != 0) {
            return Optional.empty();
        }
        String firstWorkflowId = validSequence.get(0);
        if (getContextManager().isGeneralWorkflowRunning(firstWorkflowId)
                || getContextManager().isGeneralWorkflowCompleted(firstWorkflowId)) {
            return Optional.empty();
        }
        return ruleModule.createWorkflowStartTask(message, firstWorkflowId, WorkflowType.GENERAL);
    }

    private Optional<Task> getNextSequenceWorkflow(List<String> validSequence,
            ControllerContextRef controllerContext, Message message) {
        if (validSequence == null || validSequence.isEmpty()) {
            return Optional.empty();
        }
        int currentIndex = controllerContext.getCurrentWorkflowIndex();
        if (currentIndex >= validSequence.size()) {
            return Optional.empty();
        }
        String currentWorkflowId = validSequence.get(currentIndex);
        if (currentIndex > 0) {
            String previousWorkflowId = validSequence.get(currentIndex - 1);
            if (!getContextManager().isGeneralWorkflowCompleted(previousWorkflowId)) {
                return Optional.empty();
            }
        }
        if (getContextManager().isGeneralWorkflowRunning(currentWorkflowId)) {
            if (getContextManager().isGeneralWorkflowCompleted(currentWorkflowId)) {
                controllerContext.setCurrentWorkflowIndex(currentIndex + 1);
                return getNextSequenceWorkflow(validSequence, controllerContext, message);
            }
            return Optional.empty();
        }
        return ruleModule.createWorkflowStartTask(message, currentWorkflowId, WorkflowType.GENERAL);
    }

    private Optional<Task> getDefaultWorkflow(Message message) {
        Optional<WorkflowContext> defaultWorkflowContext = getContextManager().getDefaultWorkflowContexts();
        if (defaultWorkflowContext.isPresent()) {
            String detectedWorkflowId = defaultWorkflowContext.get().getWorkflowId();
            if (detectedWorkflowId != null) {
                return ruleModule.createWorkflowStartTask(
                        message, detectedWorkflowId, WorkflowType.DEFAULT);
            }
        }
        return Optional.empty();
    }

    private Optional<Task> getIntentBasedWorkflow(List<String> activeWorkflows, Message message, boolean globalOnly) {
        try {
            String latestIntent = taskQueue.getLatestIntent().orElse(null);
            intentionDetectModule.invoke(activeWorkflows, getTaskId(), globalOnly, latestIntent);

            Optional<String> detectedIntentName = getContextManager().getLatestIntent();

            if (detectedIntentName.isPresent()
                    && intentionDetectModule.getGlobalIntent2CategoryMap().containsKey(detectedIntentName.get())) {
                return getHandleGlobalIntentWorkflow(detectedIntentName.get(), message);
            }

            if (detectedIntentName.isPresent()
                    && intentionDetectModule.getCategory2ChildIdMap().containsKey(detectedIntentName.get())) {
                return getHandleHandoffAgentIntent(detectedIntentName.get(), message);
            }

            Optional<WorkflowContext> workflowContext =
                    getContextManager().getWorkflowContextByNameAndType(detectedIntentName.orElse(null));
            if (workflowContext.isPresent()) {
                String detectedWorkflowId = workflowContext.get().getWorkflowId();
                if (detectedWorkflowId != null) {
                    return ruleModule.createWorkflowStartTask(
                            message, detectedWorkflowId, WorkflowType.GENERAL);
                }
            }
        } catch (ControllerExecutionException | IllegalStateException e) {
            // oracle controller_planner: 重抛 JiuWenBaseException(CONTROLLER_INTENT_DETECTION_ERROR, 103104)
            throw new ControllerExecutionException(ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR,
                    ControllerReasonCode.CONTROLLER_INTENT_DETECTION_ERROR.format(
                            "Error during intent detection: " + e.getMessage()), e);
        }
        return Optional.empty();
    }

    private Optional<Task> getHandleGlobalIntentWorkflow(String globalIntentName, Message message) {
        if (getPlanConfig() == null || getPlanConfig().getGlobalIntents() == null) {
            return Optional.empty();
        }
        for (GlobalIntentConfig globalIntent : getPlanConfig().getGlobalIntents()) {
            if (!globalIntentName.equals(globalIntent.getName())) {
                continue;
            }
            if (globalIntent.getHandlerType() != null) {
                return ruleModule.createGlobalIntentTask(globalIntent, getTaskId());
            }
            break;
        }
        return Optional.empty();
    }

    private Optional<Task> getEndWorkflow(List<String> validSequence, Task intentWorkflowTask,
            ControllerContextRef controllerContext, Message message) {
        if (!shouldExecuteEndWorkflow(validSequence, intentWorkflowTask, controllerContext)) {
            return Optional.empty();
        }
        Optional<WorkflowContext> endWorkflowContext = getContextManager().getEndWorkflowContexts();
        if (endWorkflowContext.isEmpty()) {
            return Optional.empty();
        }
        return ruleModule.createWorkflowStartTask(
                message, endWorkflowContext.get().getWorkflowId(), WorkflowType.END);
    }

    private boolean shouldExecuteEndWorkflow(List<String> workflowSequence, Task intentWorkflowTask,
            ControllerContextRef controllerContext) {
        if (getPlanConfig() == null || getPlanConfig().getEndWorkflow() == null) {
            return false;
        }
        if (getContextManager().isEndWorkflowExecuted()
                || getContextManager().isEndWorkflowCompleted()) {
            return false;
        }
        if (workflowSequence != null && !workflowSequence.isEmpty()) {
            if (controllerContext.getCurrentWorkflowIndex() >= workflowSequence.size()) {
                return true;
            }
            for (String workflowId : workflowSequence) {
                if (!getContextManager().isGeneralWorkflowCompleted(workflowId)) {
                    return false;
                }
            }
            getContextManager().markEndWorkflowExecuted();
            return true;
        }
        return intentWorkflowTask == null;
    }

    private boolean isStartWorkflowCompletionMessage(Message message) {
        if (message.getMessageType() == MessageType.WORKFLOW_COMPLETION
                && message.getContent() instanceof Map<?, ?> content) {
            Object workflowType = content.get("workflow_type");
            return workflowType != null
                    && String.valueOf(workflowType).equals(String.valueOf(WorkflowType.START.getValue()));
        }
        return false;
    }

    private Optional<Task> getHandleHandoffAgentIntent(String detectedIntentClass, Message message) {
        String childId = intentionDetectModule.getCategory2ChildIdMap().get(detectedIntentClass);
        if (childId != null && getPlanConfig() != null
                && getPlanConfig().getChildAgentsMetadata() != null) {
            for (AgentMetadata childAgent : getPlanConfig().getChildAgentsMetadata()) {
                if (childId.equals(childAgent.getId())) {
                    return ruleModule.createHandoffChildAgentTask(childAgent, getTaskId());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code _has_pe_agent} parity — v1 returns false (PE routing off).
     *
     * @return always {@code false} in v1
     * @since 0.1.1
     */
    public boolean hasPeAgent() {
        return false;
    }

    @Override
    public Optional<TaskQueue> getTaskQueue() {
        return Optional.of(taskQueue);
    }

    /**
     * ruleModule.
     *
     * @return rule module
     * @since 0.1.1
     */
    public RuleModule getRuleModule() {
        return ruleModule;
    }

    /**
     * intentionDetectModule.
     *
     * @return intention detect module
     * @since 0.1.1
     */
    public IntentionDetectModule getIntentionDetectModule() {
        return intentionDetectModule;
    }

    /**
     * Mutable view of the controller context's workflow index, mirroring the Python planner's
     * direct {@code controller_context.current_workflow_index} mutation.
     *
     * @since 0.1.1
     */
    private static final class ControllerContextRef {
        private final ContextManager contextManager;

        private ControllerContextRef(ContextManager contextManager) {
            this.contextManager = contextManager;
        }

        private int getCurrentWorkflowIndex() {
            return contextManager.getWorkflowIndex();
        }

        private void setCurrentWorkflowIndex(int index) {
            contextManager.updateWorkflowIndex(index);
        }
    }

    private static List<String> toStringList(Object raw) {
        List<String> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }
}
