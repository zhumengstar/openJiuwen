/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;

/**
 * Workflow executor abstraction consumed by {@code WorkflowHandler} — the controller slice
 * never touches the §3 node engine directly; hosts wire a graph executor
 * ({@code WorkflowGraphControllerWorkflowExecutor}) running the core {@code Workflow} graph
 * (IR loading + assembly belong to the host's §4 assembly).
 *
 * @since 0.1.1
 */
public interface ControllerWorkflowExecutor {
    /**
     * Create a fresh workflow run (Python {@code create_workflow_instance} parity).
     *
     * @param context workflow context
     * @param conversationId conversation id
     * @return workflow run
     * @since 0.1.1
     */
    WorkflowRun createRun(WorkflowContext context, String conversationId);

    /**
     * Resume an interrupted workflow run from its checkpoint (Python {@code resume} parity).
     *
     * @param context workflow context carrying the checkpoint in {@code state}
     * @param conversationId conversation id
     * @param checkpoint workflow checkpoint (Python {@code WorkflowState}), may be null
     * @return workflow run
     * @since 0.1.1
     */
    WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint);
}
