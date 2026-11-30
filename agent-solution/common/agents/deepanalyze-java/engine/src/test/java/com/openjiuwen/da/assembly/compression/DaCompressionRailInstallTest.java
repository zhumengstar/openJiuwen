/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.processor.compressor.DialogueCompressorConfig;
import com.openjiuwen.core.context.processor.offloader.MessageSummaryOffloaderConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 压缩 Rail 两态装配集成测试（真实 DeepAgent）：开关开启装配 DaCompressionPromptRail
 * （成品注入 customCompressionPrompt），关闭装配 core 原生 ContextProcessorRail（preset，
 * 无 customCompressionPrompt）；两态处理器集合均为 preset 四处理器。
 *
 * @since 0.1.1
 */
class DaCompressionRailInstallTest {
    private static final String ASSEMBLED = "assembled prompt with {compression_target_tokens}";

    @Test
    void installNativePreset_offState_installsFourProcessors() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            ContextProcessorRail rail = DaCompressionPromptRail.installNativePreset(agent);
            // Then：preset 四处理器在场，DialogueCompressor 无 customCompressionPrompt
            List<ContextEngine.ProcessorSpec> specs = rail.getAllProcessors();
            assertThat(specs).hasSize(4);
            assertThat(specs.stream().map(ContextEngine.ProcessorSpec::processorType)).containsExactly(
                    "MessageSummaryOffloader", "DialogueCompressor", "CurrentRoundCompressor",
                    "RoundLevelCompressor");
            assertSummaryProtectsKnowledgeTools(specs.get(0).config());
            Object secondConfig = specs.get(1).config();
            assertThat(secondConfig).isInstanceOf(DialogueCompressorConfig.class);
            if (secondConfig instanceof DialogueCompressorConfig dialogueConfig) {
                assertThat(dialogueConfig.getCustomCompressionPrompt()).isNull();
                assertThat(dialogueConfig.getTokensThreshold()).isEqualTo(100000);
            } else {
                org.assertj.core.api.Assertions.fail("DialogueCompressorConfig expected");
            }
        } finally {
            agent.destroy();
        }
    }

    @Test
    void install_onState_installsFourProcessorsWithCustomPrompt() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            DaCompressionPromptRail rail = DaCompressionPromptRail.install(agent, ASSEMBLED);
            // Then：同一处理器集合与参数口径，唯一差异 customCompressionPrompt=成品
            List<ContextEngine.ProcessorSpec> specs = rail.installedProcessors();
            assertThat(specs).hasSize(4);
            assertThat(specs.stream().map(ContextEngine.ProcessorSpec::processorType)).containsExactly(
                    "MessageSummaryOffloader", "DialogueCompressor", "CurrentRoundCompressor",
                    "RoundLevelCompressor");
            assertSummaryProtectsKnowledgeTools(specs.get(0).config());
            Object secondConfig = specs.get(1).config();
            assertThat(secondConfig).isInstanceOf(DialogueCompressorConfig.class);
            if (secondConfig instanceof DialogueCompressorConfig dialogueConfig) {
                assertThat(dialogueConfig.getCustomCompressionPrompt()).isEqualTo(ASSEMBLED);
                assertThat(dialogueConfig.getTokensThreshold()).isEqualTo(100000);
                assertThat(dialogueConfig.getMessagesToKeep()).isEqualTo(10);
                assertThat(dialogueConfig.getCompressionTargetTokens()).isEqualTo(1800);
            } else {
                org.assertj.core.api.Assertions.fail("DialogueCompressorConfig expected");
            }
        } finally {
            agent.destroy();
        }
    }

    @Test
    void install_enableReload_addsBudgetProcessorAndTurnsContextEngineOn() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            DaCompressionPromptRail rail = DaCompressionPromptRail.install(agent, ASSEMBLED, true);
            // Then：preset 四件前追加 ToolResultBudgetProcessor（可逆 offload）
            List<ContextEngine.ProcessorSpec> specs = rail.installedProcessors();
            assertThat(specs.stream().map(ContextEngine.ProcessorSpec::processorType).toList())
                    .contains("ToolResultBudgetProcessor");
            assertThat(agent.getAgent().getConfig()
                    instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig reactConfig
                    && reactConfig.getContextEngineConfig().isEnableReload())
                    .as("reload 开关传导到上下文引擎配置（工具注册消费面）").isTrue();
        } finally {
            agent.destroy();
        }
    }

    @Test
    void installNativePreset_enableReload_appendsBudgetProcessor() {
        // Given
        DeepAgent agent = createAgent();
        try {
            // When
            ContextProcessorRail rail = DaCompressionPromptRail.installNativePreset(agent, true);
            // Then：preset 四件 + ToolResultBudgetProcessor，reload 开关传导
            assertThat(rail.getAllProcessors().stream()
                    .map(ContextEngine.ProcessorSpec::processorType).toList())
                    .contains("ToolResultBudgetProcessor");
            assertThat(agent.getAgent().getConfig()
                    instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig reactConfig
                    && reactConfig.getContextEngineConfig().isEnableReload()).isTrue();
        } finally {
            agent.destroy();
        }
    }

    // 10-22 第四次全量 CASE-Q07/Q15、CTX-01：知识库工具结果不做逐条模型摘要，预设阈值与 core 默认保护项不变
    private static void assertSummaryProtectsKnowledgeTools(Object config) {
        assertThat(config).isInstanceOfSatisfying(MessageSummaryOffloaderConfig.class, offloader -> {
            assertThat(offloader.getProtectedToolNames()).contains("kb_search", "wiki_browse", "expand", "doc_grep",
                    "run_sql", "db_query", "reload_original_context_messages", "read_file:*SKILL.md");
            assertThat(offloader.getLargeMessageThreshold()).isEqualTo(10000);
        });
    }

    private static DeepAgent createAgent() {
        AgentCard card = AgentCard.builder().id("da-rail-test").name("da-rail-test").build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, DeepAgentConfig.builder().build(), null);
        agent.ensureInitialized();
        return agent;
    }
}
