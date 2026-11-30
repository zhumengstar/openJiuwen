/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.ArrayList;
import java.util.List;

/** Safe per-model-call system-message mutation shared by Team rails. */
public final class TeamPromptMessageSupport {
    private TeamPromptMessageSupport() {
    }

    /** Replace a named section on this model call without mutating the agent-wide builder. */
    public static void replaceSystemSection(AgentCallbackContext context, String name, String content) {
        if (context == null || !(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> messages = new ArrayList<>(inputs.getMessages() == null ? List.of() : inputs.getMessages());
        messages.removeIf(message -> message instanceof SystemMessage system && name.equals(system.getName()));
        if (content != null && !content.isBlank()) {
            messages.add(0, new SystemMessage(content, name));
        }
        inputs.setMessages(messages);
    }
}
