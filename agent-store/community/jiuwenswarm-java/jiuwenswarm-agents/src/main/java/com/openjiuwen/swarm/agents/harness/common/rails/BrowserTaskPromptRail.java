/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.prompt.BrowserTaskPrompt;
import com.openjiuwen.swarm.agents.harness.common.prompt.PromptBuilder;

import java.util.Map;

/**
 * Channel-aware {@code task_tool} prompt extension for browser delegation.
 *
 * <p>Translates {@code rails/browser_task_prompt_rail.py::BrowserTaskPromptRail}.
 *
 * <p>NOTE: the Python version extends {@code SubagentRail} and uses a
 * {@code task_prompt_extension} callback to append browser guidance to the
 * {@code task_tool} prompt. The Java {@code SubagentRail} does not expose that
 * extension point, so this rail injects a {@code browser_task} prompt section
 * in {@code beforeModelCall} instead — only when the channel is "web". The
 * guidance content is identical.
 *
 * @since 0.2.5
 */
public class BrowserTaskPromptRail extends DeepAgentRail {

    private String channel = "web";

    public BrowserTaskPromptRail() {
        this("web");
    }

    public BrowserTaskPromptRail(String channel) {
        this.channel = normalizeChannel(channel);
    }

    /** Update the channel for the current request. */
    public void setChannel(String channel) {
        this.channel = normalizeChannel(channel);
    }

    @Override
    public int priority() {
        return 95;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!"web".equals(channel)) {
            return;
        }
        SystemPromptBuilder builder = resolveBuilder(ctx);
        if (builder == null) {
            return;
        }
        String language = builder.getLanguage() != null ? builder.getLanguage() : "cn";
        String resolved = PromptBuilder.resolveLanguage(language);
        String content = BrowserTaskPrompt.buildBrowserTaskPrompt(resolved);
        PromptSection section = new PromptSection(
                "browser_task", Map.of(resolved, content), 95);
        builder.addSection(section);
    }

    @SuppressWarnings("unchecked")
    private SystemPromptBuilder resolveBuilder(AgentCallbackContext ctx) {
        Object agent = ctx.getAgent();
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

    private static String normalizeChannel(String channel) {
        if (channel == null) {
            return "web";
        }
        String normalized = channel.strip().toLowerCase();
        return normalized.isEmpty() ? "web" : normalized;
    }
}
