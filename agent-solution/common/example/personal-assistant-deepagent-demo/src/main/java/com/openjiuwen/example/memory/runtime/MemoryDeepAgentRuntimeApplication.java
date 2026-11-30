/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.runtime;

import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.example.memory.agent.MemoryDeepAgentFactory;
import com.openjiuwen.example.memory.service.MemoryDeepAgentProperties;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreMemoryProvider;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Spring host for the acceptance-only DeepAgent and Runtime memory lifecycle.
 *
 * @since 0.1.2
 */
@SpringBootApplication
@EnableConfigurationProperties({MemoryDeepAgentProperties.class, MiddlewareProperties.class})
public class MemoryDeepAgentRuntimeApplication {
    public static void main(String[] args) {
        SpringApplication.run(MemoryDeepAgentRuntimeApplication.class, args);
    }

    @Bean
    AgentHandler agentHandler(MemoryDeepAgentProperties properties, ObjectProvider<MemoryProvider> memoryProvider,
            ObjectProvider<ExternalSvcAdapterRegistrar> registrar) {
        AgentHandler coreHandler = new JiuwenCoreAgentExtHandler(MemoryDeepAgentFactory.create(properties),
                registrar.getIfAvailable(ExternalSvcAdapterRegistrar::noop));
        MemoryProvider provider = memoryProvider.getIfAvailable();
        if (provider instanceof MemoryStoreMemoryProvider runtimeProvider) {
            return new MemoryLifecycleAgentHandler(coreHandler, runtimeProvider);
        }
        return coreHandler;
    }
}
