/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.context.token.TokenCounter;
import com.openjiuwen.core.foundation.llm.Model.ModelClient;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Exercises compression decisions, retries and safe history commits.
 *
 * @since 2026-10-15
 */
class ProcessorTest {
    static final TokenCounter COUNTER = new TokenCounter() {
        /**
         * {@inheritDoc}
         */
        @Override
        public int count(String text, String model, Map<String, Object> kwargs) {
            return text == null ? 0 : text.length();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int countMessages(List<BaseMessage> messages, String model, Map<String, Object> kwargs) {
            return messages.stream().mapToInt(message -> message.getContentAsString().length() + 5).sum();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public int countTools(List<ToolInfo> tools, String model, Map<String, Object> kwargs) {
            return tools.size() * 100;
        }
    };
    static final List<String> HEADINGS = List.of("主要请求和意图", "关键信息和发现", "已执行的工作和结果", "文件和制品", "搜索和探索历史", "分析进度", "错误和修复",
            "用户消息", "待处理任务", "当前工作", "建议的下一步");

    @Test
    void defaultAcceptsTenToThirtyPercentSummaryWithoutRetry() {
        String candidate = HEADINGS.stream().map(title -> "## " + title + "\n" + "已有依据的关键事实。".repeat(6))
                .collect(java.util.stream.Collectors.joining("\n"));
        StructuredCompactProcessor processor = processor(
                (messages, options) -> CompletableFuture.completedFuture(new AssistantMessage(candidate)), 30000);
        SessionModelContext context = context();
        SessionModelContext.ProcessResult result = processor.onGetContextWindow(context, window(context), Map.of())
                .toCompletableFuture().join();
        assertThat(details(result)).containsEntry("outcome", "LLM_COMPACTED").containsEntry("llm_call_count", 1);
        assertThat(assertInstanceOf(Number.class, details(result).get("middle_retention")).doubleValue())
                .isBetween(0.10, 0.30);
        assertThat(context.getMessages().get(0).getContentAsString()).contains(candidate);
    }

    @Test
    void rejectsNonTextSummaryWhoseStringFormHasAllSections() {
        var processor = processor((messages, options) -> {
            var response = new AssistantMessage("unused");
            response.setContent(List.of("\n" + summary()));
            return CompletableFuture.completedFuture(response);
        }, 30000);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(result)).containsEntry("outcome", "DETERMINISTIC_COMPACTED")
                .containsEntry("reason", "INVALID_SUMMARY").containsEntry("llm_call_count", 3);
    }

    @Test
    void truncatedOutputDropsOneGroupButRetainsOriginalIdentifiers() {
        List<String> inputs = new ArrayList<>();
        var processor = processor((messages, options) -> {
            inputs.add(messages.get(1).getContentAsString());
            var response = new AssistantMessage(summary());
            if (inputs.size() == 1) {
                response.setFinishReason("length");
            }
            return CompletableFuture.completedFuture(response);
        }, 30000);
        var context = context();
        context.getMessages().get(0).setContent("FIRST_GROUP /tmp/first-only.java " + "x".repeat(450));
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(inputs).hasSize(2);
        assertThat(inputs.get(1)).doesNotContain("FIRST_GROUP");
        assertThat(context.getMessages().get(0).getContentAsString()).contains("/tmp/first-only.java");
        assertThat(details(result)).containsEntry("outcome", "LLM_COMPACTED").containsEntry("dropped_groups", 1)
                .containsEntry("attempt_count", 2);
    }

    @Test
    void compactedHistorySurvivesSaveRestoreWithoutResummarizing() {
        AtomicInteger calls = new AtomicInteger();
        var spec = spec((messages, options) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new AssistantMessage(summary()));
        }, 30000);
        var context = asSession(new ContextEngine().createContext("restore", null, List.of(spec), history(), null));
        context.getContextWindow(List.of(), List.of(), null, null, Map.of()).toCompletableFuture().join();
        var expected = context.getMessages().stream().map(BaseMessage::modelDump).toList();
        var restored = asSession(new ContextEngine().createContext("restore", null, List.of(spec), null, null));
        restored.loadState(Map.of("restore", context.saveState()));
        var window = restored.getContextWindow(List.of(), List.of(), null, null, Map.of()).toCompletableFuture().join();
        assertThat(window.getContextMessages().stream().map(BaseMessage::modelDump).toList()).isEqualTo(expected);
        assertThat(calls).hasValue(1);
    }

    @Test
    void synchronousProviderFailureUsesDeterministicFallback() {
        var processor = processor((messages, options) -> {
            throw new IllegalStateException("synchronous provider failure");
        }, 30000);
        var context = context();
        var before = COUNTER.countMessages(context.getMessages(), "task");
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(result)).containsEntry("outcome", "DETERMINISTIC_COMPACTED")
                .containsEntry("reason", "MODEL_ERROR").containsEntry("llm_call_count", 1);
        assertThat(COUNTER.countMessages(context.getMessages(), "task")).isLessThan(before);
    }

    @Test
    void synchronousTimeoutUsesFallbackWithoutPendingFuture() {
        StructuredCompactProcessor processor = processor((messages, options) -> {
            throw new java.util.concurrent.CompletionException(new java.util.concurrent.TimeoutException());
        }, 30000);
        SessionModelContext context = context();
        SessionModelContext.ProcessResult result = processor.onGetContextWindow(context, window(context), Map.of())
                .toCompletableFuture().join();
        assertThat(details(result)).containsEntry("reason", "MODEL_TIMEOUT")
                .containsEntry("outcome", "DETERMINISTIC_COMPACTED").containsEntry("llm_call_count", 1);
    }

    @Test
    void timeoutFallsBackAndLateResultCannotOverwriteHistory() throws Exception {
        var pending = new CompletableFuture<AssistantMessage>();
        StructuredCompactProcessorConfig config = config(30000);
        config.getModelClient().setTimeout(0.03);
        StructuredCompactProcessor processor = new StructuredCompactProcessor(config,
                new Model((messages, options) -> pending, config.getModelClient(), config.getModel()), COUNTER);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().get(3,
                java.util.concurrent.TimeUnit.SECONDS);
        assertThat(details(result)).containsEntry("reason", "MODEL_TIMEOUT").containsEntry("outcome",
                "DETERMINISTIC_COMPACTED");
        var after = context.getMessages().get(0).modelDump();
        pending.complete(new AssistantMessage(summary()));
        assertThat(context.getMessages().get(0).modelDump()).isEqualTo(after);
    }

    @Test
    void inputTooLargeDropsOneGroupButRetainsOriginalIdentifiers() {
        List<String> inputs = new ArrayList<>();
        var processor = processor((messages, options) -> {
            inputs.add(messages.get(1).getContentAsString());
            if (inputs.size() < 3) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("context_length_exceeded"));
            }
            return CompletableFuture.completedFuture(new AssistantMessage(summary()));
        }, 30000);
        var context = context();
        context.getMessages().get(0).setContent("FIRST_GROUP /tmp/first-only.java " + "x".repeat(450));
        context.getMessages().get(2).setContent("SECOND_GROUP " + "x".repeat(470));
        context.getMessages().get(4).setContent("THIRD_GROUP " + "x".repeat(470));
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(inputs).hasSize(3);
        assertThat(inputs.get(1)).doesNotContain("FIRST_GROUP").contains("SECOND_GROUP");
        assertThat(inputs.get(2)).doesNotContain("FIRST_GROUP", "SECOND_GROUP").contains("THIRD_GROUP");
        assertThat(context.getMessages().get(0).getContentAsString()).contains("/tmp/first-only.java");
        assertThat(details(result)).containsEntry("outcome", "LLM_COMPACTED").containsEntry("dropped_groups", 2);
    }

    @Test
    void identifierRepairCostCanForceNoOpInsteadOfLosingOriginalText() {
        StructuredCompactProcessorConfig config = config(30000);
        config.setMessagesToKeep(2);
        StructuredCompactProcessor processor = new StructuredCompactProcessor(config,
                new Model((messages, options) -> CompletableFuture.failedFuture(new IllegalStateException("offline")),
                        config.getModelClient(), config.getModel()),
                COUNTER);
        var context = context();
        List<BaseMessage> history = List.of(new UserMessage("/" + "a".repeat(5000)), new AssistantMessage("done"),
                new UserMessage("/" + "b".repeat(5000)), new AssistantMessage("done"),
                new UserMessage("/" + "c".repeat(5000)), new AssistantMessage("done"));
        context.setMessages(history, true);
        var original = context.getMessages();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(result)).containsEntry("outcome", "NO_OP").containsEntry("reason", "NO_DECREASE");
        assertThat(context.getMessages()).containsExactlyElementsOf(original);
    }

    @Test
    void tooLargeMostRecentRoundCannotBeSplitAndCannotBeSummarized() {
        var processor = processor((messages, options) -> {
            throw new AssertionError("no earlier complete round");
        }, 30000);
        var context = context();
        context.setMessages(List.of(new UserMessage("x".repeat(11000)), new AssistantMessage("done")), true);
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(result)).containsEntry("reason", "NO_COMPRESSIBLE_MIDDLE");
        assertThat(context.length()).isEqualTo(2);
    }

    @Test
    void successRepairsIdentifiersPreservesTailAndPersistsIntoNextWindow() {
        AtomicInteger calls = new AtomicInteger();
        var spec = spec((messages, options) -> {
            calls.incrementAndGet();
            assertThat(messages.toString()).doesNotContain("SECRET SYSTEM", "TAIL SECRET");
            assertThat(options.getTools()).isEmpty();
            return CompletableFuture.completedFuture(new AssistantMessage(summary()));
        }, 30000);
        var config = new ContextEngineConfig();
        var context = asSession(
                new ContextEngine(config).createContext("success", null, List.of(spec), history(), null));
        var original = context.getMessages();
        var window = context
                .getContextWindow(List.of(new SystemMessage("SECRET SYSTEM")), List.of(), null, null, Map.of())
                .toCompletableFuture().join();
        assertThat(calls).hasValue(1);
        assertThat(context.getMessages().get(0).getContentAsString()).contains("<preserved_identifiers>",
                "/tmp/result.java", "主要请求和意图");
        assertThat(context.getMessages().get(0).getMetadata()).containsEntry("structured_compact",
                Map.of("schemaVersion", 1, "algorithmVersion", 1, "sourceMessageCount", 12));
        assertThat(window.getSystemMessages().get(0).getContentAsString()).isEqualTo("SECRET SYSTEM");
        assertThat(context.getMessages().subList(1, context.length()))
                .containsExactlyElementsOf(original.subList(12, original.size()));
        assertThat(window.getContextMessages()).containsExactlyElementsOf(context.getMessages());
        int size = context.length();
        context.getContextWindow(List.of(), List.of(), null, null, Map.of()).toCompletableFuture().join();
        assertThat(context.length()).isEqualTo(size);
        assertThat(calls).hasValue(1);
    }

    @Test
    void modelErrorUsesDeterministicOriginalMiddleWithoutExtraModelCalls() {
        var processor = processor(
                (messages, options) -> CompletableFuture.failedFuture(new IllegalStateException("network unavailable")),
                30000);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(result)).containsEntry("outcome", "DETERMINISTIC_COMPACTED")
                .containsEntry("llm_call_count", 1).containsEntry("reason", "MODEL_ERROR");
        assertThat(context.getMessages().get(0).getContentAsString()).contains("用户请求", "/tmp/result.java")
                .doesNotContain("建议的下一步");
    }

    @Test
    void twoConsecutiveLowQualityCandidatesFallBack() {
        AtomicInteger calls = new AtomicInteger();
        var processor = processor((messages, options) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new AssistantMessage(shortSummary()));
        }, 30000);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(calls).hasValue(2);
        assertThat(details(result)).containsEntry("reason", "LOW_QUALITY").containsEntry("outcome",
                "DETERMINISTIC_COMPACTED");
    }

    @Test
    void invalidSectionsUseThreeAttemptsAndPreflightConsumesTheSameBudget() {
        AtomicInteger calls = new AtomicInteger();
        var processor = processor((messages, options) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new AssistantMessage("missing sections"));
        }, 30000);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(calls).hasValue(3);
        assertThat(details(result)).containsEntry("attempt_count", 3);
        calls.set(0);
        var tooSmall = processor((messages, options) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(new AssistantMessage(summary()));
        }, 1);
        context = context();
        result = tooSmall.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(calls).hasValue(0);
        assertThat(details(result)).containsEntry("attempt_count", 3).containsEntry("dropped_groups", 3);
    }

    @Test
    void filteredWindowCannotOverwriteHistory() {
        var processor = processor((messages, options) -> {
            throw new AssertionError("must not call model");
        }, 30000);
        var context = context();
        var original = context.getMessages();
        var filtered = new ContextWindow(List.of(), original.subList(2, original.size()), List.of(), null);
        var result = processor.onGetContextWindow(context, filtered, Map.of()).toCompletableFuture().join();
        assertThat(context.getMessages()).containsExactlyElementsOf(original);
        assertThat(details(result)).containsEntry("outcome", "NO_OP").containsEntry("reason", "WINDOW_FILTERED");
    }

    @Test
    void mutationDuringSummaryIsDetectedBeforeWriteback() {
        var pending = new CompletableFuture<AssistantMessage>();
        var processor = processor((messages, options) -> pending, 30000);
        var context = context();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture();
        context.getMessages().get(0).setContent("changed by host");
        pending.complete(new AssistantMessage(summary()));
        assertThat(details(result.join())).containsEntry("reason", "SNAPSHOT_CHANGED");
        assertThat(context.getMessages().get(0).getContentAsString()).isEqualTo("changed by host");
    }

    @Test
    void cancellationAndBusyDoNotAllowLateSummaryWriteback() {
        var pending = new CompletableFuture<AssistantMessage>();
        var processor = processor((messages, options) -> pending, 30000);
        var context = context();
        var before = context.getMessages();
        var result = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture();
        var busy = processor.onGetContextWindow(context, window(context), Map.of()).toCompletableFuture().join();
        assertThat(details(busy)).containsEntry("reason", "BUSY");
        assertThat(result.cancel(true)).isTrue();
        pending.complete(new AssistantMessage(summary()));
        assertThat(context.getMessages()).containsExactlyElementsOf(before);
        assertThat(result).isCancelled();
    }

    @Test
    void absoluteThresholdCountsSystemAndHistoryButNotTools() {
        StructuredCompactProcessor processor = processor(
                (messages, options) -> CompletableFuture.completedFuture(new AssistantMessage(summary())), 30000);
        ContextWindow window = new ContextWindow(List.of(new SystemMessage("x".repeat(95))),
                List.of(new UserMessage("x".repeat(8895))),
                List.of(new ToolInfo("function", "read", "x".repeat(20000), Map.of())), null);
        assertThat(processor.triggerGetContextWindow(context(), window, Map.of()).toCompletableFuture().join())
                .isFalse();
        window.setContextMessages(List.of(new UserMessage("x".repeat(8896))));
        assertThat(processor.triggerGetContextWindow(context(), window, Map.of()).toCompletableFuture().join())
                .isTrue();
        assertThat(processor.triggerAddMessages(context(), history(), Map.of()).toCompletableFuture().join()).isFalse();
        assertThat(processor.compressionProcessor()).isFalse();
    }

    static ContextEngine.ProcessorSpec spec(ModelClient client, int inputCap) {
        String type = "StructuredCompactProcessor";
        ContextEngine.registerProcessor(type,
                value -> new StructuredCompactProcessor(assertInstanceOf(StructuredCompactProcessorConfig.class, value),
                        new Model(client, config(inputCap).getModelClient(), config(inputCap).getModel()), COUNTER));
        return new ContextEngine.ProcessorSpec(type, config(inputCap));
    }

    static StructuredCompactProcessor processor(ModelClient client, int inputCap) {
        StructuredCompactProcessorConfig config = config(inputCap);
        return new StructuredCompactProcessor(config, new Model(client, config.getModelClient(), config.getModel()),
                COUNTER);
    }

    static StructuredCompactProcessorConfig config(int inputCap) {
        ModelClientConfig client = new ModelClientConfig();
        client.setMaxRetries(0);
        ModelRequestConfig request = new ModelRequestConfig();
        request.setModelName("summary");
        request.setMaxTokens(4000);
        StructuredCompactProcessorConfig config = new StructuredCompactProcessorConfig();
        config.setModel(request);
        config.setModelClient(client);
        config.setTriggerTotalTokens(9000);
        config.setMessagesToKeep(12);
        config.setCompressionCallMaxTokens(inputCap);
        return config;
    }

    static SessionModelContext context() {
        return asSession(new ContextEngine().createContext("direct", null, List.of(), history(), null));
    }

    static ContextWindow window(SessionModelContext context) {
        return new ContextWindow(List.of(), context.getMessages(), List.of(), null);
    }

    static List<BaseMessage> history() {
        List<BaseMessage> messages = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            messages.add(new UserMessage("request /tmp/result.java " + "x".repeat(470)));
            messages.add(new AssistantMessage((i == 11 ? "TAIL SECRET " : "result ") + "y".repeat(495)));
        }
        return messages;
    }

    static String summary() {
        return HEADINGS.stream().map(heading -> "## " + heading + "\n" + "已确认的历史事实。".repeat(25) + "\n")
                .collect(java.util.stream.Collectors.joining());
    }

    static String shortSummary() {
        return HEADINGS.stream().map(heading -> "## " + heading + "\n无相关信息\n")
                .collect(java.util.stream.Collectors.joining());
    }

    private static SessionModelContext asSession(Object value) {
        if (!(value instanceof SessionModelContext session)) {
            throw new AssertionError("expected a session model context");
        }
        return session;
    }

    static Map<String, Object> details(SessionModelContext.ProcessResult result) {
        Object usage = result.event().compressionUsage();
        if (usage instanceof Map<?, ?> map && map.get("details") instanceof List<?> details) {
            for (Object item : details) {
                if (item instanceof Map<?, ?> detail && "structured_compact".equals(detail.get("kind"))) {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>();
                    detail.forEach((key, value) -> copy.put(String.valueOf(key), value));
                    return copy;
                }
            }
        }
        throw new AssertionError("expected structured compression details");
    }
}
