/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowaggregate.FlowAggregateConfig;
import com.openjiuwen.studio.dsl.flowaggregate.FlowAggregateEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Map;

/**
 * Public aggregate node — {@code new FlowAggregateNode(id, config)} then add to {@code Workflow}.
 *
 * @since 0.1.1
 */
public final class FlowAggregateNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.aggregate";

    private final FlowAggregateEngine engine;

    public FlowAggregateNode(String nodeId, FlowAggregateConfig config) {
        super(nodeId, IR_TYPE);
        this.engine = new FlowAggregateEngine(nodeId, config);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowAggregateNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowAggregateNode node = new FlowAggregateNode(nodeId, FlowAggregateConfig.fromNodeConfigs(configs));
        node.applyExceptionProcess(configs);
        return node;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(engine.invoke(inputs, session));
    }

    @Override
    public Object collect(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.collect(inputs, session);
    }
}
