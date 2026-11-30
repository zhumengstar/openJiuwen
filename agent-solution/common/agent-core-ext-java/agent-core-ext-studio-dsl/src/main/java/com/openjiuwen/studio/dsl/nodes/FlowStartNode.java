/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowstart.FlowStartConfig;
import com.openjiuwen.studio.dsl.flowstart.FlowStartEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.store.ConversationValsStore;
import com.openjiuwen.studio.dsl.store.ConversationValsStores;

import java.util.Map;

/**
 * Public Studio start node — same construction style as agent-core-java {@code new Start()}.
 *
 * <pre>{@code
 * FlowStartNode start = new FlowStartNode("start", new FlowStartConfig(Map.of(), "start"));
 * workflow.setStartComp("start", start, schema, null);
 * }</pre>
 *
 * @since 0.1.1
 */
public final class FlowStartNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.start";

    private final FlowStartEngine engine;

    /**
     * FlowStartNode.
     *
     * @param nodeId node id
     * @param config start config
     */
    public FlowStartNode(String nodeId, FlowStartConfig config) {
        this(nodeId, config, null, ConversationValsStores.get());
    }

    /**
     * FlowStartNode.
     *
     * @param nodeId node id
     * @param config start config
     * @param workflowId workflow execution id (may be null)
     * @param valsStore conversation vals store
     */
    public FlowStartNode(
            String nodeId, FlowStartConfig config, String workflowId, ConversationValsStore valsStore) {
        super(nodeId, IR_TYPE);
        FlowStartConfig cfg = config == null ? new FlowStartConfig(Map.of(), nodeId) : config;
        ConversationValsStore store = valsStore == null ? ConversationValsStores.get() : valsStore;
        this.engine = new FlowStartEngine(nodeId, cfg, workflowId, store);
    }

    /**
     * From IR config map (codegen / host helpers).
     *
     * @param nodeId node id
     * @param configs IR configs
     * @return node
     */
    public static FlowStartNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowStartNode node = new FlowStartNode(nodeId, FlowStartConfig.fromNodeConfigs(configs, nodeId));
        node.applyExceptionProcess(configs);
        return node;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(engine.invoke(inputs, session));
    }
}
