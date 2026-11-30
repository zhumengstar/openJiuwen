/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.config.StudioDslNodeProperties;
import com.openjiuwen.studio.dsl.contract.PythonCodeExecutor;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowcode.FlowCodeEngine;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public code node (Python runner).
 *
 * @since 0.1.1
 */
public final class FlowCodeNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.code";

    private final FlowCodeEngine engine;
    private final Map<String, Object> configs;
    private final StudioDslNodeProperties properties;
    private final PythonCodeExecutor pythonExecutor;
    private final String tenantId;
    private final String workflowId;
    private volatile boolean ready;

    public FlowCodeNode(String nodeId, Map<String, Object> configs) {
        this(nodeId, configs, null, null, null, null);
    }

    public FlowCodeNode(
            String nodeId,
            Map<String, Object> configs,
            StudioDslNodeProperties properties,
            PythonCodeExecutor pythonExecutor,
            String tenantId,
            String workflowId) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.configs = configs == null ? Map.of() : configs;
        this.engine = new FlowCodeEngine(nodeId);
        this.properties = properties;
        this.pythonExecutor = pythonExecutor;
        this.tenantId = tenantId;
        this.workflowId = workflowId;
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowCodeNode fromConfigs(String nodeId, Map<String, Object> configs) {
        return new FlowCodeNode(nodeId, configs);
    }

    public FlowCodeEngine engine() {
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
        return engine.stream(inputs, session, context);
    }

    private void ensureInit() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (!ready) {
                String language = stringVal(configs.get("language"));
                if (!language.isBlank() && !"python".equalsIgnoreCase(language)) {
                    throw new NodeExecutionException(
                            nodeId, IR_TYPE, NodeCauseCode.NODE_CONFIG_INVALID,
                            "unsupported language=" + language + " (only python)");
                }
                engine.setBuildContext(properties, pythonExecutor, tenantId, workflowId);
                engine.init(new LinkedHashMap<>(configs));
                ready = true;
            }
        }
    }

    private static String stringVal(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}
