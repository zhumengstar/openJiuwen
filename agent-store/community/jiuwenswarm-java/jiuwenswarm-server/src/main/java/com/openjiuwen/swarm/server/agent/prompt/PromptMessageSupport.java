/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent.prompt;

import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.prompts.PromptSection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class PromptMessageSupport {
    private PromptMessageSupport() {
    }

    static void replaceSystemSection(AgentCallbackContext context, String name, String content) {
        // Core 0.1.16 rebuilds the final system prompt after beforeModelCall.
        // Mutating preview messages alone does not affect the actual model request.
        if (context != null && context.getAgent() instanceof ReActAgent agent) {
            var builder = agent.getSystemPromptBuilder();
            builder.removeSection(name);
            builder.addSection(new PromptSection(name, Map.of("cn", content, "en", content), 5));
            return;
        }
        if (context == null || !(context.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        List<Object> messages = new ArrayList<>(inputs.getMessages() == null ? List.of() : inputs.getMessages());
        messages.removeIf(message -> message instanceof SystemMessage system && name.equals(system.getName()));
        messages.add(0, new SystemMessage(content, name));
        inputs.setMessages(messages);
    }
}
