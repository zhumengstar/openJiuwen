/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.context;

import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Workflow context of a controller agent, mirroring the Python
 * {@code jiuwen/controller/context_manager/workflow_context.py:WorkflowContext} dataclass.
 *
 * <p>{@code state} carries the workflow runtime checkpoint (Python {@code WorkflowState}):
 * opaque to the controller, produced/consumed by the workflow executor ({@code WorkflowRun}
 * implementations). {@code workflow_ir} stays a raw map so host assembly layers can rebuild
 * executors from it (Python holds the IR dict the same way).</p>
 *
 * @since 0.1.1
 */
public class WorkflowContext {
    private String workflowId;
    private String workflowName;
    private String description;
    private WorkflowStatus status = WorkflowStatus.PENDING;
    private NodeExecutionInfo currentNodeInfo;
    private Map<String, Object> workflowIr;
    private Map<String, Object> workflowParameters;
    private ActionAfterCompletionType actionAfterCompletion;
    private Object state;
    private WorkflowType type;
    private String configName;
    private String intentName;
    private String intentDescription;
    private Function<String, Map<String, Object>> childIrLoader;

    /**
     * Python {@code WorkflowContext} field parity.
     *
     * @param workflowId workflow id
     * @param workflowName workflow name
     * @param description workflow description
     * @param status status
     * @param currentNodeInfo current node info, may be null
     * @param workflowIr raw IR map, may be null
     * @param workflowParameters parameters, may be null
     * @param actionAfterCompletion action after completion, may be null
     * @param state workflow runtime checkpoint, may be null
     * @param type workflow type, may be null
     * @param configName config name, may be null
     * @param intentName intent name, may be null
     * @param intentDescription intent description, may be null
     * @since 0.1.1
     */
    public WorkflowContext(String workflowId, String workflowName, String description, WorkflowStatus status,
            NodeExecutionInfo currentNodeInfo, Map<String, Object> workflowIr, Map<String, Object> workflowParameters,
            ActionAfterCompletionType actionAfterCompletion, Object state, WorkflowType type, String configName,
            String intentName, String intentDescription) {
        this.workflowId = workflowId;
        this.workflowName = workflowName;
        this.description = description;
        this.status = status;
        this.currentNodeInfo = currentNodeInfo;
        this.workflowIr = workflowIr;
        this.workflowParameters = workflowParameters;
        this.actionAfterCompletion = actionAfterCompletion;
        this.state = state;
        this.type = type;
        this.configName = configName;
        this.intentName = intentName;
        this.intentDescription = intentDescription;
    }

    /**
     * workflowId.
     *
     * @return workflow id
     * @since 0.1.1
     */
    public String getWorkflowId() {
        return workflowId;
    }

    /**
     * workflowName.
     *
     * @return workflow name
     * @since 0.1.1
     */
    public String getWorkflowName() {
        return workflowName;
    }

    /**
     * description.
     *
     * @return workflow description
     * @since 0.1.1
     */
    public String getDescription() {
        return description;
    }

    /**
     * status.
     *
     * @return workflow status
     * @since 0.1.1
     */
    public WorkflowStatus getStatus() {
        return status;
    }

    /**
     * Sets status.
     *
     * @param status workflow status
     * @since 0.1.1
     */
    public void setStatus(WorkflowStatus status) {
        this.status = status;
    }

    /**
     * currentNodeInfo.
     *
     * @return current node info, may be null
     * @since 0.1.1
     */
    public NodeExecutionInfo getCurrentNodeInfo() {
        return currentNodeInfo;
    }

    /**
     * Sets currentNodeInfo.
     *
     * @param currentNodeInfo current node info, may be null
     * @since 0.1.1
     */
    public void setCurrentNodeInfo(NodeExecutionInfo currentNodeInfo) {
        this.currentNodeInfo = currentNodeInfo;
    }

    /**
     * workflowIr.
     *
     * @return raw IR map, may be null
     * @since 0.1.1
     */
    public Map<String, Object> getWorkflowIr() {
        return workflowIr;
    }

    /**
     * Sets workflowIr.
     *
     * @param workflowIr raw IR map, may be null
     * @since 0.1.1
     */
    public void setWorkflowIr(Map<String, Object> workflowIr) {
        this.workflowIr = workflowIr;
    }

    /**
     * workflowParameters.
     *
     * @return workflow parameters, may be null
     * @since 0.1.1
     */
    public Map<String, Object> getWorkflowParameters() {
        return workflowParameters;
    }

    /**
     * Sets workflowParameters.
     *
     * @param workflowParameters workflow parameters, may be null
     * @since 0.1.1
     */
    public void setWorkflowParameters(Map<String, Object> workflowParameters) {
        this.workflowParameters = workflowParameters;
    }

    /**
     * actionAfterCompletion.
     *
     * @return action after completion, may be null
     * @since 0.1.1
     */
    public ActionAfterCompletionType getActionAfterCompletion() {
        return actionAfterCompletion;
    }

    /**
     * Sets actionAfterCompletion.
     *
     * @param actionAfterCompletion action after completion, may be null
     * @since 0.1.1
     */
    public void setActionAfterCompletion(ActionAfterCompletionType actionAfterCompletion) {
        this.actionAfterCompletion = actionAfterCompletion;
    }

    /**
     * state.
     *
     * @return workflow runtime checkpoint, may be null
     * @since 0.1.1
     */
    public Object getState() {
        return state;
    }

    /**
     * Sets state.
     *
     * @param state workflow runtime checkpoint, may be null
     * @since 0.1.1
     */
    public void setState(Object state) {
        this.state = state;
    }

    /**
     * type.
     *
     * @return workflow type, may be null
     * @since 0.1.1
     */
    public WorkflowType getType() {
        return type;
    }

    /**
     * Sets type.
     *
     * @param type workflow type, may be null
     * @since 0.1.1
     */
    public void setType(WorkflowType type) {
        this.type = type;
    }

    /**
     * configName.
     *
     * @return config name, may be null
     * @since 0.1.1
     */
    public String getConfigName() {
        return configName;
    }

    /**
     * Sets configName.
     *
     * @param configName config name, may be null
     * @since 0.1.1
     */
    public void setConfigName(String configName) {
        this.configName = configName;
    }

    /**
     * intentName.
     *
     * @return intent name, may be null
     * @since 0.1.1
     */
    public String getIntentName() {
        return intentName;
    }

    /**
     * Sets intentName.
     *
     * @param intentName intent name, may be null
     * @since 0.1.1
     */
    public void setIntentName(String intentName) {
        this.intentName = intentName;
    }

    /**
     * intentDescription.
     *
     * @return intent description, may be null
     * @since 0.1.1
     */
    public String getIntentDescription() {
        return intentDescription;
    }

    /**
     * Sets intentDescription.
     *
     * @param intentDescription intent description, may be null
     * @since 0.1.1
     */
    public void setIntentDescription(String intentDescription) {
        this.intentDescription = intentDescription;
    }

    /**
     * 子工作流 IR 加载器：{@code configs.reference.path → IR map}。挂载期由
     * {@code ControllerConfig} 派生（bundle irSource），随本上下文传到图装配器
     * （{@code IrWorkflowGraphAssembler}）；不参与 {@link #toDict()} 快照序列化。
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
     * Serialize to a map (snake_case keys) for state snapshots.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("workflow_id", workflowId);
        map.put("workflow_name", workflowName);
        map.put("description", description);
        map.put("status", status == null ? null : status.getValue());
        map.put("current_node_info", currentNodeInfo == null ? null : currentNodeInfo.toDict());
        map.put("workflow_ir", workflowIr);
        map.put("workflow_parameters", workflowParameters);
        map.put("action_after_completion",
                actionAfterCompletion == null ? null : actionAfterCompletion.getValue());
        map.put("state", state);
        map.put("type", type == null ? null : type.getValue());
        map.put("config_name", configName);
        map.put("intent_name", intentName);
        map.put("intent_description", intentDescription);
        return map;
    }

    /**
     * Deserialize from a map.
     *
     * @param map serialized workflow context, may be null
     * @return restored context or empty
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Optional<WorkflowContext> fromDict(Map<String, Object> map) {
        if (map == null) {
            return Optional.empty();
        }
        WorkflowContext context = new WorkflowContext(
                str(map.get("workflow_id")).orElse(null),
                str(map.get("workflow_name")).orElse(null),
                str(map.get("description")).orElse(null),
                WorkflowStatus.fromString(str(map.get("status")).orElse(null)),
                NodeExecutionInfo.fromDict(asMap(map.get("current_node_info"))).orElse(null),
                asMap(map.get("workflow_ir")),
                asMap(map.get("workflow_parameters")),
                ActionAfterCompletionType.fromString(str(map.get("action_after_completion")).orElse(null)).orElse(null),
                map.get("state"),
                WorkflowType.fromValue(intOf(map.get("type"))).orElse(null),
                str(map.get("config_name")).orElse(null),
                str(map.get("intent_name")).orElse(null),
                str(map.get("intent_description")).orElse(null));
        return Optional.of(context);
    }

    private static Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }

    private static int intOf(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }
}
