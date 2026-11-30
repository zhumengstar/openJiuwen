/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent.prompt;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

/** Injects the stable JiuwenSwarm input and final-response contract before every model call. */
public final class ResponsePromptRail extends DeepAgentRail {
    static final String MESSAGE_NAME = "jiuwenswarm.response";

    @Override
    public int priority() {
        return 6;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        PromptMessageSupport.replaceSystemSection(context, MESSAGE_NAME, SwarmPromptTemplates.responseRules());
    }
}
