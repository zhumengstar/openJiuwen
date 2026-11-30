/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.agent;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.util.List;
import java.util.Map;

/**
 * Defines the core Agent semantics without Spring or runtime dependencies.
 *
 * @since 2026-09-24
 */
public final class NotesAgentDefinition {
    /** AGENT_ID. */
    public static final String AGENT_ID = "notes-agent";

    private NotesAgentDefinition() {
    }

    /**
     * Builds the deterministic Notes Agent semantic object graph.
     *
     * @param apiKey    OpenAI 兼容端点的 API key
     * @param apiBase   OpenAI 兼容端点的 base url
     * @param modelName 目标模型名
     * @return 组合 Agent、工具与 agent-id 的语义层聚合体
     */
    public static DefinedAgent create(String apiKey, String apiBase, String modelName) {
        ReActAgentConfig config = ReActAgentConfig.builder()
                .promptTemplate(List.of(Map.of(
                        "role", "system",
                        "content", "你是文本分析助手。需要统计时调用 text_stats 工具。")))
                .maxIterations(6)
                .build()
                .configureModelClient("OpenAI", apiKey, apiBase, modelName, true);
        config.getModelConfigObj().setTemperature(0.1);

        AgentCard card = AgentCard.builder()
                .id(AGENT_ID)
                .name(AGENT_ID)
                .description("ReAct Agent with a deterministic text statistics tool")
                .build();
        ReActAgent agent = new ReActAgent(card);
        agent.configure(config);

        TextStatsTool tool = new TextStatsTool();
        agent.getAbilityManager().add(tool.getCard());
        return new DefinedAgent(agent, tool, card.getId());
    }

    /**
     * Core object graph consumed by the service composition root.
     *
     * @since 2026-09-24
     */
    public record DefinedAgent(ReActAgent agent, TextStatsTool tool, String agentId) {
    }
}
