/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.assembly.compression.DaCompressionPromptRail.StructuredCompactSettings;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 结构化压缩挂载测试（真实 DeepAgent）：installStructured 只挂 StructuredCompactProcessor
 * （不走 preset 合并），参数集逐项落进处理器配置，处理器类型注册幂等，reload 开关
 * 前置 ToolResultBudgetProcessor 并传导到上下文引擎配置；参数校验非法值 fail-fast。
 *
 * @since 0.1.4
 */
class DaStructuredCompactMountTest {
    @Test
    void installStructured_defaultSettings_mountsStructuredProcessorOnly() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            ContextProcessorRail rail =
                    DaCompressionPromptRail.installStructured(agent, defaultSettings(), false);
            // Then：不并 preset 四件，只挂结构化处理器
            List<ContextEngine.ProcessorSpec> specs = rail.getAllProcessors();
            assertThat(specs.stream().map(ContextEngine.ProcessorSpec::processorType).toList())
                    .containsExactly("StructuredCompactProcessor");
            assertThat(specs.get(0).config()).isInstanceOf(StructuredCompactProcessorConfig.class);
        } finally {
            agent.destroy();
        }
    }

    @Test
    void installStructured_enableReload_prependsBudgetProcessor() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            ContextProcessorRail rail = DaCompressionPromptRail.installStructured(agent, defaultSettings(), true);
            // Then：reload 开关传导到上下文引擎配置，预算处理器前置在场
            assertThat(rail.getAllProcessors().stream()
                    .map(ContextEngine.ProcessorSpec::processorType).toList())
                    .containsExactly("ToolResultBudgetProcessor", "StructuredCompactProcessor");
            assertThat(agent.getAgent().getConfig()
                    instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig reactConfig
                    && reactConfig.getContextEngineConfig().isEnableReload()).isTrue();
        } finally {
            agent.destroy();
        }
    }

    @Test
    void installStructured_secondAgent_registrationIdempotent() {
        // Given：第二次挂载时处理器类型已注册——幂等不抛
        DeepAgent first = createAgent();
        DeepAgent second = createAgent();
        try {
            // When
            DaCompressionPromptRail.installStructured(first, defaultSettings(), false);
            ContextProcessorRail rail = DaCompressionPromptRail.installStructured(second, defaultSettings(), false);
            // Then
            assertThat(ContextEngine.registeredProcessorTypes()).contains("StructuredCompactProcessor");
            assertThat(rail.getAllProcessors()).hasSize(1);
        } finally {
            first.destroy();
            second.destroy();
        }
    }

    @Test
    void toProcessorConfig_customSettings_mapsAllFields() {
        // Given
        StructuredCompactSettings settings = new StructuredCompactSettings(90000, 120000, 6, 77, 0.25);
        // When
        StructuredCompactProcessorConfig config = settings.toProcessorConfig();
        // Then：五参数逐项搬运；模型面留空由 rail 从 Agent 配置回填
        assertThat(config.getTriggerTotalTokens()).isEqualTo(90000);
        assertThat(config.getCompressionCallMaxTokens()).isEqualTo(120000);
        assertThat(config.getMessagesToKeep()).isEqualTo(6);
        assertThat(config.getIdentifierLimit()).isEqualTo(77);
        assertThat(config.getMinMiddleRetentionRatio()).isEqualTo(0.25);
        assertThat(config.getModel()).isNull();
        assertThat(config.getModelClient()).isNull();
    }

    @Test
    void structuredSettings_illegalValues_failFast() {
        // Given / When / Then
        assertThatThrownBy(() -> new StructuredCompactSettings(0, 200000, 10, 300, 0.10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StructuredCompactSettings(180000, 200000, -1, 300, 0.10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StructuredCompactSettings(180000, 200000, 10, 300, 1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StructuredCompactSettings(180000, 200000, 10, 300, Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void propertiesStructured_defaults_matchDesignBaseline() {
        // Given / When
        DaProperties.Compression.Structured structured = new DaProperties.Compression().getStructured();
        // Then：默认关；五项默认值与设计基线一致
        assertThat(structured.isEnabled()).isFalse();
        assertThat(structured.getTriggerTotalTokens()).isEqualTo(180000);
        assertThat(structured.getCompressionCallMaxTokens()).isEqualTo(200000);
        assertThat(structured.getMessagesToKeep()).isEqualTo(10);
        assertThat(structured.getIdentifierLimit()).isEqualTo(300);
        assertThat(structured.getMinMiddleRetentionRatio()).isEqualTo(0.10);
    }

    @Test
    void propertiesStructured_illegalValues_failFast() {
        // Given / When / Then：setter 绑定期拒绝非法值（与 Timeout/TurnBudget/Retry 同款姿态）
        DaProperties.Compression.Structured structured = new DaProperties.Compression().getStructured();
        assertThatThrownBy(() -> structured.setTriggerTotalTokens(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> structured.setCompressionCallMaxTokens(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> structured.setMessagesToKeep(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> structured.setIdentifierLimit(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> structured.setMinMiddleRetentionRatio(1.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> structured.setMinMiddleRetentionRatio(Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static StructuredCompactSettings defaultSettings() {
        return new StructuredCompactSettings(180000, 200000, 10, 300, 0.10);
    }

    private static DeepAgent createAgent() {
        AgentCard card = AgentCard.builder().id("da-structured-test").name("da-structured-test").build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, DeepAgentConfig.builder().build(), null);
        agent.ensureInitialized();
        return agent;
    }
}
