/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.io.IOException;

/**
 * Persistent shopping DeepAgent hosted by Runtime's A2A service.
 *
 * @since 2026-10-19
 */
@SpringBootApplication
@EnableConfigurationProperties(DemoProperties.class)
public class StructuredCompactDemo {
    public static void main(String[] args) {
        SpringApplication.run(StructuredCompactDemo.class, args);
    }

    @Bean
    AgentHandler shoppingAgentHandler(LlmConfigResolver resolver, DemoProperties properties) throws IOException {
        properties.validate();
        ResolvedLlmConfig llm = resolver.resolveRequired();
        if ("YOUR_API_KEY".equals(llm.getApiKey())) {
            throw new IllegalArgumentException("replace openjiuwen.service.llm.api-key in application-local.yml");
        }
        ModelClientConfig client = ShoppingAgent.clientConfig(llm);
        ModelDiagnostics diagnostics = ModelDiagnostics.install(client, llm.getModelName(), properties.getWorkspace(),
                properties.isDiagnostics());
        DeepAgent agent;
        try {
            agent = ShoppingAgent.create(llm, client, properties);
        } catch (RuntimeException | IOException failure) {
            diagnostics.close();
            throw failure;
        }
        return new JiuwenCoreAgentHandler(agent) {
            // One shared DeepAgent/context processor chain: serialize complete invocations across conversations.
            @Override
            public synchronized QueryResponse query(ServeRequest request) {
                return super.query(request);
            }

            @Override
            public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                throw new UnsupportedOperationException("This example uses A2A SendMessage");
            }

            @Override
            public synchronized void stop() {
                try {
                    super.stop();
                } finally {
                    try {
                        agent.close();
                    } finally {
                        diagnostics.close();
                    }
                }
            }
        };
    }
}
