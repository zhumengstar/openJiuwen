/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowinput.FlowInputEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public flow-input node.
 *
 * @since 0.1.1
 */
public final class FlowInputNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.input";

    private final FlowInputEngine engine;

    public FlowInputNode(String nodeId, Map<String, Object> configs) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        Map<String, Object> conf = new LinkedHashMap<>();
        if (configs != null) {
            conf.putAll(configs);
        }
        this.engine = new FlowInputEngine(nodeId, conf);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowInputNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowInputNode(nodeId, configs);
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(engine.invoke(inputs, session));
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.stream(inputs, session);
    }
}
