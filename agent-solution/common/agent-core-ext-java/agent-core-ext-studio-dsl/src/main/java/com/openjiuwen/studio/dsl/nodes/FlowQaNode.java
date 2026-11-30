/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowqa.FlowQaEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public QA node (EI.qa).
 *
 * @since 0.1.1
 */
public final class FlowQaNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "EI.qa";

    private final FlowQaEngine engine;

    public FlowQaNode(String nodeId, Map<String, Object> configs) {
        this(nodeId, configs, null);
    }

    /**
     * Construct a QA node with the node-level {@code inputs} declaration.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param nodeInputs node-level inputs declaration (nullable)
     */
    public FlowQaNode(String nodeId, Map<String, Object> configs, Object nodeInputs) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.engine = FlowQaEngine.fromConfigs(nodeId, configs, nodeInputs);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowQaNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowQaNode(nodeId, configs);
    }

    /**
     * fromConfigs with the node-level {@code inputs} declaration (Python
     * {@code build_struct_input_schemas(node.get("inputs"), ...)}).
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param nodeInputs node-level inputs declaration (nullable)
     * @return result
     */
    public static FlowQaNode fromConfigs(
            String nodeId, Map<String, Object> configs, Object nodeInputs) {
        return new FlowQaNode(nodeId, configs, nodeInputs);
    }

    public FlowQaEngine engine() {
        return engine;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> result = engine.invoke(inputs == null ? Map.of() : inputs, session, context);
        return NodePayload.ofFields(new LinkedHashMap<>(result));
    }
}
