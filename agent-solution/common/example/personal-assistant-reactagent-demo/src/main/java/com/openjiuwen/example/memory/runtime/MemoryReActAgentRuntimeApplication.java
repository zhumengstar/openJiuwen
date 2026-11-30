/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.runtime;

import com.openjiuwen.core.memory.external.MemoryProvider;
import com.openjiuwen.example.memory.agent.MemoryReActAgentFactory;
import com.openjiuwen.example.memory.service.MemoryReActAgentProperties;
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
 * Spring host for the acceptance-only ReActAgent and Runtime memory lifecycle.
 *
 * @since 0.1.2
 */
@SpringBootApplication
@EnableConfigurationProperties({MemoryReActAgentProperties.class, MiddlewareProperties.class})
public class MemoryReActAgentRuntimeApplication {
    public static void main(String[] args) {
        SpringApplication.run(MemoryReActAgentRuntimeApplication.class, args);
    }

    @Bean
    AgentHandler agentHandler(MemoryReActAgentProperties properties, ObjectProvider<MemoryProvider> memoryProvider,
            ObjectProvider<ExternalSvcAdapterRegistrar> registrar) {
        AgentHandler coreHandler = new JiuwenCoreAgentExtHandler(MemoryReActAgentFactory.create(properties),
                registrar.getIfAvailable(ExternalSvcAdapterRegistrar::noop));
        MemoryProvider provider = memoryProvider.getIfAvailable();
        if (provider instanceof MemoryStoreMemoryProvider runtimeProvider) {
            return new MemoryLifecycleAgentHandler(coreHandler, runtimeProvider);
        }
        return coreHandler;
    }
}
