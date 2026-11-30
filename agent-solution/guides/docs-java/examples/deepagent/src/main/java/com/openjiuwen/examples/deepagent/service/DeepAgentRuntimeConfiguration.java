/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.deepagent.service;

import com.openjiuwen.examples.deepagent.agent.DeepAgentDefinition;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/**
 * Owns the DeepAgent resource lifecycle and runtime adapter.
 *
 * @since 2026-09-24
 */
@Configuration(proxyBeanMethods = false)
public class DeepAgentRuntimeConfiguration {
    @Bean(destroyMethod = "close")
    DeepAgent notesDeepAgent(
            @Value("${deep.api-key:}") String apiKey,
            @Value("${deep.api-base:}") String apiBase,
            @Value("${deep.model-name:gpt-4o-mini}") String modelName,
            @Value("${deep.workspace-path:./data/deep-workspace}") String workspacePath) {
        return DeepAgentDefinition.create(apiKey, apiBase, modelName, Path.of(workspacePath));
    }

    @Bean
    AgentHandler deepAgentHandler(DeepAgent notesDeepAgent) {
        return new JiuwenCoreAgentHandler(notesDeepAgent);
    }
}
