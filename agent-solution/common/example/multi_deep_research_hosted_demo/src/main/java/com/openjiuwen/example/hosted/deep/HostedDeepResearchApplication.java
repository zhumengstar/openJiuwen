/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.deep;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.retrieval.common.RerankerConfig;
import com.openjiuwen.core.retrieval.reranker.Reranker;
import com.openjiuwen.core.retrieval.reranker.StandardReranker;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Hosts two independent DeepAgent instances in one Runtime process.
 *
 * @since 0.1.2
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
@EnableConfigurationProperties(HostedDeepResearchProperties.class)
public class HostedDeepResearchApplication {
    public static void main(String[] args) {
        SpringApplication.run(HostedDeepResearchApplication.class, args);
    }

    @Bean(name = "hostedDeepAgentA", destroyMethod = "")
    AgentHandler hostedDeepAgentA(HostedDeepResearchProperties properties) {
        return new JiuwenCoreAgentExtHandler(buildAgent("deep-hosted-a", "HOSTED_DEEP_AGENT_A", "agent-a", properties));
    }

    @Bean(name = "hostedDeepAgentB", destroyMethod = "")
    AgentHandler hostedDeepAgentB(HostedDeepResearchProperties properties) {
        return new JiuwenCoreAgentExtHandler(buildAgent("deep-hosted-b", "HOSTED_DEEP_AGENT_B", "agent-b", properties));
    }

    @Bean
    HostedAgentDefinitions hostedAgentDefinitions(
            @Qualifier("hostedDeepAgentA") AgentHandler agentA,
            @Qualifier("hostedDeepAgentB") AgentHandler agentB,
            HostedDeepResearchProperties properties) {
        HostedAgentDefinitions.Builder builder = HostedAgentDefinitions.builder()
                .add(properties.getAgentAId(), agentA)
                .add(properties.getAgentBId(), agentB);
        if (properties.getDefaultAgent() != null && !properties.getDefaultAgent().isBlank()) {
            builder.defaultAgent(properties.getDefaultAgent());
        }
        return builder.build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.intent", name = "enabled", havingValue = "true")
    Reranker intentReranker(HostedDeepResearchProperties properties) {
        properties.requireConfigured();
        RerankerConfig config = new RerankerConfig();
        config.setApiKey(properties.getApiKey());
        config.setApiBase(properties.getApiBase());
        config.setModelName(properties.getRerankerModelName());
        config.setTimeout(properties.getRerankerTimeoutSeconds());
        return new StandardReranker(config, properties.getRerankerMaxRetries(), null, null);
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.demo.hosted", name = "remote-caller-mode",
            havingValue = "legacy-global")
    LegacyGlobalRemoteAgentCaller legacyGlobalRemoteAgentCaller(A2ARemoteAgentCardRegistry registry,
            A2AProperties properties, ObjectProvider<ExternalOutboundSecuritySupport> securitySupport) {
        return new LegacyGlobalRemoteAgentCaller(registry,
                properties.getRemoteInvocation().getMaxConcurrency(), securitySupport.getIfAvailable());
    }

    private static DeepAgent buildAgent(String coreId, String identity, String workspaceName,
            HostedDeepResearchProperties properties) {
        properties.requireConfigured();
        String workspacePath = Path.of(properties.getWorkspacePath(), workspaceName).toString();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model", properties.getModelName());
        model.put("temperature", 0.0);
        model.put("top_p", 0.1);
        Map<String, Object> backend = new LinkedHashMap<>();
        backend.put("provider", properties.getProvider());
        backend.put("api_key", properties.getApiKey());
        backend.put("api_base", properties.getApiBase());
        backend.put("verify_ssl", properties.isSslVerify());
        backend.put("timeout", 120L);
        String prompt = "You are " + identity + ". Prefix every final answer with exactly " + identity
                + ". Preserve every FEAT037 canary token from the user message verbatim. "
                + "Answer briefly and do not create a plan.";
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt(prompt)
                .maxIterations(properties.getMaxIterations())
                .enableTaskLoop(true)
                .enableTaskPlanning(false)
                .completionTimeout(properties.getCompletionTimeoutSeconds())
                .workspacePath(workspacePath)
                .model(model)
                .backend(backend)
                .build();
        AgentCard card = AgentCard.builder()
                .id(coreId)
                .name(coreId)
                .description("Deep research hosted instance " + identity)
                .build();
        return new DeepAgent(card, config, Workspace.builder().rootPath(workspacePath).build());
    }
}
