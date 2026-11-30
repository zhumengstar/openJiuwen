/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.extractor.ExtractorConfig;
import com.openjiuwen.studio.dsl.extractor.ExtractorEngine;
import com.openjiuwen.studio.dsl.extractor.ExtractorLlmExtractor;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public extractor node.
 *
 * @since 0.1.1
 */
public final class FlowExtractorNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.extractor";

    private final ExtractorEngine engine;
    private final Map<String, Object> configs;

    public FlowExtractorNode(String nodeId, Map<String, Object> configs) {
        this(nodeId, configs, null);
    }

    public FlowExtractorNode(String nodeId, Map<String, Object> configs, ExtractorLlmExtractor.ModelInvoker invoker) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        if (invoker != null) {
            this.engine = new ExtractorEngine(nodeId, ExtractorConfig.fromNodeConfigs(this.configs), invoker);
        } else {
            this.engine = new ExtractorEngine(nodeId);
        }
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowExtractorNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowExtractorNode(nodeId, configs);
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        Map<String, Object> invokeInputs = inputs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(inputs);
        if (!configs.isEmpty() && !invokeInputs.containsKey("config")) {
            invokeInputs.put("config", configs);
        }
        return NodePayload.userFields(engine.invoke(invokeInputs, session, context));
    }
}
