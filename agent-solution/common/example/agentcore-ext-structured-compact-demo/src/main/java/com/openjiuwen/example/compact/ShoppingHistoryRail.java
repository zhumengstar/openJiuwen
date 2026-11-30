/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.token.SimpleTokenCounter;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;

/**
 * Imports fixture history into the actual invocation session, before its first window is requested.
 *
 * @since 2026-10-19
 */
public final class ShoppingHistoryRail extends AgentRail {
    private static final Logger LOG = LoggerFactory.getLogger(ShoppingHistoryRail.class);

    public ShoppingHistoryRail() {
        // Populate valid tool pairs before ContextProcessorRail checks history completeness (priority 85).
        setPriority(90);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext callback) {
        if (!(callback.getAgent() instanceof ReActAgent react)) {
            throw new IllegalStateException("shopping history requires a ReActAgent callback");
        }
        ModelContext context = react.initContext(callback.getSession());
        if (!context.getMessages().isEmpty()) {
            LOG.info("History phase=continue messages={}", context.getMessages().size());
            return;
        }
        try {
            List<BaseMessage> history = DemoHistory.create();
            context.addMessages(history).toCompletableFuture().join();
            // ReAct.initContext is called again after BEFORE_INVOKE; save so that reload sees the fixture.
            react.getContextEngine().saveContexts(callback.getSession());
            LOG.info("History phase=import messages={} history_tokens={} model_calls=0", history.size(),
                    new SimpleTokenCounter().countMessages(history, null));
        } catch (IOException failure) {
            throw new IllegalStateException("cannot load bundled shopping history");
        }
    }
}
