/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageConfig;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageEngine;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.Map;

/**
 * Public message node — construct with config, then {@code workflow.addWorkflowComp}.
 *
 * @since 0.1.1
 */
public final class FlowMessageNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.message";

    private final FlowMessageEngine engine;
    private final FlowMessageConfig messageConfig;

    /**
     * Construct a message node from a parsed {@link FlowMessageConfig}.
     *
     * @param nodeId node id
     * @param config parsed message config
     */
    public FlowMessageNode(String nodeId, FlowMessageConfig config) {
        super(nodeId, IR_TYPE);
        if (config == null || config.template() == null || config.template().isBlank()) {
            throw new NodeExecutionException(
                    nodeId, IR_TYPE, NodeCauseCode.NODE_CONFIG_INVALID,
                    "conf.template is required and must be non-empty");
        }
        this.messageConfig = config;
        this.engine = new FlowMessageEngine(nodeId, config);
        bindAssembledConfigs(config.toExecutableMap());
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowMessageNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowMessageConfig parsed = FlowMessageConfig.fromNodeConfigs(configs);
        FlowMessageNode node = new FlowMessageNode(nodeId, parsed);
        node.applyExceptionProcess(configs);
        // Re-bind parsed executable view after exceptionProcess (which would otherwise keep raw IR).
        node.bindAssembledConfigs(parsed.toExecutableMap());
        return node;
    }

    @Override
    protected Map<String, Object> executableConfigSource() {
        return messageConfig.toExecutableMap();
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
