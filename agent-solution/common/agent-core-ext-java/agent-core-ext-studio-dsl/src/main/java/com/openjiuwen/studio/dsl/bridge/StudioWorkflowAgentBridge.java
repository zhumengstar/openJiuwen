/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.bridge;

import com.openjiuwen.core.application.schema.WorkflowAgentConfig;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;

import java.util.List;
import java.util.Objects;

/**
 * Bridge helper (runtime library): wrap an assembled Studio {@link Workflow} as a
 * {@link WorkflowAgent} suitable for {@code JiuwenCoreAgentHandler} (FEAT-002 compatibility).
 *
 * <p>Handler construction stays in adapters / generated sample — this class must not depend on
 * {@code agent-service-adapters-*}.
 *
 * @since 0.1.1
 */
public final class StudioWorkflowAgentBridge {
    /**
     * studio workflow agent bridge.
     *
     * @return private result
     */
    private StudioWorkflowAgentBridge() {
        throw new AssertionError("no StudioWorkflowAgentBridge instances");
    }

    /**
     * to workflow agent.
     *
     * @param workflow Workflow value
     * @param agentId String value
     * @param description String value
     * @return WorkflowAgent result
     */
    public static WorkflowAgent toWorkflowAgent(Workflow workflow, String agentId, String description) {
        Objects.requireNonNull(workflow, "workflow");
        String id = agentId == null || agentId.isBlank() ? "studio-migrated-workflow" : agentId;
        String desc = description == null ? "" : description;
        WorkflowAgentConfig config = WorkflowAgentConfig.builder().id(id).description(desc).build();
        WorkflowAgent agent = new WorkflowAgent(config);
        agent.addWorkflows(List.of(workflow));
        return agent;
    }
}
