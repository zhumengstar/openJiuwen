/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;

/**
 * Host-injected graph assembly hook: {@code WorkflowContext} → core {@link Workflow} graph.
 * The host wires §4 IR assembly ({@code IrWorkflowGraphAssembler}) or a test/demo builder
 * (hand-written {@code new Workflow()} graphs with {@code Flow*Node} components) — the
 * executor never assembles IR itself.
 *
 * @since 0.1.2
 */
public interface GraphWorkflowAssembler {
    /**
     * Assemble the executable workflow graph for a workflow context.
     *
     * @param context workflow context of the current run
     * @return the executable graph, never null
     * @since 0.1.2
     */
    Workflow assemble(WorkflowContext context);
}
