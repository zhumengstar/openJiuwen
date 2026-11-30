/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.interrupt.AskUserTool;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Two DeepAgents collaborate through the Runtime's instance-scoped A2A directory.
 *
 * @since 0.1.1
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
@EnableConfigurationProperties(ResearchCollaborationProperties.class)
public class ResearchCollaborationApplication {
    public static void main(String[] args) {
        SpringApplication.run(ResearchCollaborationApplication.class, args);
    }

    @Bean
    ResearchKnowledgeBase researchKnowledgeBase(ResearchCollaborationProperties properties) throws IOException {
        properties.validate();
        return ResearchKnowledgeBase.load(properties.getKnowledgeBase());
    }

    @Bean(name = "researchAnalyst", destroyMethod = "")
    AgentHandler researchAnalyst(ResearchCollaborationProperties properties) throws IOException {
        return new JiuwenCoreAgentExtHandler(buildAgent(new AgentBuildSpec("research-analyst-core", "ResearchAnalyst",
                "Knowledge-base technology selection, cost analysis and final recommendation", properties.getAgentA(),
                properties, ResearchTools.analystTools())));
    }

    @Bean(name = "researchEvidence", destroyMethod = "")
    AgentHandler researchEvidence(ResearchCollaborationProperties properties, ResearchKnowledgeBase knowledgeBase)
            throws IOException {
        return new JiuwenCoreAgentExtHandler(buildAgent(new AgentBuildSpec("research-evidence-core", "ResearchEvidence",
                "Retrieve and verify evidence for PostgreSQL, OpenSearch and Redis knowledge-base search",
                properties.getAgentB(), properties, ResearchTools.evidenceTools(knowledgeBase))));
    }

    @Bean
    HostedAgentDefinitions hostedAgents(@Qualifier("researchAnalyst") AgentHandler analyst,
            @Qualifier("researchEvidence") AgentHandler evidence) {
        return HostedAgentDefinitions.builder().add("agent-a", analyst).add("agent-b", evidence).defaultAgent("agent-a")
                .build();
    }

    static DeepAgent buildAgent(AgentBuildSpec spec) throws IOException {
        String coreId = spec.coreId();
        String name = spec.name();
        String description = spec.description();
        ResearchCollaborationProperties.Agent role = spec.role();
        ResearchCollaborationProperties properties = spec.properties();
        List<Object> tools = spec.tools();
        properties.validate();
        Path workspace = Path.of(role.getWorkspace()).toAbsolutePath().normalize();
        Path other = Path.of(role == properties.getAgentA()
                ? properties.getAgentB().getWorkspace()
                : properties.getAgentA().getWorkspace()).toAbsolutePath().normalize();
        if (workspace.startsWith(other) || other.startsWith(workspace)) {
            throw new IllegalStateException("Agent A and B workspaces must be separate, non-nested directories");
        }
        Files.createDirectories(workspace);
        String prompt = role.getPrompt().getContentAsString(StandardCharsets.UTF_8);
        if (prompt.isBlank()) {
            throw new IllegalStateException("Research agent prompt must not be empty");
        }
        // Both agents may need to ask the caller for missing business information.
        // AskUserTool and AskUserRail must be installed as a pair so Runtime can
        // expose INPUT_REQUIRED and resume the same task on the next request.
        List<Object> configuredTools = new ArrayList<>(tools);
        configuredTools.add(new AskUserTool("cn"));
        var llm = properties.getLlm();
        DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(prompt).language("cn")
                .maxIterations(role.getMaxIterations()).enableTaskLoop(true).enableTaskPlanning(false)
                .completionTimeout(role.getCompletionTimeoutSeconds()).workspacePath(workspace.toString())
                .tools(configuredTools).rails(List.of(new ResearchAskUserRail()))
                .model(Map.of("model", llm.getModelName(), "temperature", 0.0, "top_p", 0.8))
                .backend(Map.of("provider", llm.getProvider(), "api_key", llm.getApiKey(), "api_base", llm.getApiBase(),
                        "verify_ssl", llm.isSslVerify(), "timeout", llm.getTimeoutSeconds(), "max_retries",
                        llm.getMaxRetries()))
                .build();
        AgentCard card = AgentCard.builder().id(coreId).name(name).description(description).build();
        // Hosted lifecycle owns Runner and handler shutdown, just as in the original hosted demo.
        return new DeepAgent(card, config, Workspace.builder().rootPath(workspace.toString()).language("cn").build());
    }

    record AgentBuildSpec(String coreId, String name, String description,
            ResearchCollaborationProperties.Agent role, ResearchCollaborationProperties properties,
            List<Object> tools) {
    }
}
