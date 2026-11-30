/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowmcp.FlowMcpEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public MCP node.
 *
 * @since 0.1.1
 */
public final class FlowMcpNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.mcp";

    private final FlowMcpEngine engine;
    private final Map<String, Object> configs;
    private volatile boolean ready;

    public FlowMcpNode(String nodeId, Map<String, Object> configs) {
        this(nodeId, configs, null);
    }

    public FlowMcpNode(String nodeId, Map<String, Object> configs, McpClient testClient) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.engine = testClient != null ? new FlowMcpEngine(nodeId, testClient) : new FlowMcpEngine(nodeId);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowMcpNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowMcpNode(nodeId, configs);
    }

    /**
     * IR MCP call configs assembled into this node; consumed by {@link FlowMcpEngine}.
     *
     * @return configs map retained from IR assembly
     */
    public Map<String, Object> configs() {
        return configs;
    }

    /**
     * Underlying {@link FlowMcpEngine} that executes MCP tool calls for this node.
     *
     * @return engine instance retained for init/invoke
     */
    public FlowMcpEngine engine() {
        return engine;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        ensureInit();
        return NodePayload.ofFields(engine.invoke(inputs, session, context));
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
