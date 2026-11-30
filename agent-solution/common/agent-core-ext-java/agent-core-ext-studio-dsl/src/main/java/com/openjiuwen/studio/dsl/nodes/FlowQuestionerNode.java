/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.nodes;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.model.NodePayload;
import com.openjiuwen.studio.dsl.questioner.QuestionerConfig;
import com.openjiuwen.studio.dsl.questioner.QuestionerEngine;

import java.util.Map;

/**
 * Public questioner node.
 *
 * @since 0.1.1
 */
public final class FlowQuestionerNode extends AbstractStudioNode {
    /** Canonical IR type. */
    public static final String IR_TYPE = "jiuwen.questioner";

    private final QuestionerEngine engine;

    public FlowQuestionerNode(String nodeId, QuestionerConfig config) {
        super(nodeId, IR_TYPE);
        this.engine = new QuestionerEngine(nodeId, config);
    }

    /**
     * fromConfigs.
     *
     * @param nodeId nodeId
     * @param configs configs
     * @return result
     */
    public static FlowQuestionerNode fromConfigs(String nodeId, Map<String, Object> configs) {
        FlowQuestionerNode node = new FlowQuestionerNode(nodeId, QuestionerConfig.fromNodeConfigs(configs));
        node.applyExceptionProcess(configs);
        return node;
    }

    @Override
    protected NodePayload doInvoke(Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
        return NodePayload.userFields(engine.invoke(inputs, session, context));
    }
}
