/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.Graph;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.BranchRouter;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionEngine;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public intent-detection node.
 *
 * @since 0.1.1
 */
public final class FlowIntentDetectionNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.intentDetection";

    private final IntentDetectionEngine engine;

    public FlowIntentDetectionNode(String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        this(nodeId, configs, toolRegistry, null);
    }

    public FlowIntentDetectionNode(
            String nodeId,
            Map<String, Object> configs,
            ToolRegistry toolRegistry,
            IntentDetectionLlmDetector.ModelInvoker invoker) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        Map<String, Object> cfg = configs == null ? Map.of() : configs;
        if (invoker != null) {
            this.engine = new IntentDetectionEngine(nodeId, cfg, invoker, toolRegistry);
        } else {
            this.engine = new IntentDetectionEngine(nodeId, cfg, toolRegistry);
        }
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param toolRegistry toolRegistry
     * @return result
     */
    public static FlowIntentDetectionNode fromConfigs(
            String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        return new FlowIntentDetectionNode(nodeId, configs, toolRegistry);
    }

    public IntentDetectionEngine engine() {
        return engine;
    }

    /**
     * addBranch.
     *
     * @param condition condition
     * @param target target
     * @param branchId branchId
     */
    public void addBranch(Object condition, Object target, String branchId) {
        engine.addBranch(condition, target, branchId);
    }

    /**
     * router.
     *
     * @return result
     */
    public BranchRouter router() {
        return engine.router();
    }

    @Override
    public void addComponent(Graph graph, String nodeId, boolean waitForAll) {
        graph.addNode(nodeId, this, waitForAll);
        graph.addConditionalEdges(nodeId, engine.router());
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> detected = engine.invoke(inputs, session, context);
        // Python IntentDetection returns flat {result, reason, classificationId, name}.
        // Keep userFields for Studio consumers, and mirror keys at top level so IR
        // conditions ${nodeId.result} == "分类N" resolve (problem 7 / 断言 J).
        Map<String, Object> wrap = new LinkedHashMap<>();
        if (detected != null) {
            wrap.putAll(detected);
            wrap.put("userFields", new LinkedHashMap<>(detected));
        } else {
            wrap.put("userFields", Map.of());
        }
        return NodePayload.ofFields(wrap);
    }

    /**
     * Python {@code IntentDetection.reset} — restore config/state snapshot before retry.
     */
    @Override
    protected void resetForRetry() {
        engine.reset();
    }
}
