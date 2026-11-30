/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.contextcompression.telemetry.CompressionTraceBridge;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.runner.callback.AsyncCallbackFramework;
import com.openjiuwen.core.runner.callback.CallbackUtils;
import com.openjiuwen.core.runner.callback.ContextEvents;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies trace filtering and listener lifecycle.
 *
 * @since 2026-10-15
 */
class TraceBridgeTest {
    @Test
    void realCoreRecorderAttachesTerminalFactsToCurrentSpan() {
        var callbacks = new AsyncCallbackFramework();
        var exporter = InMemorySpanExporter.create();
        CallbackUtils.setCallbackFramework(callbacks);
        ContextEngine.ProcessorSpec spec = ProcessorTest.spec(
                (messages, options) -> CompletableFuture.completedFuture(new AssistantMessage(ProcessorTest.summary())),
                30000);
        var context = new ContextEngine().createContext("traced", null, List.of(spec), ProcessorTest.history(), null);
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
                var bridge = CompressionTraceBridge.install(callbacks)) {
            var span = provider.get("test").spanBuilder("agent").startSpan();
            try (var scope = span.makeCurrent()) {
                context.getContextWindow(List.of(), List.of(), null, null, Map.of()).toCompletableFuture().join();
            } finally {
                span.end();
            }
            var events = exporter.getFinishedSpanItems().get(0).getEvents();
            assertThat(events).anySatisfy(event -> {
                assertThat(event.getName()).isEqualTo("context.compression_state");
                assertThat(event.getAttributes().get(AttributeKey.stringKey("outcome"))).isEqualTo("LLM_COMPACTED");
                assertThat(event.getAttributes().get(AttributeKey.longKey("llm_call_count"))).isEqualTo(1L);
            });
            assertThat(events.toString()).doesNotContain("已确认的历史事实", "/tmp/result.java");
        } finally {
            CallbackUtils.resetFrameworkSupplier();
        }
    }

    @Test
    void sharesSubscriptionWithoutPayloadOrUnsubscribingOthers() {
        var callbacks = new AsyncCallbackFramework();
        AtomicInteger other = new AtomicInteger();
        callbacks.registerSync(ContextEvents.CONTEXT_COMPRESSION_STATE, event -> other.incrementAndGet(), 0, false,
                "other", Set.of(), List.of(), null, null, 0, 0, null, "");
        var exporter = InMemorySpanExporter.create();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build()) {
            var span = provider.get("test").spanBuilder("agent").startSpan();
            var first = CompressionTraceBridge.install(callbacks);
            var second = CompressionTraceBridge.install(callbacks);
            try (var scope = span.makeCurrent()) {
                emit(callbacks, "started");
                first.close();
                first.close();
                emit(callbacks, "completed");
                second.close();
                emit(callbacks, "completed");
            }
            span.end();
            assertThat(other).hasValue(3);
            var events = exporter.getFinishedSpanItems().get(0).getEvents();
            assertThat(events).hasSize(2);
            assertThat(events.get(1).getName()).isEqualTo("context.compression_state");
            assertThat(events.get(1).getAttributes().get(AttributeKey.longKey("before_tokens"))).isEqualTo(12000L);
            assertThat(events.toString()).doesNotContain("secret summary", "https://private", "credential");
        }
    }

    private static void emit(AsyncCallbackFramework callbacks, String status) {
        callbacks.trigger(ContextEvents.CONTEXT_COMPRESSION_STATE, new Object[0],
                Map.of("session_id", "session", "context_id", "context", "state",
                        Map.of("processor", "StructuredCompactProcessor", "operation_id", "operation", "status", status,
                                "compact_summary", "secret summary https://private credential", "compression_usage",
                                Map.of("details", List.of(Map.of("kind", "structured_compact", "before_tokens", 12000,
                                        "outcome", "LLM_COMPACTED", "reason", "SUCCESS"))))));
    }
}
