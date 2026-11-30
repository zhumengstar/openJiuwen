/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.token.SimpleTokenCounter;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Verifies that summary budgets can satisfy the retained-length contract before spending model calls.
 *
 * @since 2026-10-20
 */
class SummaryBudgetTest {
    @Test
    void absentOutputCapAdaptsToLargeMiddleAndAcceptsValidSummary() {
        StructuredCompactProcessorConfig config = ProcessorTest.config(200000);
        config.setMessagesToKeep(0);
        config.getModel().setMaxTokens(null);
        SimpleTokenCounter counter = new SimpleTokenCounter();
        SessionModelContext context = largeContext();
        int middleTokens = counter.countMessages(context.getMessages(), "summary");
        String candidate = ProcessorTest.HEADINGS.stream().map(heading -> "## " + heading + "\n" + "fact ".repeat(330))
                .collect(Collectors.joining("\n"));
        AtomicInteger calls = new AtomicInteger();
        Model model = new Model((messages, options) -> {
            calls.incrementAndGet();
            assertThat(options.getMaxTokens()).isGreaterThan(2000);
            // An integer output cap meets the default 10% minimum iff ten times the cap covers the middle.
            assertThat(options.getMaxTokens().longValue() * 10).isGreaterThanOrEqualTo(middleTokens);
            return CompletableFuture.completedFuture(new AssistantMessage(candidate));
        }, config.getModelClient(), config.getModel());
        StructuredCompactProcessor processor = new StructuredCompactProcessor(config, model, counter);
        SessionModelContext.ProcessResult result = processor
                .onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
        assertThat(ProcessorTest.details(result)).containsEntry("outcome", "LLM_COMPACTED");
        assertThat(calls).hasValue(1);
        assertThat(config.getModel().getMaxTokens()).isNull();
    }

    @Test
    void impossibleExplicitCapFallsBackWithoutCallingModel() {
        StructuredCompactProcessorConfig config = ProcessorTest.config(200000);
        config.setMessagesToKeep(0);
        config.getModel().setMaxTokens(2000);
        AtomicInteger calls = new AtomicInteger();
        Model model = new Model((messages, options) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new AssistantMessage(ProcessorTest.shortSummary()));
        }, config.getModelClient(), config.getModel());
        StructuredCompactProcessor processor = new StructuredCompactProcessor(config, model, new SimpleTokenCounter());
        SessionModelContext context = largeContext();
        SessionModelContext.ProcessResult result = processor
                .onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
        assertThat(ProcessorTest.details(result)).containsEntry("outcome", "DETERMINISTIC_COMPACTED")
                .containsEntry("reason", "SUMMARY_BUDGET_CONFLICT").containsEntry("llm_call_count", 0);
        assertThat(calls).hasValue(0);
    }

    private static SessionModelContext largeContext() {
        return assertInstanceOf(SessionModelContext.class, new ContextEngine().createContext("budget", null, List.of(),
                List.of(new UserMessage("x".repeat(160000)), new AssistantMessage("done")), null));
    }
}
