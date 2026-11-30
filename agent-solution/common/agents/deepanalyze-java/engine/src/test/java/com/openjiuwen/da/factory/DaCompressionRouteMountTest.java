/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.factory;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.assembly.compression.DaCompressionPromptRail;
import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * per-Task 路径压缩面三态互斥测试（DaAgentFactory.mountCompressionRoute）：
 * structured 开启（即便装配线有成品）只挂 StructuredCompactProcessor；
 * structured 关闭时有成品挂装配线 rail、无成品挂 core 原生 preset——
 * 与单例路径同一优先级，防两路径行为分裂。
 *
 * @since 0.1.4
 */
class DaCompressionRouteMountTest {
    private static final String ASSEMBLED = "assembled prompt with {compression_target_tokens}";

    @Test
    void mountRoute_structuredWithPrompt_mountsStructuredOnly() {
        // Given：structured 开启且装配线成品在场（优先级冲突场景）
        DeepAgent template = createAgent("route-tpl-1");
        DaAgentFactory factory = newFactory(template, true, ASSEMBLED);
        DeepAgent task = createAgent("route-task-1");
        try {
            // When
            AgentRail rail = factory.mountCompressionRoute(task);
            // Then：结构化路线胜出，装配成品被丢弃，preset 四件不并入
            assertThat(rail).isInstanceOf(ContextProcessorRail.class);
            if (rail instanceof ContextProcessorRail processorRail) {
                assertThat(processorRail.getAllProcessors().stream()
                        .map(ContextEngine.ProcessorSpec::processorType).toList())
                        .containsExactly("StructuredCompactProcessor");
            }
        } finally {
            task.destroy();
            template.destroy();
        }
    }

    @Test
    void mountRoute_disabledWithPrompt_mountsAssembledRail() {
        // Given
        DeepAgent template = createAgent("route-tpl-2");
        DaAgentFactory factory = newFactory(template, false, ASSEMBLED);
        DeepAgent task = createAgent("route-task-2");
        try {
            // When
            AgentRail rail = factory.mountCompressionRoute(task);
            // Then：装配线成品路线（DaCompressionPromptRail + 定制提示词）
            assertThat(rail).isInstanceOf(DaCompressionPromptRail.class);
            if (rail instanceof DaCompressionPromptRail promptRail) {
                assertThat(promptRail.getCustomCompressionPrompt()).isEqualTo(ASSEMBLED);
            }
        } finally {
            task.destroy();
            template.destroy();
        }
    }

    @Test
    void mountRoute_disabledNoPrompt_mountsNativePreset() {
        // Given
        DeepAgent template = createAgent("route-tpl-3");
        DaAgentFactory factory = newFactory(template, false, null);
        DeepAgent task = createAgent("route-task-3");
        try {
            // When
            AgentRail rail = factory.mountCompressionRoute(task);
            // Then：core 原生 preset 四件
            assertThat(rail).isInstanceOf(ContextProcessorRail.class);
            if (rail instanceof ContextProcessorRail processorRail) {
                List<String> types = processorRail.getAllProcessors().stream()
                        .map(ContextEngine.ProcessorSpec::processorType).toList();
                assertThat(types).containsExactly("MessageSummaryOffloader", "DialogueCompressor",
                        "CurrentRoundCompressor", "RoundLevelCompressor");
            }
        } finally {
            task.destroy();
            template.destroy();
        }
    }

    private static DaAgentFactory newFactory(DeepAgent template, boolean isStructuredEnabled,
            String compressionPrompt) {
        DaProperties properties = new DaProperties();
        properties.getCompression().getStructured().setEnabled(isStructuredEnabled);
        DaInitResult initResult = new DaInitResult(template, DeepAgentConfig.builder().build(),
                AgentCard.builder().id("route-test").name("route-test").build(),
                template.getAgent(), compressionPrompt);
        return new DaAgentFactory(initResult, false, false, null, null, null, properties,
                null, null, null);
    }

    private static DeepAgent createAgent(String id) {
        AgentCard card = AgentCard.builder().id(id).name(id).build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, DeepAgentConfig.builder().build(), null);
        agent.ensureInitialized();
        return agent;
    }
}
