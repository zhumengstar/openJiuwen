/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.WorkflowComponent;

import java.util.Iterator;
import java.util.List;
import java.util.logging.Logger;

/**
 * Placeholder when a {@code workflowComposite} child IR is missing from export/bundle (FEAT-031 §4):
 * parent assembly succeeds after WARN; the child unit is not assembled.
 *
 * @since 0.1.1
 */
public final class SkippedSubWorkflowComponent extends WorkflowComponent {
    private static final Logger LOG = Logger.getLogger(SkippedSubWorkflowComponent.class.getName());

    private final String nodeId;
    private final String referencePath;
    private final String workflowId;

    /**
     * Creates a new SkippedSubWorkflowComponent instance.
     *
     * @param nodeId String value
     * @param referencePath String value
     * @param workflowId String value
     */
    public SkippedSubWorkflowComponent(String nodeId, String referencePath, String workflowId) {
        this.nodeId = nodeId == null ? "" : nodeId;
        this.referencePath = referencePath == null ? "" : referencePath;
        this.workflowId = workflowId == null ? "" : workflowId;
    }

    /**
     * node id.
     *
     * @return String result
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * reference path.
     *
     * @return String result
     */
    public String referencePath() {
        return referencePath;
    }

    /**
     * warn and create.
     *
     * @param nodeId String value
     * @param referencePath String value
     * @param workflowId String value
     * @return SkippedSubWorkflowComponent result
     */
    static SkippedSubWorkflowComponent warnAndCreate(
            String nodeId, String referencePath, String workflowId) {
        String msg =
                "WARN missing sub-workflow: workflow_id="
                        + workflowId
                        + " node="
                        + nodeId
                        + " configs.reference.path="
                        + referencePath
                        + "; skipped (not an assemble failure)";
        LOG.warning(msg);
        return new SkippedSubWorkflowComponent(nodeId, referencePath, workflowId);
    }

    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        throw new IrAssembleException(
                "IR_SUBWORKFLOW_MISSING",
                "sub-workflow was skipped at assemble time: workflow_id="
                        + workflowId
                        + " node="
                        + nodeId
                        + " path="
                        + referencePath);
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return List.of(invoke(inputs, session, context)).iterator();
    }
}
