/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.agent;

import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;

import java.util.List;

/**
 * Creates consistently configured DeepAgent instances for the DFX-002 concurrency demo.
 *
 * <p>In phase 0 (current, singleton mode) this factory builds a single shared DeepAgent for
 * the runtime. In phase 1 (after DFX-002 merges) it will additionally implement the
 * {@code AgentFactory} SPI so each task gets an independent agent instance (per-Task mode),
 * which is the concurrency-isolation path under test. See README §7/§8.
 *
 * @since 0.1.0
 */
public final class ConcurrencyDemoAgentFactory {
    private ConcurrencyDemoAgentFactory() {
    }

    /**
     * Creates a configured demo DeepAgent.
     *
     * @param definition
     *            static Agent definition
     * @param tools
     *            DeepAgent Tools
     * @param rails
     *            DeepAgent Rails
     * @param options
     *            Spring-free runtime options (built from {@code ConcurrencyRuntimeProperties})
     *
     * @return configured DeepAgent
     */
    public static DeepAgent create(ConcurrencyAgentDefinition definition, List<?> tools, List<?> rails,
            ConcurrencyAgentRuntimeOptions options) {
        DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(definition.systemPrompt())
                .maxIterations(options.maxIterations()).enableTaskLoop(true)
                .enableTaskPlanning(definition.taskPlanning())
                .shouldFailTaskOnToolError(true)
                .completionTimeout(options.completionTimeoutSeconds())
                .workspacePath(definition.workspacePath()).tools(List.copyOf(toObjects(tools)))
                .rails(List.copyOf(toObjects(rails))).model(options.modelConfig())
                .backend(options.backendConfig()).build();
        AgentCard card = AgentCard.builder().id(definition.id()).name(definition.name())
                .description(definition.description()).build();
        Workspace workspace = Workspace.builder().rootPath(definition.workspacePath()).language("zh-CN").build();
        return HarnessFactory.createDeepAgent(card, config, workspace);
    }

    private static List<Object> toObjects(List<?> values) {
        return values == null ? List.of() : values.stream().map(value -> (Object) value).toList();
    }
}
