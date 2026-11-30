/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Workflow-related constant keys of the controller, mirroring the Python
 * {@code jiuwen/controller/common/constants.py:WorkflowConstants}.
 *
 * @since 0.1.1
 */
public final class WorkflowConstants {
    /**
     * The user query key ({@code query}).
     */
    public static final String QUERY = "query";

    /**
     * Workflow request parameters key ({@code workflow_req_params}).
     */
    public static final String WORKFLOW_REQ_PARAMS_KEY = "workflow_req_params";

    /**
     * Valid workflow sequence key ({@code valid_workflow_sequence}).
     */
    public static final String VALID_WORKFLOW_SEQUENCE_KEY = "valid_workflow_sequence";

    /**
     * Workflow sequence key ({@code workflow_sequence}).
     */
    public static final String SEQUENCE_WORKFLOWS_KEY = "workflow_sequence";

    /**
     * Active workflows key ({@code active_workflows}).
     */
    public static final String ACTIVE_WORKFLOWS_KEY = "active_workflows";

    /**
     * Start workflow executed flag ({@code start_workflow_executed}).
     */
    public static final String START_WORKFLOW_EXECUTED_KEY = "start_workflow_executed";

    /**
     * Start workflow completed flag ({@code start_workflow_completed}).
     */
    public static final String START_WORKFLOW_COMPLETED_KEY = "start_workflow_completed";

    /**
     * Controller global variables key ({@code controller_global_variables}).
     */
    public static final String CONTROLLER_GLOBAL_VARIABLES_KEY = "controller_global_variables";

    /**
     * Workflow fixed response key ({@code response}).
     */
    public static final String WORKFLOW_FIXED_RESPONSE = "response";

    /**
     * Intent key ({@code intent}).
     */
    public static final String INTENT = "intent";

    /**
     * Conversation id key ({@code conversation_id}).
     */
    public static final String CONVERSATION_ID = "conversation_id";

    /**
     * Python {@code jiuwen.plugin.models.param.WORKFLOW_PROMPT} — appended to the derived
     * workflow description (oracle {@code utils.py:466}).
     *
     * @since 0.1.1
     */
    public static final String WORKFLOW_PROMPT = "无需提供properties以外的参数信息";

    private WorkflowConstants() {
    }
}
