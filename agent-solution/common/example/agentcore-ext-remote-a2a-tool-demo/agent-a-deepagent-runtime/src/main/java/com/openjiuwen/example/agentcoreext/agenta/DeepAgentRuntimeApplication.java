/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentcoreext.agenta;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.SkillUseRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Spring Boot application for the AgentCore extension DeepAgent demo runtime.
 *
 * @since 2026-06-30
 */
@SpringBootApplication
@EnableConfigurationProperties(DeepAgentLlmProperties.class)
public class DeepAgentRuntimeApplication {
    private static final Logger log = LoggerFactory.getLogger(DeepAgentRuntimeApplication.class);
    private static final String AGENT_ID = "agentcore-ext-deep-agent";

    public static void main(String[] args) {
        SpringApplication.run(DeepAgentRuntimeApplication.class, args);
    }

    @Bean
    AgentHandler deepAgentHandler(DeepAgentLlmProperties properties) {
        properties.requireConfigured();
        return new JiuwenCoreAgentExtHandler(buildDeepAgent(properties));
    }

    /** Demo-only rail that reads the request context from the AgentCore Session. */
    private static final class RequestContextLogRail extends DeepAgentRail {
        @Override
        public void beforeInvoke(AgentCallbackContext context) {
            Object requestContext = context.getSession() instanceof AgentSessionApi session
                    ? session.getEnv("runtime.request_context")
                    : null;
            log.info("Agent A read Session env runtime.request_context={}", requestContext);
        }
    }

    @Bean
    CustomRestProtocolAdapter customRestProtocolAdapter(ObjectMapper objectMapper) {
        return new CustomRestDemoAdapter(objectMapper);
    }

    static DeepAgent buildDeepAgent(DeepAgentLlmProperties properties) {
        DeepAgentConfig config = DeepAgentConfig.builder()
                .systemPrompt(properties.getSystemPrompt())
                .maxIterations(properties.getMaxIterations())
                .enableTaskLoop(true)
                .completionTimeout((double) properties.getCompletionTimeout().toSeconds())
                .workspacePath(properties.getWorkspacePath())
                .model(properties.modelConfig())
                .backend(properties.backendConfig())
                .skillDirectories(properties.getSkillDirectories())
                .skillMode(properties.getSkillMode())
                .rails(java.util.List.of(new SkillUseRail(
                        properties.getSkillDirectories(),
                        properties.getSkillMode()), new RequestContextLogRail()))
                .build();
        Workspace workspace = Workspace.builder()
                .rootPath(properties.getWorkspacePath())
                .language("zh-CN")
                .build();
        AgentCard card = AgentCard.builder()
                .id(AGENT_ID)
                .name("AgentCoreExtDeepAgent")
                .description("DeepAgent runtime with remote A2A tool injection")
                .build();
        return new DeepAgent(card, config, workspace);
    }
}
