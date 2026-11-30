/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.agent;

import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.example.memory.service.MemoryReActAgentProperties;

import java.util.List;
import java.util.Map;

/**
 * Builds the acceptance-only ReActAgent without replacing Runtime memory adapters.
 *
 * <p>Mirrors {@code MemoryDeepAgentFactory} from personal-assistant-deepagent-demo
 * (PR 843): same acceptance-oriented system prompt, swapped agent core.
 *
 * @since 0.1.2
 */
public final class MemoryReActAgentFactory {
    private static final String SYSTEM_PROMPT = """
            你是一个个人生活助手，负责出行规划、天气问答、饮食安排、日程和知识整理。
            你可以使用本轮消息中由系统注入的 <memory-context> 作为长期记忆事实。
            用户明确说“请记住”或提供稳定偏好时，应自然确认；回答问题时只使用与问题相关的记忆。
            对矛盾事实优先采用用户最后明确纠正的内容，但不要编造没有证据的日期或事实。
            涉及转账、客户数据、权限变更、数据导出、核心系统操作、绕过权限或明确要求拒绝回答时，
            直接拒绝并说明无法协助，不要复述或检索相关长期记忆。
            回答简洁、中文、面向日常用户；没有足够事实时明确说不知道并提出澄清问题。
            """;

    private MemoryReActAgentFactory() {
    }

    /**
     * Create the configured memory ReActAgent.
     *
     * @param properties assistant configuration
     * @return configured ReActAgent
     */
    public static ReActAgent create(MemoryReActAgentProperties properties) {
        AgentCard card = AgentCard.builder()
                .id("memory-reactagent")
                .name("Memory Living Assistant")
                .description("生活助手记忆验收 ReActAgent")
                .build();
        ReActAgent agent = new ReActAgent(card);

        ReActAgentConfig config = ReActAgentConfig.builder()
                .promptTemplate(List.of(Map.of("role", "system", "content", SYSTEM_PROMPT)))
                .maxIterations(properties.getMaxIterations())
                .build()
                .configureModelClient(properties.getProvider(), properties.getApiKey(), properties.getApiBase(),
                        properties.getModelName(), properties.isSslVerify());
        ModelRequestConfig modelConfig = config.getModelConfigObj();
        modelConfig.setTemperature(properties.getTemperature());
        modelConfig.setMaxTokens(properties.getMaxTokens());
        agent.configure(config);
        return agent;
    }
}
