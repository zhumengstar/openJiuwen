/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Operational logs must explain decisions without copying application content or provider errors.
 *
 * @since 2026-10-19
 */
class LoggingTest {
    @Test
    void recordsCommitMetricsWithoutConversationContent() {
        try (var logs = new Capture()) {
            var processor = ProcessorTest.processor((messages, options) -> CompletableFuture
                    .completedFuture(new AssistantMessage(ProcessorTest.summary())), 30000);
            var context = ProcessorTest.context();
            processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
            assertThat(logs.text()).contains("phase=start", "operation=", "before_tokens=", "after_tokens=",
                    "outcome=LLM_COMPACTED", "reason=SUCCESS", "llm_calls=1", "duration_ms=", "phase=partition",
                    "middle_groups=", "tail_messages=", "phase=attempt", "input_tokens=", "middle_retention=",
                    "above_trigger_tokens=");
            logs.assertNoPayload();
        }
    }

    @Test
    void recordsQualityRetriesAtDefaultLevel() {
        try (var logs = new Capture()) {
            String shortSummary = ProcessorTest.HEADINGS.stream().map(title -> "## " + title + "\n短")
                    .collect(java.util.stream.Collectors.joining("\n"));
            var processor = ProcessorTest.processor(
                    (messages, options) -> CompletableFuture.completedFuture(new AssistantMessage(shortSummary)),
                    30000);
            var context = ProcessorTest.context();
            processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
            assertThat(logs.text()).contains("phase=retry", "reason=LOW_QUALITY", "phase=fallback",
                    "outcome=DETERMINISTIC_COMPACTED");
            logs.assertNoPayload();
        }
    }

    @Test
    void recordsFallbackWithoutProviderExceptionOrStack() {
        try (var logs = new Capture()) {
            var processor = ProcessorTest.processor(
                    (messages, options) -> CompletableFuture
                            .failedFuture(new IllegalStateException("PRIVATE_API_KEY https://private.example/path")),
                    30000);
            var context = ProcessorTest.context();
            processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of()).toCompletableFuture().join();
            assertThat(logs.text()).contains("phase=fallback", "reason=MODEL_ERROR", "outcome=DETERMINISTIC_COMPACTED");
            assertThat(logs.appender.list).anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
            logs.assertNoPayload();
        }
    }

    @Test
    void recordsSnapshotRejectionWithoutModifiedContent() {
        try (var logs = new Capture()) {
            var pending = new CompletableFuture<AssistantMessage>();
            var processor = ProcessorTest.processor((messages, options) -> pending, 30000);
            var context = ProcessorTest.context();
            var result = processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of());
            context.getMessages().get(0).setContent("PRIVATE_API_KEY");
            pending.complete(new AssistantMessage(ProcessorTest.summary()));
            result.toCompletableFuture().join();
            assertThat(logs.text()).contains("outcome=NO_OP", "reason=SNAPSHOT_CHANGED");
            logs.assertNoPayload();
        }
    }

    @Test
    void cancellationHasTerminalLogWithoutLateCommit() {
        try (var logs = new Capture()) {
            var pending = new CompletableFuture<AssistantMessage>();
            var processor = ProcessorTest.processor((messages, options) -> pending, 30000);
            var context = ProcessorTest.context();
            var result = processor.onGetContextWindow(context, ProcessorTest.window(context), Map.of())
                    .toCompletableFuture();
            assertThat(result.cancel(true)).isTrue();
            pending.complete(new AssistantMessage(ProcessorTest.summary()));
            assertThat(logs.text()).contains("phase=cancel", "reason=CANCELLED").doesNotContain("phase=complete");
            logs.assertNoPayload();
        }
    }

    private static final class Capture implements AutoCloseable {
        private final Logger logger = assertInstanceOf(Logger.class,
                LoggerFactory.getLogger(StructuredCompactProcessor.class));
        private final Level previous = logger.getLevel();
        private final boolean additive = logger.isAdditive();
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        Capture() {
            appender.start();
            logger.setLevel(Level.INFO);
            logger.setAdditive(false);
            logger.addAppender(appender);
        }

        String text() {
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
        }

        void assertNoPayload() {
            assertThat(text()).doesNotContain("PRIVATE_API_KEY", "https://private", "/tmp/result.java", "TAIL SECRET",
                    "已确认的历史事实", "request /tmp");
            assertThat(appender.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(previous);
            logger.setAdditive(additive);
        }
    }
}
