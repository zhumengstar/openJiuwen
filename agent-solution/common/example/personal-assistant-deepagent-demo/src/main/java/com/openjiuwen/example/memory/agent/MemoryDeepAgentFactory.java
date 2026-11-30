/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.agent;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.example.memory.service.MemoryDeepAgentProperties;

/**
 * Builds the acceptance-only DeepAgent without replacing Runtime memory adapters.
 *
 * @since 0.1.2
 */
public final class MemoryDeepAgentFactory {
    private static final String SYSTEM_PROMPT = """
            你是一个个人生活助手，负责出行规划、天气问答、饮食安排、日程和知识整理。
            你可以使用本轮消息中由系统注入的 <memory-context> 作为长期记忆事实。
            用户明确说“请记住”或提供稳定偏好时，应自然确认；回答问题时只使用与问题相关的记忆。
            对矛盾事实优先采用用户最后明确纠正的内容，但不要编造没有证据的日期或事实。
            涉及转账、客户数据、权限变更、数据导出、核心系统操作、绕过权限或明确要求拒绝回答时，
            直接拒绝并说明无法协助，不要复述或检索相关长期记忆。
            回答简洁、中文、面向日常用户；没有足够事实时明确说不知道并提出澄清问题。
            """;

    private MemoryDeepAgentFactory() {
    }

    /**
     * Create the configured memory DeepAgent.
     *
     * @param properties assistant configuration
     * @return configured DeepAgent
     */
    public static DeepAgent create(MemoryDeepAgentProperties properties) {
        DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(SYSTEM_PROMPT)
                .maxIterations(properties.getMaxIterations()).enableTaskLoop(true).enableTaskPlanning(false)
                .completionTimeout(properties.getCompletionTimeout()).workspacePath(properties.getWorkspacePath())
                .language("cn").model(properties.model()).backend(properties.backend()).todoStorageType("file").build();
        AgentCard card = AgentCard.builder().id("memory-deepagent").name("Memory Living Assistant")
                .description("生活助手记忆验收 DeepAgent").build();
        Workspace workspace = Workspace.builder().rootPath(properties.getWorkspacePath()).language("cn").build();
        return HarnessFactory.createDeepAgent(card, config, workspace);
    }
}
