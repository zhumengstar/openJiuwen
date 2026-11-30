/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.prompt.PromptBuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Inject stable input and output instruction sections before each model call.
 *
 * <p>Translates {@code rails/response_prompt_rail.py::ResponsePromptRail}.
 *
 * <p>The Python version also syncs the A2UI prompt section, which depends on the
 * {@code jiuwenswarm.server.runtime.a2ui} module (a later translation phase).
 * The A2UI logic is stubbed here — it is a no-op until the a2ui module is
 * translated. The input/output prompt injection is the core responsibility and
 * is fully translated.
 *
 * @since 0.2.5
 */
public class ResponsePromptRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(ResponsePromptRail.class);

    private static final String SKIP_A2UI_PROMPT_CONTEXT_KEY = "skip_a2ui";
    private static final String A2UI_BROWSER_WORKFLOW_CONTEXT_KEY = "a2ui_browser_workflow";
    private static final String JIUWENSWARM_CHANNEL_CONTEXT_KEY = "jiuwenswarm_channel";

    private SystemPromptBuilder systemPromptBuilder;
    private String runtimeChannel;

    @Override
    public int priority() {
        return 5;
    }

    @Override
    public void init(Object agent) {
        systemPromptBuilder = getSystemPromptBuilder(agent);
    }

    @Override
    public void uninit(Object agent) {
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection("response");
            systemPromptBuilder.removeSection("input");
            systemPromptBuilder.removeSection("output");
            systemPromptBuilder.removeSection(PromptBuilder.LocalSectionName.A2UI);
        }
        systemPromptBuilder = null;
        runtimeChannel = null;
    }

    public void setChannel(String channel) {
        runtimeChannel = (channel != null && !channel.isBlank()) ? channel.strip() : null;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        String channel = resolveChannel(ctx);
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null && channel != null) {
            extra.put(JIUWENSWARM_CHANNEL_CONTEXT_KEY, channel);
        }
        if (extra != null && shouldSkipA2ui(ctx)) {
            extra.put(SKIP_A2UI_PROMPT_CONTEXT_KEY, true);
        }
        // A2UI browser-workflow detection is stubbed — depends on a2ui module.
        if (extra != null) {
            extra.put(A2UI_BROWSER_WORKFLOW_CONTEXT_KEY, false);
        }
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (systemPromptBuilder == null) {
            return;
        }
        String language = systemPromptBuilder.getLanguage() != null
                ? systemPromptBuilder.getLanguage() : "cn";
        systemPromptBuilder.removeSection("response");
        systemPromptBuilder.addSection(buildInputPrompt(language));
        systemPromptBuilder.addSection(buildOutputPrompt(language));
        // A2UI prompt sync is stubbed — depends on a2ui module (later phase).
    }

    // ── prompt section builders ──────────────────────────────────────
    // PromptBuilder exposes inputPrompt/outputPrompt as package-private
    // static methods (same package: harness.common.prompt).

    private PromptSection buildInputPrompt(String language) {
        String resolved = PromptBuilder.resolveLanguage(language);
        return PromptBuilder.inputPrompt(resolved);
    }

    private PromptSection buildOutputPrompt(String language) {
        String resolved = PromptBuilder.resolveLanguage(language);
        return PromptBuilder.outputPrompt(resolved);
    }

    // ── helpers ──────────────────────────────────────────────────────

    private boolean shouldSkipA2ui(AgentCallbackContext ctx) {
        var inputs = ctx.getInputs();
        if (inputs != null) {
            try {
                var field = inputs.getClass().getDeclaredField(SKIP_A2UI_PROMPT_CONTEXT_KEY);
                field.setAccessible(true);
                Object value = field.get(inputs);
                if (value instanceof Boolean b && b) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        Map<String, Object> extra = ctx.getExtra();
        return extra != null && Boolean.TRUE.equals(extra.get(SKIP_A2UI_PROMPT_CONTEXT_KEY));
    }

    @SuppressWarnings("unchecked")
    private String resolveChannel(AgentCallbackContext ctx) {
        var inputs = ctx.getInputs();
        if (inputs != null) {
            try {
                var field = inputs.getClass().getDeclaredField("channel");
                field.setAccessible(true);
                Object value = field.get(inputs);
                if (value != null) {
                    return String.valueOf(value);
                }
            } catch (Exception ignored) {
            }
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            Object value = extra.get(JIUWENSWARM_CHANNEL_CONTEXT_KEY);
            if (value != null) {
                return String.valueOf(value);
            }
        }
        if (runtimeChannel != null) {
            return runtimeChannel;
        }
        String conversationId = resolveContextValue(ctx, "conversation_id");
        if (conversationId != null && conversationId.contains("_")) {
            String channel = conversationId.split("_", 2)[0];
            if ("sess".equals(channel)) {
                return "web";
            }
            if (!channel.isEmpty()) {
                return channel;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String resolveContextValue(AgentCallbackContext ctx, String key) {
        for (Object source : new Object[]{ctx.getInputs(), ctx.getExtra()}) {
            if (source == null) {
                continue;
            }
            Object value;
            if (source instanceof Map<?, ?> m) {
                value = ((Map<String, Object>) m).get(key);
            } else {
                try {
                    var field = source.getClass().getDeclaredField(key);
                    field.setAccessible(true);
                    value = field.get(source);
                } catch (Exception e) {
                    continue;
                }
            }
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private SystemPromptBuilder getSystemPromptBuilder(Object agent) {
        if (agent == null) {
            return null;
        }
        try {
            var field = agent.getClass().getDeclaredField("systemPromptBuilder");
            field.setAccessible(true);
            Object builder = field.get(agent);
            return builder instanceof SystemPromptBuilder spb ? spb : null;
        } catch (Exception e) {
            return null;
        }
    }
}
