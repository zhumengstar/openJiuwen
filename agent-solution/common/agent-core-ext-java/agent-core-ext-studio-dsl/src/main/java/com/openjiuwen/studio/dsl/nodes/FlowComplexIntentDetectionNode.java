/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.complexintent.ComplexIntentDetectionEngine;
import com.openjiuwen.studio.dsl.contract.SubWorkflowResolver;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public complex intent detection node.
 *
 * @since 0.1.1
 */
public final class FlowComplexIntentDetectionNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "EI.ComplexIntentDetection";

    private final ComplexIntentDetectionEngine engine;

    public FlowComplexIntentDetectionNode(
            String nodeId,
            Map<String, Object> configs,
            SubWorkflowResolver subWorkflowResolver,
            NodeBuildContext buildContext,
            ToolRegistry toolRegistry,
            ComplexIntentDetectionEngine.TestBridge testBridge) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.engine =
                new ComplexIntentDetectionEngine(
                        nodeId, configs, subWorkflowResolver, buildContext, toolRegistry, testBridge);
    }

    /**
     * fromContext.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param ctx ctx
     * @return result
     */
    public static FlowComplexIntentDetectionNode fromContext(String nodeId, Map<String, Object> configs,
            NodeBuildContext ctx) {
        ComplexIntentDetectionEngine.TestBridge bridge =
                ctx != null && ctx.testOverrides() != null ? ctx.testOverrides().complexIntentBridge() : null;
        return new FlowComplexIntentDetectionNode(
                nodeId,
                configs,
                ctx == null ? null : ctx.subWorkflowResolver(),
                ctx,
                ctx == null ? null : ctx.toolRegistry(),
                bridge);
    }

    public ComplexIntentDetectionEngine engine() {
        return engine;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> result = engine.invoke(inputs == null ? Map.of() : inputs, session, context);
        return NodePayload.ofFields(new LinkedHashMap<>(result));
    }

    /**
     * Python complex-intent {@code reset} before retry.
     */
    @Override
    protected void resetForRetry() {
        engine.reset();
    }
}
