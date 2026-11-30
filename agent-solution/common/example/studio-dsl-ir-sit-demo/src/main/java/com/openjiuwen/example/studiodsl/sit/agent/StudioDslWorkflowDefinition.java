/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.agent;

import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.bridge.StudioWorkflowAgentBridge;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

/**
 * Pure Java definition for the Studio IR workflow used by the SIT runtime.
 *
 * @since 2026-09-28
 */
public final class StudioDslWorkflowDefinition {
    private static final String AGENT_ID = "studio-dsl-ir-sit";

    private StudioDslWorkflowDefinition() {
    }

    /**
     * Loads Studio IR and bridges the assembled workflow to a core workflow agent.
     *
     * @param irJson Studio IR JSON
     * @return workflow agent ready for runtime hosting
     */
    public static WorkflowAgent fromJson(String irJson) {
        Workflow workflow = StudioIrSdk.loadWorkflowJson(irJson);
        return StudioWorkflowAgentBridge.toWorkflowAgent(
                workflow, AGENT_ID, "FEAT-031 section 4 no-LLM IR fixture");
    }
}
