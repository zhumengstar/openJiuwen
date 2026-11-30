/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.interrupt.AskUserTool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Path;
import java.util.List;

/**
 * Regression tests for ResearchCollaborationApplication.
 *
 * @since 0.1.1
 */
class ResearchCollaborationApplicationTest {
    @TempDir
    Path tempDir;

    @Test
    void bothAgentsInstallAskUserToolAndRailAsInterruptPair() throws Exception {
        ResearchCollaborationProperties properties = configuredProperties();

        DeepAgent agentA = build("research-analyst-core", "ResearchAnalyst", properties.getAgentA(), properties);
        DeepAgent agentB = build("research-evidence-core", "ResearchEvidence", properties.getAgentB(), properties);

        assertAskUserIsConfigured(agentA);
        assertAskUserIsConfigured(agentB);
    }

    @Test
    void promptsRequireClarificationBeforeRunningBusinessTools() throws Exception {
        ResearchCollaborationProperties properties = configuredProperties();

        DeepAgent agentA = build("research-analyst-core", "ResearchAnalyst", properties.getAgentA(), properties);
        DeepAgent agentB = build("research-evidence-core", "ResearchEvidence", properties.getAgentB(), properties);

        assertThat(agentA.getConfig().getSystemPrompt()).contains("ask_user").contains("人数").contains("预算")
                .contains("评估周期");
        assertThat(agentB.getConfig().getSystemPrompt()).contains("ask_user").contains("研究范围");
    }

    private DeepAgent build(String coreId, String name, ResearchCollaborationProperties.Agent role,
            ResearchCollaborationProperties properties) throws Exception {
        return ResearchCollaborationApplication.buildAgent(
                new ResearchCollaborationApplication.AgentBuildSpec(coreId, name, "test", role, properties,
                        List.of()));
    }

    private static void assertAskUserIsConfigured(DeepAgent agent) {
        assertThat(agent.getConfig().getTools()).hasAtLeastOneElementOfType(AskUserTool.class);
        assertThat(agent.getConfig().getRails()).hasAtLeastOneElementOfType(ResearchAskUserRail.class);
    }

    private ResearchCollaborationProperties configuredProperties() {
        ResearchCollaborationProperties properties = new ResearchCollaborationProperties();
        ResearchCollaborationProperties.Llm llm = properties.getLlm();
        llm.setProvider("OpenAI");
        llm.setApiKey("test-key");
        llm.setApiBase("https://api.deepseek.com/v1");
        llm.setModelName("deepseek-v4-pro");
        properties.setKnowledgeBase(new ClassPathResource("research/knowledge-base.json"));

        properties.getAgentA().setPrompt(new ClassPathResource("prompts/agent-a.md"));
        properties.getAgentA().setWorkspace(tempDir.resolve("agent-a").toString());
        properties.getAgentB().setPrompt(new ClassPathResource("prompts/agent-b.md"));
        properties.getAgentB().setWorkspace(tempDir.resolve("agent-b").toString());
        return properties;
    }
}
