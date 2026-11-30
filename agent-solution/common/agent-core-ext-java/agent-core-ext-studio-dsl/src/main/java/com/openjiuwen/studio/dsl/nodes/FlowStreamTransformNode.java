/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.Map;

/**
 * Public stream-transform node.
 *
 * @since 0.1.1
 */
public final class FlowStreamTransformNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = FlowStreamTransformEngine.IR_NODE_TYPE;

    private final FlowStreamTransformEngine engine;

    public FlowStreamTransformNode(String nodeId, Map<String, Object> configs) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.engine = new FlowStreamTransformEngine(nodeId, configs);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowStreamTransformNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowStreamTransformNode(nodeId, configs);
    }

    public FlowStreamTransformEngine engine() {
        return engine;
    }

    /**
     * sourceField.
     *
     * @return result
     */
    public String sourceField() {
        return engine.sourceField();
    }

    /**
     * outputField.
     *
     * @return result
     */
    public String outputField() {
        return engine.outputField();
    }

    /**
     * directAssignOutput.
     *
     * @return result
     */
    public boolean directAssignOutput() {
        return engine.directAssignOutput();
    }

    /**
     * parseJsonStrings.
     *
     * @return result
     */
    public boolean parseJsonStrings() {
        return engine.parseJsonStrings();
    }

    /**
     * transformerConf.
     *
     * @return result
     */
    public Map<String, Object> transformerConf() {
        return engine.transformerConf();
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.ofFields(engine.invoke(inputs, session, context));
    }

    @Override
    public Object collect(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.collect(inputs, session, context);
    }

    @Override
    public Iterator<Object> transform(Object inputs, NodeSessionApi session, ModelContext context) {
        return engine.transform(inputs, session, context);
    }
}
