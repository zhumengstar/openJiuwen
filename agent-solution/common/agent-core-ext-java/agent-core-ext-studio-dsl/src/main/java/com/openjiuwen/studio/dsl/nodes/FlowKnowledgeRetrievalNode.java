/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.kb.KnowledgeRetrievalEngine;
import com.openjiuwen.studio.dsl.model.NodePayload;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Public knowledgeRetrieval node.
 *
 * @since 0.1.1
 */
public final class FlowKnowledgeRetrievalNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.knowledgeRetrieval";

    private final KnowledgeRetrievalEngine engine;

    public FlowKnowledgeRetrievalNode(String nodeId, Map<String, Object> configs) {
        super(nodeId, IR_TYPE);
        applyExceptionProcess(configs);
        this.engine = new KnowledgeRetrievalEngine(nodeId, configs);
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.userFields(engine.invoke(inputs, session));
    }

    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        Object out = invoke(inputs, session, context);
        return List.of(out).iterator();
    }
}
