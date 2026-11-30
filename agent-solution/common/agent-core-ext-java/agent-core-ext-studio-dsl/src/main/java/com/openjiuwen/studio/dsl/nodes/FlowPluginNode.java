/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.adapter.StreamOutputWriteBack;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.flowapi.FlowApiEngine;
import com.openjiuwen.studio.dsl.model.MediaPart;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.util.MediaSupport;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Public plugin / flow-api node.
 *
 * @since 0.1.1
 */
public final class FlowPluginNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.plugin";

    private final FlowApiEngine engine;
    private final Map<String, Object> configs;
    private final ToolRegistry toolRegistry;
    private volatile boolean ready;

    public FlowPluginNode(String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        this(nodeId, configs, toolRegistry, null);
    }

    public FlowPluginNode(
            String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry, FlowApiEngine.TestBridge bridge) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.toolRegistry = toolRegistry;
        this.engine = bridge != null ? new FlowApiEngine(nodeId, bridge) : new FlowApiEngine(nodeId);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @param toolRegistry toolRegistry
     * @return result
     */
    public static FlowPluginNode fromConfigs(String nodeId, Map<String, Object> configs, ToolRegistry toolRegistry) {
        return new FlowPluginNode(nodeId, configs, toolRegistry);
    }

    /**
     * IR call configs assembled into this node (url/method/headers/auth/…); consumed by {@link FlowApiEngine}.
     *
     * @return configs map retained from IR assembly
     */
    public Map<String, Object> configs() {
        return configs;
    }

    /**
     * Underlying {@link FlowApiEngine} that executes plugin / flow-api calls for this node.
     *
     * @return engine instance retained for init/invoke
     */
    public FlowApiEngine engine() {
        return engine;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        ensureInit();
        List<MediaPart> media = MediaSupport.mediaOf(inputs);
        Map<String, Object> in = new LinkedHashMap<>(inputs == null ? Map.of() : inputs);
        if (!media.isEmpty()) {
            Map<String, Object> uf = MediaSupport.withConsumableMedia(userFieldsOf(in), media);
            in.put(FlowApiEngine.USER_FIELDS, uf);
        }
        return NodePayload.ofFields(engine.invoke(in, session, context)).withMediaPassthrough(media);
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        ensureInit();
        // Keep streaming=true; write finish payload into io_state (Python get_stream_output)
        // without requiring a core Vertex change.
        return StreamOutputWriteBack.wrapping(
                session, engine.stream(inputs, session, context), engine::getStreamOutput);
    }

    private void ensureInit() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (!ready) {
                engine.setToolRegistry(toolRegistry);
                engine.init(new LinkedHashMap<>(configs));
                ready = true;
            }
        }
    }
}
