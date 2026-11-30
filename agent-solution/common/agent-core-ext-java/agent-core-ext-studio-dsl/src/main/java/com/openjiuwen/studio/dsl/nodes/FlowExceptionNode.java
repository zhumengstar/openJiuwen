/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowexception.FlowExceptionConfig;
import com.openjiuwen.studio.dsl.flowexception.FlowExceptionEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.Map;

/**
 * Public exception node — throws {@link com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException}.
 *
 * @since 0.1.1
 */
public final class FlowExceptionNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.exception";

    private final FlowExceptionEngine engine;

    public FlowExceptionNode(String nodeId, FlowExceptionConfig config) {
        super(nodeId, IR_TYPE);
        this.engine = new FlowExceptionEngine(config);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowExceptionNode fromConfigs(String nodeId, Map<String, Object> configs) {
        Object name = configs == null ? null : configs.get("name");
        FlowExceptionConfig config =
                new FlowExceptionConfig(nodeId, name == null ? null : String.valueOf(name), IR_TYPE);
        return new FlowExceptionNode(nodeId, config);
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        engine.invoke(inputs, session);
        return NodePayload.ofFields(Map.of());
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.stream(asMap(inputs), session);
    }
}
