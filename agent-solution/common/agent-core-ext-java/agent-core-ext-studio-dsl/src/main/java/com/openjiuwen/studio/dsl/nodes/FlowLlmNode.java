/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.Vertex;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.StreamOutputWriteBack;
import com.openjiuwen.studio.dsl.llmchain.LlmChainConfig;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public LLM chain node.
 *
 * @since 0.1.1
 */
public final class FlowLlmNode extends AbstractStudioNode implements Vertex.StreamOutputProvider {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.LLMComponent";

    private final LlmChainEngine engine;
    private final Map<String, Object> configs;
    private volatile boolean ready;

    /**
     * Construct an LLM node from IR configs (default model bridge).
     *
     * @param nodeId node id
     * @param configs IR configs (nullable)
     */
    public FlowLlmNode(String nodeId, Map<String, Object> configs) {
        this(nodeId, configs, null);
    }

    /**
     * Construct an LLM node from IR configs and an optional model bridge.
     *
     * @param nodeId node id
     * @param configs IR configs (nullable)
     * @param bridge optional model bridge
     */
    public FlowLlmNode(String nodeId, Map<String, Object> configs, LlmChainEngine.ModelBridge bridge) {
        super(nodeId, IR_TYPE);
        this.configs = copyConfigs(configs);
        applyExceptionProcess(this.configs);
        bindAssembledConfigs(this.configs);
        if (bridge != null) {
            this.engine = new LlmChainEngine(nodeId, LlmChainConfig.from(nodeId, this.configs), bridge);
            this.ready = true;
        } else {
            this.engine = new LlmChainEngine(nodeId);
        }
    }

    /**
     * Shallow-copy IR configs into an unmodifiable map.
     *
     * @param configs IR configs (nullable)
     * @return unmodifiable copy
     */
    private static Map<String, Object> copyConfigs(Map<String, Object> configs) {
        if (configs == null || configs.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(configs));
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowLlmNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowLlmNode(nodeId, configs);
    }

    @Override
    protected Map<String, Object> executableConfigSource() {
        return configs;
    }

    public LlmChainEngine engine() {
        return engine;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        ensureInit();
        return NodePayload.ofFields(engine.invoke(inputs, session, context));
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        ensureInit();
        return StreamOutputWriteBack.wrapping(
                session, engine.stream(asMap(inputs), session, context), engine::getStreamOutput);
    }

    /**
     * Python {@code LLMComponent.get_stream_output}: cached final payload after STREAM, consumed
     * by core {@code Vertex.postStream} (and by loop-body frame capture).
     *
     * @return {@code {userFields: …}} finish payload, or an empty map when nothing was cached
     */
    @Override
    public Map<String, Object> getStreamOutput() {
        ensureInit();
        Map<String, Object> out = engine.getStreamOutput();
        return out == null ? Map.of() : out;
    }

    private void ensureInit() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (!ready) {
                engine.init(new LinkedHashMap<>(configs));
                ready = true;
            }
        }
    }
}
