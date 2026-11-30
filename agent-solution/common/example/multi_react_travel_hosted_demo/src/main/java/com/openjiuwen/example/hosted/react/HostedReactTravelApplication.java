/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.react;

import com.openjiuwen.example.hosted.react.a2a.response.RemoteCallbackConfiguration;
import com.openjiuwen.example.hosted.react.a2a.response.RemoteResponseAcceptanceConfiguration;
import com.openjiuwen.example.hosted.react.a2a.response.RemoteResponseConfiguration;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Map;

/**
 * Hosts two independent ReActAgent instances in one Runtime process.
 *
 * @since 0.1.2
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.service.app")
@Import({RemoteResponseConfiguration.class, RemoteCallbackConfiguration.class,
        RemoteResponseAcceptanceConfiguration.class})
@EnableConfigurationProperties(HostedReactTravelProperties.class)
public class HostedReactTravelApplication {
    public static void main(String[] args) {
        SpringApplication.run(HostedReactTravelApplication.class, args);
    }

    @Bean(name = "hostedTravelAgentA", destroyMethod = "")
    AgentHandler hostedTravelAgentA(HostedReactTravelProperties properties) {
        return new JiuwenCoreAgentExtHandler(buildAgent("travel-hosted-a", "HOSTED_TRAVEL_AGENT_A", properties));
    }

    @Bean(name = "hostedTravelAgentB", destroyMethod = "")
    AgentHandler hostedTravelAgentB(HostedReactTravelProperties properties) {
        return new JiuwenCoreAgentExtHandler(buildAgent("travel-hosted-b", "HOSTED_TRAVEL_AGENT_B", properties));
    }

    @Bean
    HostedAgentDefinitions hostedAgentDefinitions(
            @Qualifier("hostedTravelAgentA") AgentHandler agentA,
            @Qualifier("hostedTravelAgentB") AgentHandler agentB,
            HostedReactTravelProperties properties) {
        HostedAgentDefinitions.Builder builder = HostedAgentDefinitions.builder()
                .add(properties.getAgentAId(), agentA)
                .add(properties.getAgentBId(), agentB);
        if (properties.getDefaultAgent() != null && !properties.getDefaultAgent().isBlank()) {
            builder.defaultAgent(properties.getDefaultAgent());
        }
        return builder.build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.demo.hosted", name = "remote-caller-mode",
            havingValue = "legacy-global")
    LegacyGlobalRemoteAgentCaller legacyGlobalRemoteAgentCaller(A2ARemoteAgentCardRegistry registry,
            A2AProperties properties, ObjectProvider<ExternalOutboundSecuritySupport> securitySupport,
            ObjectProvider<RemoteTaskResultHook> resultHook) {
        return new LegacyGlobalRemoteAgentCaller(registry,
                properties.getRemoteInvocation().getMaxConcurrency(), securitySupport.getIfAvailable(),
                resultHook.getIfAvailable());
    }

    private static ReActAgent buildAgent(String coreId, String identity, HostedReactTravelProperties properties) {
        properties.requireConfigured();
        AgentCard card = AgentCard.builder()
                .id(coreId)
                .name(coreId)
                .description("Travel assistant hosted instance " + identity)
                .build();
        ReActAgent agent = new ReActAgent(card);
        String prompt = "You are " + identity + ". Prefix every final answer with exactly " + identity
                + ". Preserve every FEAT037 canary token from the user message verbatim. "
                + "Answer briefly.";
        ReActAgentConfig config = ReActAgentConfig.builder()
                .maxIterations(properties.getMaxIterations())
                .promptTemplate(List.of(Map.of("role", "system", "content", prompt)))
                .build()
                .configureModelClient(properties.getProvider(), properties.getApiKey(), properties.getApiBase(),
                        properties.getModelName(), properties.isSslVerify());
        agent.configure(config);
        return agent;
    }
}
