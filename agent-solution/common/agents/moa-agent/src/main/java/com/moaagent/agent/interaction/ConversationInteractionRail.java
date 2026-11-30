/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;

/**
 * 路由前记录输入，并补齐正常回答及直接结束产生的最终应答。
 *
 * @since 0.1.0
 */
public final class ConversationInteractionRail extends AgentRail {
    private final ConversationInteractionPublisher publisher;
    private final String agentId;

    public ConversationInteractionRail(ConversationInteractionPublisher publisher, String agentId) {
        this.publisher = publisher;
        this.agentId = agentId;
        setPriority(4000);
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        if (context.getSession() != null && context.getInputs() instanceof InvokeInputs inputs) {
            publisher.begin(context.getSession(), inputs, agentId);
        }
    }

    @Override
    public void afterInvoke(AgentCallbackContext context) {
        if (context.getInputs() instanceof InvokeInputs inputs) {
            ConversationInteractionContext.answer(context.getSession(), inputs.getResult());
        }
    }
}
