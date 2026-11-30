/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentConfig;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public agent node.
 *
 * @since 0.1.1
 */
public final class FlowAgentNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.agent";

    private final FlowAgentEngine engine;
    private final Map<String, Object> configs;
    private final ToolRegistry toolRegistry;
    private volatile boolean ready;

    public FlowAgentNode(String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        this(nodeId, configs, toolRegistry, null);
    }

    public FlowAgentNode(
            String nodeId,
            Map<String, Object> configs,
            ToolRegistry toolRegistry,
            FlowAgentEngine.ReactBridge bridge) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.toolRegistry = toolRegistry;
        if (bridge != null) {
            this.engine = new FlowAgentEngine(nodeId, FlowAgentConfig.from(nodeId, this.configs), bridge);
            this.ready = true;
        } else {
            this.engine = new FlowAgentEngine(nodeId);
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
    public static FlowAgentNode fromConfigs(String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        return new FlowAgentNode(nodeId, configs, toolRegistry);
    }

    public FlowAgentEngine engine() {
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
        return engine.stream(asMap(inputs), session, context);
    }

    private void ensureInit() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (!ready) {
                engine.setStudioToolRegistry(toolRegistry);
                engine.init(new LinkedHashMap<>(configs));
                ready = true;
            }
        }
    }
}
