/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.secondary.library;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;

/**
 * Public library configuration imported by the customer's application.
 *
 * @since 0.1.2
 */
@Configuration(proxyBeanMethods = false)
public class AgentAConfiguration {
    /** Stable business ID used to select Agent A's customer extensions. */
    public static final String BUSINESS_ID = "agent-a";

    @Bean
    AgentAFactory agentAFactory(Environment environment) {
        return new AgentAFactory(environment.getRequiredProperty("demo.agent-a.api-key"),
                environment.getProperty("demo.agent-a.api-base", "https://api.deepseek.com"),
                environment.getProperty("demo.agent-a.model", "deepseek-chat"),
                Path.of(environment.getProperty("demo.agent-a.workspace", "target/agent-workspaces")));
    }

    // This sample manages the handler's initial agent as a Spring bean.
    // Spring calls AutoCloseable.close() on shutdown; task agents are released through the factory.
    @Bean
    DeepAgent agentA(AgentAFactory factory) {
        return factory.create();
    }

    @Bean
    AgentInstanceManager agentAInstanceManager(AgentAFactory factory) {
        return new AgentInstanceManager(factory);
    }

    @Bean
    JiuwenCoreAgentExtHandler agentAHandler(DeepAgent agentA, AgentInstanceManager manager) {
        var handler = new JiuwenCoreAgentExtHandler(agentA);
        handler.setAgentManager(manager);
        return handler;
    }
}
