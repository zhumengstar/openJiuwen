/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Validates extension assembly and dependency snapshots.
 *
 * @since 2026-10-15
 */
class AssemblyTest {
    @Test
    void defaultConfigWorksWithoutDependenciesOrModel() {
        StructuredCompactProcessor processor = new StructuredCompactProcessor(new StructuredCompactProcessorConfig());
        assertThat(processor.getConfig().getTriggerTotalTokens()).isEqualTo(180000);
        assertThat(processor.getConfig().getCompressionCallMaxTokens()).isEqualTo(200000);
        assertThat(processor.getConfig().getMessagesToKeep()).isEqualTo(10);
    }

    @Test
    void invalidThresholdsAndTailCountsAreRejected() {
        StructuredCompactProcessorConfig config = new StructuredCompactProcessorConfig();
        assertThatIllegalArgumentException().isThrownBy(() -> config.setTriggerTotalTokens(0));
        assertThatIllegalArgumentException().isThrownBy(() -> config.setCompressionCallMaxTokens(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> config.setMessagesToKeep(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> config.setMinMiddleRetentionRatio(Double.NaN));
        assertThatIllegalArgumentException().isThrownBy(() -> new StructuredCompactProcessor((Object) "invalid"));
    }

    @Test
    void resolvesStandardModelAndIsolatesConfiguration() {
        String provider = "structured-assembly-test";
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        Model.registerInvoker(provider, (messages, request, client, options) -> {
            calls.incrementAndGet();
            assertThat(request.getModelName()).isEqualTo("summary");
            assertThat(client.getMaxRetries()).isZero();
            assertThat(options.getTools()).isEmpty();
            return CompletableFuture.completedFuture(new AssistantMessage(ProcessorTest.shortSummary()));
        });
        try {
            StructuredCompactProcessorConfig config = ProcessorTest.config(200000);
            config.setTriggerTotalTokens(1);
            config.getModelClient().setClientProvider(provider);
            config.getModelClient().setMaxRetries(3);
            StructuredCompactProcessor processor = new StructuredCompactProcessor(config);
            config.setTriggerTotalTokens(200000);
            config.getModel().setModelName("host-mutated");
            processor.getConfig().setMessagesToKeep(0);
            StructuredCompactProcessorConfig exposed = processor.config();
            exposed.getModel().setModelName("accessor-mutated");
            assertThat(processor.getConfig().getTriggerTotalTokens()).isEqualTo(1);
            assertThat(processor.getConfig().getMessagesToKeep()).isEqualTo(12);
            assertThat(processor.getConfig().getModel().getModelName()).isEqualTo("summary");
            assertThat(config.getModelClient().getMaxRetries()).isEqualTo(3);
            SessionModelContext context = ProcessorTest.context();
            SessionModelContext.ProcessResult result = processor
                    .onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
            assertThat(ProcessorTest.details(result)).containsEntry("outcome", "LLM_COMPACTED");
            assertThat(calls).hasValue(1);
        } finally {
            Model.unregisterInvoker(provider);
        }
    }

    @Test
    void absentModelUsesDeterministicFallbackWithoutProvider() {
        StructuredCompactProcessorConfig config = new StructuredCompactProcessorConfig();
        config.setTriggerTotalTokens(1);
        config.setMessagesToKeep(2);
        StructuredCompactProcessor processor = new StructuredCompactProcessor(config);
        SessionModelContext context = ProcessorTest.context();
        assertThat(ProcessorTest.details(processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of())
                .toCompletableFuture().join())).containsEntry("reason", "MODEL_NOT_CONFIGURED")
                .containsEntry("llm_call_count", 0).containsEntry("outcome", "DETERMINISTIC_COMPACTED");
    }
}
