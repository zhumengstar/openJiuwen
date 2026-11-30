/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableConfig;
import com.openjiuwen.studio.dsl.flowsetvariable.FlowSetVariableEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.store.ConversationValsStore;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import java.util.Map;

/**
 * Public Studio setVariable node — construct and {@code workflow.addWorkflowComp(...)} like core.
 *
 * <pre>{@code
 * WorkflowVariableScope scope = new WorkflowVariableScope();
 * FlowSetVariableNode sv = new FlowSetVariableNode("sv", config, scope, "wf-1");
 * workflow.addWorkflowComp("sv", sv, schema, null);
 * }</pre>
 *
 * @since 0.1.1
 */
public final class FlowSetVariableNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.setVariable";

    private final FlowSetVariableEngine engine;

    /**
     * FlowSetVariableNode.
     *
     * @param nodeId node id
     * @param config variable mapping config
     * @param variableScope per-workflow variable scope
     * @param workflowId workflow execution id
     */
    public FlowSetVariableNode(
            String nodeId,
            FlowSetVariableConfig config,
            WorkflowVariableScope variableScope,
            String workflowId) {
        this(nodeId, config, variableScope, workflowId, ConversationValsStores.get());
    }

    /**
     * FlowSetVariableNode.
     *
     * @param nodeId node id
     * @param config config
     * @param variableScope variable scope
     * @param workflowId workflow id
     * @param valsStore conversation store
     */
    public FlowSetVariableNode(
            String nodeId,
            FlowSetVariableConfig config,
            WorkflowVariableScope variableScope,
            String workflowId,
            ConversationValsStore valsStore) {
        super(nodeId, IR_TYPE);
        FlowSetVariableConfig cfg = config == null ? FlowSetVariableConfig.fromNodeConfigs(Map.of()) : config;
        WorkflowVariableScope scope = variableScope == null ? new WorkflowVariableScope() : variableScope;
        ConversationValsStore store = valsStore == null ? ConversationValsStores.get() : valsStore;
        this.engine = new FlowSetVariableEngine(cfg, scope, workflowId, store);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId node id
     * @param configs IR configs
     * @param variableScope scope
     * @param workflowId workflow id
     * @return node
     */
    public static FlowSetVariableNode fromConfigs(
            String nodeId,
            Map<String, Object> configs,
            WorkflowVariableScope variableScope,
            String workflowId) {
        FlowSetVariableNode node = new FlowSetVariableNode(
                nodeId, FlowSetVariableConfig.fromNodeConfigs(configs), variableScope, workflowId);
        node.applyExceptionProcess(configs);
        return node;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        engine.invoke(inputs, session);
        return NodePayload.ofFields(Map.of());
    }
}
