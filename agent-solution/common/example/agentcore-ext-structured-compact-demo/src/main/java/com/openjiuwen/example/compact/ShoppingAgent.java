/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessor;
import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.processor.compressor.MicroCompactProcessorConfig;
import com.openjiuwen.core.context.processor.offloader.ToolResultBudgetProcessorConfig;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Explicit, memory-free compression chain for the shopping agent.
 *
 * @since 2026-10-19
 */
final class ShoppingAgent {
    private static final Logger LOG = LoggerFactory.getLogger(ShoppingAgent.class);
    private static final String SYSTEM = "你是家电选购助手。目录均为虚拟商品。按历史用户要求完成任务，不要更改要求。"
            + "最终推荐前，必须用 get_product_details 的 basic 栏目重新核对每个候选的当前价格和尺寸。"
            + "不得把历史工具结果冒充本轮核对。回答用中文，说明最初三个硬性要求、推荐型号和其他各款不合适的具体原因。只做选购比较，不下单。";

    private ShoppingAgent() {
    }

    static ModelClientConfig clientConfig(ResolvedLlmConfig llm) {
        return ModelClientConfig.builder().clientProvider(llm.getProvider()).apiBase(llm.getApiBase())
                .apiKey(llm.getApiKey()).verifySsl(llm.isSslVerify()).maxRetries(0)
                .timeout(llm.getTimeout().toMillis() / 1000.0)
                .connectTimeoutSeconds(llm.getConnectTimeout().toMillis() / 1000.0)
                .streamIdleSeconds(llm.getStreamIdleSeconds().toMillis() / 1000.0).build();
    }

    static DeepAgent create(ResolvedLlmConfig llm, ModelClientConfig client, DemoProperties properties)
            throws IOException {
        properties.validate();
        Path workspace = properties.getWorkspace();
        List<LocalFunction> tools = new ProductCatalog().tools();
        ModelRequestConfig task = ModelRequestConfig.builder().modelName(llm.getModelName())
                .maxTokens(properties.getTaskMaxTokens()).temperature(llm.getTemperature()).topP(llm.getTopP()).build();
        StructuredCompactProcessorConfig compactConfig = compressionConfig(llm, client, properties);
        ContextEngine.registerProcessor("StructuredCompactProcessor", StructuredCompactProcessor.class);
        ContextProcessorRail rail = new ContextProcessorRail(List.of(
                new ContextEngine.ProcessorSpec("ToolResultBudgetProcessor", new ToolResultBudgetProcessorConfig()),
                new ContextEngine.ProcessorSpec("MicroCompactProcessor", new MicroCompactProcessorConfig()),
                new ContextEngine.ProcessorSpec("StructuredCompactProcessor", compactConfig)), false, null);
        DeepAgentConfig config = DeepAgentConfig.builder().workspacePath(workspace.toString()).model(task)
                .backend(client).tools(new ArrayList<>(tools)).rails(List.of(new ShoppingHistoryRail(), rail))
                .systemPrompt(SYSTEM).maxIterations(llm.getMaxIterations()).enableTaskLoop(true).build();
        AgentCard card = AgentCard.builder().id("structured-compact-shopping").name("washing-machine-adviser")
                .description("Fictional washing-machine shopping").build();
        DeepAgent deep = new DeepAgent(card, config, null);
        try (Initialization initialization = new Initialization(deep)) {
            configureContext(deep, llm.getModelName());
            LOG.info(
                    "Shopping agent ready trigger_total_tokens={} messages_to_keep={} compression_call_max_tokens={} "
                            + "identifier_limit={} min_middle_retention_ratio={}",
                    compactConfig.getTriggerTotalTokens(), compactConfig.getMessagesToKeep(),
                    compactConfig.getCompressionCallMaxTokens(), compactConfig.getIdentifierLimit(),
                    compactConfig.getMinMiddleRetentionRatio());
            return initialization.release();
        }
    }

    private static StructuredCompactProcessorConfig compressionConfig(ResolvedLlmConfig llm, ModelClientConfig client,
            DemoProperties properties) {
        StructuredCompactProcessorConfig source = properties.getCompression();
        StructuredCompactProcessorConfig compactConfig = new StructuredCompactProcessorConfig();
        compactConfig.setTriggerTotalTokens(source.getTriggerTotalTokens());
        compactConfig.setMessagesToKeep(source.getMessagesToKeep());
        compactConfig.setCompressionCallMaxTokens(source.getCompressionCallMaxTokens());
        compactConfig.setIdentifierLimit(source.getIdentifierLimit());
        compactConfig.setMinMiddleRetentionRatio(source.getMinMiddleRetentionRatio());
        compactConfig.setModel(
                ModelRequestConfig.builder().modelName(llm.getModelName()).maxTokens(properties.getSummaryMaxTokens())
                        .temperature(llm.getTemperature()).topP(llm.getTopP()).build());
        compactConfig.setModelClient(client);
        return compactConfig;
    }

    private static void configureContext(DeepAgent deep, String modelName) {
        deep.ensureInitialized();
        if (!(deep.reactAgent() instanceof ReActAgent react)) {
            throw new IllegalStateException("shopping example requires a ReActAgent delegate");
        }
        if (!(react.getConfig() instanceof ReActAgentConfig reactConfig)) {
            throw new IllegalStateException("shopping example requires ReActAgentConfig");
        }
        reactConfig.setContextEngineConfig(ContextEngineConfig.builder().modelName(modelName).build());
        react.configure(reactConfig);
    }

    /**
     * Own the agent until initialization succeeds; preserve suppressed close failures.
     */
    private static final class Initialization implements AutoCloseable {
        private final DeepAgent agent;
        private boolean released;

        Initialization(DeepAgent agent) {
            this.agent = agent;
        }

        DeepAgent release() {
            released = true;
            return agent;
        }

        @Override
        public void close() {
            if (!released) {
                agent.close();
            }
        }
    }
}
