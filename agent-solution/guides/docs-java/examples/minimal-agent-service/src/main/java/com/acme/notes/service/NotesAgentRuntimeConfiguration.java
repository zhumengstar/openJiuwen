/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.acme.notes.service;

import com.acme.notes.agent.NotesAgentDefinition.DefinedAgent;
import com.acme.notes.agent.NotesAgentDefinition;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Builds runtime resources and exposes the core Agent through the stock handler.
 *
 * @since 2026-09-24
 */
@Configuration(proxyBeanMethods = false)
public class NotesAgentRuntimeConfiguration {
    @Bean
    AgentHandler notesAgentHandler(
            @Value("${notes.api-key:}") String apiKey,
            @Value("${notes.api-base:}") String apiBase,
            @Value("${notes.model-name:gpt-4o-mini}") String modelName) {
        DefinedAgent definedAgent = NotesAgentDefinition.create(apiKey, apiBase, modelName);
        Runner.resourceMgr().addTool(
                definedAgent.tool(),
                List.of(definedAgent.agentId()),
                true);
        return new JiuwenCoreAgentHandler(definedAgent.agent());
    }
}
