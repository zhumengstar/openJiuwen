/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.examples.workflow.service;

import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.examples.workflow.agent.PipelineDefinition;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Adapts the WorkflowAgent definition to the runtime service.
 *
 * @since 2026-09-24
 */
@Configuration(proxyBeanMethods = false)
public class PipelineRuntimeConfiguration {
    @Bean
    AgentHandler pipelineHandler(
            @Value("${pipeline.api-key:}") String apiKey,
            @Value("${pipeline.api-base:}") String apiBase,
            @Value("${pipeline.model-name:gpt-4o-mini}") String modelName) {
        WorkflowAgent agent = PipelineDefinition.create(apiKey, apiBase, modelName);
        return new JiuwenCoreAgentHandler(agent);
    }
}
