/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowcard.FlowCardConfig;
import com.openjiuwen.studio.dsl.flowcard.FlowCardEngine;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.Map;

/**
 * Public card node.
 *
 * @since 0.1.1
 */
public final class FlowCardNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.card";

    private final FlowCardEngine engine;

    public FlowCardNode(String nodeId, FlowCardConfig config) {
        super(nodeId, IR_TYPE);
        this.engine = new FlowCardEngine(nodeId, config);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowCardNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowCardNode node = new FlowCardNode(nodeId, FlowCardConfig.fromNodeConfigs(configs));
        node.applyExceptionProcess(configs);
        return node;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(engine.invoke(inputs, session));
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.stream(asMap(inputs), session);
    }

    @Override
    public Object collect(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> resolved = FlowStreamTransformEngine.resolveStreamInputs(inputs);
        return engine.invoke(resolved, session);
    }

    @Override
    public Iterator<Object> transform(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> resolved = FlowStreamTransformEngine.resolveStreamInputs(inputs);
        return engine.stream(resolved, session);
    }
}
