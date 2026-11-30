/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Controller configuration of a controller agent, mirroring the Python
 * {@code jiuwen/controller/common/config.py:ControllerConfig} dataclass (which extends
 * {@code BasePlanConfig} with {@code task_id / plan_mode / max_iterations / model /
 * chat_history_max_turn}).
 *
 * <p>Python {@code model} (a BaseModel) is carried as an opaque {@link Object} here; the
 * concrete LLM bridge is wired by the host (see the {@code IntentDetectionLlmDetector}
 * ModelInvoker in the intentdetection slice).</p>
 *
 * @since 0.1.1
 */
public class ControllerConfig {
    /**
     * Default user prompt of the intent classifier (Python {@code DEFAULT_USER_PROMPT}).
     */
    public static final String DEFAULT_USER_PROMPT =
            "你是一个功能分类器，你可以根据用户的请求提问，和相应的功能类别描述，选择正确的功能帮助用户解决问题。";

    private String taskId;
    private String planMode;
    private int maxIterations = 20;
    private Object model;
    private int chatHistoryMaxTurn = 20;
    private Object startWorkflow;
    private Object endWorkflow;
    private List<GlobalIntentConfig> globalIntents = new ArrayList<>();
    private List<Map<String, Object>> globalVariables = new ArrayList<>();
    private List<Map<String, Object>> inputVariables = new ArrayList<>();
    private List<Object> workflows = new ArrayList<>();
    private List<Object> globalWorkflows = new ArrayList<>();
    private List<Object> intentWorkflows = new ArrayList<>();
    private Object defaultWorkflow;
    private boolean specifyWorkflowOrder;
    private String userPrompt = DEFAULT_USER_PROMPT;
    private IntentIdentificationConfig intentIdentification;
    private AgentMetadata metadata = new AgentMetadata();
    private AgentMetadata parentAgentMetadata;
    private List<AgentMetadata> childAgentsMetadata = new ArrayList<>();
    private Function<String, Map<String, Object>> childIrLoader;

    /**
     * taskId.
     *
     * @return task id
     * @since 0.1.1
     */
    public String getTaskId() {
        return taskId;
    }

    /**
     * Sets taskId.
     *
     * @param taskId task id
     * @since 0.1.1
     */
    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    /**
     * planMode.
     *
     * @return plan mode, {@code "Controller"} for the controller mode
     * @since 0.1.1
     */
    public String getPlanMode() {
        return planMode;
    }

    /**
     * Sets planMode.
     *
     * @param planMode plan mode
     * @since 0.1.1
     */
    public void setPlanMode(String planMode) {
        this.planMode = planMode;
    }

    /**
     * maxIterations.
     *
     * @return max iterations, default 20
     * @since 0.1.1
     */
    public int getMaxIterations() {
        return maxIterations;
    }

    /**
     * Sets maxIterations.
     *
     * @param maxIterations max iterations
     * @since 0.1.1
     */
    public void setMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
    }

    /**
     * model.
     *
     * @return opaque LLM model handle, may be null
     * @since 0.1.1
     */
    public Object getModel() {
        return model;
    }

    /**
     * Sets model.
     *
     * @param model opaque LLM model handle, may be null
     * @since 0.1.1
     */
    public void setModel(Object model) {
        this.model = model;
    }

    /**
     * chatHistoryMaxTurn.
     *
     * @return chat history max turns, default 20
     * @since 0.1.1
     */
    public int getChatHistoryMaxTurn() {
        return chatHistoryMaxTurn;
    }

    /**
     * Sets chatHistoryMaxTurn.
     *
     * @param chatHistoryMaxTurn chat history max turns
     * @since 0.1.1
     */
    public void setChatHistoryMaxTurn(int chatHistoryMaxTurn) {
        this.chatHistoryMaxTurn = chatHistoryMaxTurn;
    }

    /**
     * startWorkflow.
     *
     * @return start workflow config (WorkflowConfig), may be null
     * @since 0.1.1
     */
    public Object getStartWorkflow() {
        return startWorkflow;
    }

    /**
     * Sets startWorkflow.
     *
     * @param startWorkflow start workflow config, may be null
     * @since 0.1.1
     */
    public void setStartWorkflow(Object startWorkflow) {
        this.startWorkflow = startWorkflow;
    }

    /**
     * endWorkflow.
     *
     * @return end workflow config (WorkflowConfig), may be null
     * @since 0.1.1
     */
    public Object getEndWorkflow() {
        return endWorkflow;
    }

    /**
     * Sets endWorkflow.
     *
     * @param endWorkflow end workflow config, may be null
     * @since 0.1.1
     */
    public void setEndWorkflow(Object endWorkflow) {
        this.endWorkflow = endWorkflow;
    }

    /**
     * globalIntents.
     *
     * @return global intent configs
     * @since 0.1.1
     */
    public List<GlobalIntentConfig> getGlobalIntents() {
        return globalIntents;
    }

    /**
     * Sets globalIntents.
     *
     * @param globalIntents global intent configs
     * @since 0.1.1
     */
    public void setGlobalIntents(List<GlobalIntentConfig> globalIntents) {
        this.globalIntents = globalIntents == null ? new ArrayList<>() : globalIntents;
    }

    /**
     * globalVariables.
     *
     * @return global variable maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> getGlobalVariables() {
        return globalVariables;
    }

    /**
     * Sets globalVariables.
     *
     * @param globalVariables global variable maps
     * @since 0.1.1
     */
    public void setGlobalVariables(List<Map<String, Object>> globalVariables) {
        this.globalVariables = globalVariables == null ? new ArrayList<>() : globalVariables;
    }

    /**
     * inputVariables.
     *
     * @return input variable maps
     * @since 0.1.1
     */
    public List<Map<String, Object>> getInputVariables() {
        return inputVariables;
    }

    /**
     * Sets inputVariables.
     *
     * @param inputVariables input variable maps
     * @since 0.1.1
     */
    public void setInputVariables(List<Map<String, Object>> inputVariables) {
        this.inputVariables = inputVariables == null ? new ArrayList<>() : inputVariables;
    }

    /**
     * globalWorkflows.
     *
     * @return global workflow configs (WorkflowConfig)
     * @since 0.1.1
     */
    public List<Object> getGlobalWorkflows() {
        return globalWorkflows;
    }

    /**
     * Sets globalWorkflows.
     *
     * @param globalWorkflows global workflow configs
     * @since 0.1.1
     */
    public void setGlobalWorkflows(List<Object> globalWorkflows) {
        this.globalWorkflows = globalWorkflows == null ? new ArrayList<>() : globalWorkflows;
    }

    /**
     * workflows — the general (GENERAL) workflow configs, mirroring the Python
     * {@code AgentConfig.workflows} list which ContextManager registers as
     * {@link com.openjiuwen.studio.dsl.controller.common.WorkflowType#GENERAL}.
     *
     * @return general workflow configs (WorkflowConfig)
     * @since 0.1.1
     */
    public List<Object> getWorkflows() {
        return workflows;
    }

    /**
     * Sets workflows.
     *
     * @param workflows general workflow configs
     * @since 0.1.1
     */
    public void setWorkflows(List<Object> workflows) {
        this.workflows = workflows == null ? new ArrayList<>() : workflows;
    }

    /**
     * intentWorkflows — workflow configs registered as
     * {@link com.openjiuwen.studio.dsl.controller.common.WorkflowType#INTENT}.
     *
     * @return intent workflow configs
     * @since 0.1.1
     */
    public List<Object> getIntentWorkflows() {
        return intentWorkflows;
    }

    /**
     * Sets intentWorkflows.
     *
     * @param intentWorkflows intent workflow configs
     * @since 0.1.1
     */
    public void setIntentWorkflows(List<Object> intentWorkflows) {
        this.intentWorkflows = intentWorkflows == null ? new ArrayList<>() : intentWorkflows;
    }

    /**
     * defaultWorkflow.
     *
     * @return default workflow config (WorkflowConfig), may be null
     * @since 0.1.1
     */
    public Object getDefaultWorkflow() {
        return defaultWorkflow;
    }

    /**
     * Sets defaultWorkflow.
     *
     * @param defaultWorkflow default workflow config, may be null
     * @since 0.1.1
     */
    public void setDefaultWorkflow(Object defaultWorkflow) {
        this.defaultWorkflow = defaultWorkflow;
    }

    /**
     * specifyWorkflowOrder.
     *
     * @return whether the workflow sequence is specified
     * @since 0.1.1
     */
    public boolean isSpecifyWorkflowOrder() {
        return specifyWorkflowOrder;
    }

    /**
     * Sets specifyWorkflowOrder.
     *
     * @param specifyWorkflowOrder whether the workflow sequence is specified
     * @since 0.1.1
     */
    public void setSpecifyWorkflowOrder(boolean specifyWorkflowOrder) {
        this.specifyWorkflowOrder = specifyWorkflowOrder;
    }

    /**
     * userPrompt.
     *
     * @return intent classifier user prompt, defaults to {@link #DEFAULT_USER_PROMPT}
     * @since 0.1.1
     */
    public String getUserPrompt() {
        return userPrompt;
    }

    /**
     * Sets userPrompt.
     *
     * @param userPrompt intent classifier user prompt
     * @since 0.1.1
     */
    public void setUserPrompt(String userPrompt) {
        this.userPrompt = userPrompt == null ? DEFAULT_USER_PROMPT : userPrompt;
    }

    /**
     * intentIdentification.
     *
     * @return intent identification config, may be null
     * @since 0.1.1
     */
    public IntentIdentificationConfig getIntentIdentification() {
        return intentIdentification;
    }

    /**
     * Sets intentIdentification.
     *
     * @param intentIdentification intent identification config, may be null
     * @since 0.1.1
     */
    public void setIntentIdentification(IntentIdentificationConfig intentIdentification) {
        this.intentIdentification = intentIdentification;
    }

    /**
     * metadata.
     *
     * @return agent metadata
     * @since 0.1.1
     */
    public AgentMetadata getMetadata() {
        return metadata;
    }

    /**
     * Sets metadata.
     *
     * @param metadata agent metadata
     * @since 0.1.1
     */
    public void setMetadata(AgentMetadata metadata) {
        this.metadata = metadata == null ? new AgentMetadata() : metadata;
    }

    /**
     * parentAgentMetadata.
     *
     * @return parent agent metadata, may be null
     * @since 0.1.1
     */
    public AgentMetadata getParentAgentMetadata() {
        return parentAgentMetadata;
    }

    /**
     * Sets parentAgentMetadata.
     *
     * @param parentAgentMetadata parent agent metadata, may be null
     * @since 0.1.1
     */
    public void setParentAgentMetadata(AgentMetadata parentAgentMetadata) {
        this.parentAgentMetadata = parentAgentMetadata;
    }

    /**
     * childAgentsMetadata.
     *
     * @return child agents metadata
     * @since 0.1.1
     */
    public List<AgentMetadata> getChildAgentsMetadata() {
        return childAgentsMetadata;
    }

    /**
     * Sets childAgentsMetadata.
     *
     * @param childAgentsMetadata child agents metadata
     * @since 0.1.1
     */
    public void setChildAgentsMetadata(List<AgentMetadata> childAgentsMetadata) {
        this.childAgentsMetadata = childAgentsMetadata == null ? new ArrayList<>() : childAgentsMetadata;
    }

    /**
     * 子工作流 IR 加载器（{@code configs.reference.path → IR map}）：挂载期由
     * {@code ControllerIrSource} 派生，随本配置传到运行时上下文
     * （{@code ContextManager} → {@code WorkflowContext} → {@code IrWorkflowGraphAssembler}），
     * 供 controller 挂载工作流里的 {@code workflowComposite} 子流在运行时装配。
     * 不参与 {@link #toDict()} 快照。
     *
     * @return 加载器；未注入时为 null（子流节点退化为 skip 占位）
     * @since 0.1.3
     */
    public Function<String, Map<String, Object>> getChildIrLoader() {
        return childIrLoader;
    }

    /**
     * Sets the child workflow IR loader.
     *
     * @param childIrLoader child IR loader, may be null
     * @since 0.1.3
     */
    public void setChildIrLoader(Function<String, Map<String, Object>> childIrLoader) {
        this.childIrLoader = childIrLoader;
    }

    /**
     * Flatten to a config map (Python dict shape, snake_case keys) for logging / debugging.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("task_id", taskId);
        map.put("plan_mode", planMode);
        map.put("max_iterations", maxIterations);
        map.put("chat_history_max_turn", chatHistoryMaxTurn);
        map.put("specify_workflow_order", specifyWorkflowOrder);
        map.put("user_prompt", userPrompt);
        map.put("metadata", metadata);
        map.put("intent_identification", intentIdentification);
        return map;
    }
}
