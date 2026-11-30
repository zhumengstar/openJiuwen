/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.Map;

/**
 * Gives an instance-bound tool a private Core resource identity without changing its model-visible name.
 *
 * @since 2026-10-09
 */
final class ScopedAgentTool extends Tool {
    private final Tool delegate;

    ScopedAgentTool(String scope, Tool delegate) {
        super(scopedCard(scope, delegate.getCard()));
        this.delegate = delegate;
    }

    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        return delegate.invoke(inputs, kwargs);
    }

    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        return delegate.stream(inputs, kwargs);
    }

    private static ToolCard scopedCard(String scope, ToolCard source) {
        ToolCard card = new ToolCard(scope + "." + source.getId(), source.getName(), source.getDescription(),
                source.getInputParams(), source.getProperties());
        card.setParallelSafe(source.isParallelSafe());
        card.setStateless(source.isStateless());
        card.setIdempotent(source.isIdempotent());
        return card;
    }
}
