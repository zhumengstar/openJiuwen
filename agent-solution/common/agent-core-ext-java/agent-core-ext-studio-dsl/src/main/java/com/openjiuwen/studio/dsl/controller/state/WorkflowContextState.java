/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.state;

import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Slim state snapshot of a {@link WorkflowContext}, mirroring the Python
 * {@code jiuwen/controller/common/state.py:WorkflowContextState} dataclass.
 *
 * @since 0.1.1
 */
public class WorkflowContextState {
    private String workflowId;
    private String workflowName;
    private String description;
    private Map<String, Object> workflowParameters;
    private Object type; // WorkflowType numeric value (Integer), or a legacy string snapshot value
    private String status; // WorkflowStatus enum string value

    /**
     * Field parity with the Python dataclass.
     *
     * @param workflowId workflow id
     * @param workflowName workflow name
     * @param description description
     * @param workflowParameters parameters, may be null
     * @param type workflow type value (Integer) or legacy string value, may be null
     * @param status workflow status string value, may be null
     * @since 0.1.1
     */
    public WorkflowContextState(String workflowId, String workflowName, String description,
            Map<String, Object> workflowParameters, Object type, String status) {
        this.workflowId = workflowId;
        this.workflowName = workflowName;
        this.description = description;
        this.workflowParameters = workflowParameters;
        this.type = type;
        this.status = status;
    }

    /**
     * Python {@code WorkflowContextState.from_workflow_context} parity.
     *
     * @param context workflow context
     * @return state snapshot
     * @since 0.1.1
     */
    public static WorkflowContextState fromWorkflowContext(WorkflowContext context) {
        return new WorkflowContextState(
                context.getWorkflowId(),
                context.getWorkflowName(),
                context.getDescription(),
                context.getWorkflowParameters(),
                context.getType() == null ? null : context.getType().getValue(),
                context.getStatus() == null ? null : context.getStatus().getValue());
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
     * @return description
     * @since 0.1.1
     */
    public String getDescription() {
        return description;
    }

    /**
     * workflowParameters.
     *
     * @return parameters, may be null
     * @since 0.1.1
     */
    public Map<String, Object> getWorkflowParameters() {
        return workflowParameters;
    }

    /**
     * type.
     *
     * @return workflow type value (Integer), or a legacy string value, may be null
     * @since 0.1.1
     */
    public Object getType() {
        return type;
    }

    /**
     * status.
     *
     * @return workflow status string value, may be null
     * @since 0.1.1
     */
    public String getStatus() {
        return status;
    }

    /**
     * Serialize to a map (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("workflow_id", workflowId);
        map.put("workflow_name", workflowName);
        map.put("description", description);
        map.put("workflow_parameters", workflowParameters);
        map.put("type", type);
        map.put("status", status);
        return map;
    }

    /**
     * Deserialize from a map. {@code type} is read verbatim (numeric snapshot value or legacy
     * string) so {@link #resolveType()} can accept both shapes.
     *
     * @param map serialized map, may be null
     * @return restored state or empty
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Optional<WorkflowContextState> fromDict(Map<String, Object> map) {
        if (map == null) {
            return Optional.empty();
        }
        return Optional.of(new WorkflowContextState(
                str(map.get("workflow_id")).orElse(null),
                str(map.get("workflow_name")).orElse(null),
                str(map.get("description")).orElse(null),
                map.get("workflow_parameters") instanceof Map<?, ?> params
                        ? (Map<String, Object>) params : null,
                map.get("type"),
                str(map.get("status")).orElse(null)));
    }

    /**
     * Resolve the workflow type for queue restoration (Python
     * {@code TaskQueue._create_task_from_state}: {@code WorkflowType(workflow_type)}).
     *
     * <p>Accepts both snapshot shapes — the numeric value written by
     * {@link #fromWorkflowContext} and the legacy string value.</p>
     *
     * @return workflow type, defaults to {@link WorkflowType#GENERAL}
     * @since 0.1.1
     */
    public WorkflowType resolveType() {
        if (type == null) {
            return WorkflowType.GENERAL;
        }
        if (type instanceof Number number) {
            return WorkflowType.fromValue(number.intValue()).orElse(WorkflowType.GENERAL);
        }
        try {
            return WorkflowType.fromValue(Integer.parseInt(String.valueOf(type).trim()))
                    .orElse(WorkflowType.GENERAL);
        } catch (NumberFormatException e) {
            return WorkflowType.GENERAL;
        }
    }

    private static Optional<String> str(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }
}
