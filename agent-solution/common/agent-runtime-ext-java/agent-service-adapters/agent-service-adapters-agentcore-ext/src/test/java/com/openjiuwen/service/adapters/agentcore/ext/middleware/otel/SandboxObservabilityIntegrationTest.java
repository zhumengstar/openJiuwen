/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.openjiuwen.extensions.tracerotel.SemConv;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Integration test for sandbox observability span attributes.
 * Validates end-to-end flow of sandbox.id and error_message attributes.
 *
 * @since 0.1.14
 */
class SandboxObservabilityIntegrationTest {
    private static final AttributeKey<String> SANDBOX_ID_KEY =
        AttributeKey.stringKey(SemConv.OJ_SANDBOX_ID);
    private static final AttributeKey<String> ERROR_MESSAGE_KEY =
        AttributeKey.stringKey(SemConv.OJ_SANDBOX_ERROR_MESSAGE);

    private InMemorySpanExporter spanExporter;
    private SdkTracerProvider tracerProvider;
    private Tracer tracer;

    @BeforeEach
    void setUp() {
        spanExporter = InMemorySpanExporter.create();

        tracerProvider = SdkTracerProvider.builder()
            .addSpanProcessor(new SandboxIdSpanProcessor())
            .addSpanProcessor(new ErrorMessageSpanProcessor())
            .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
            .build();

        tracer = tracerProvider.get("test-tracer");
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
        spanExporter.reset();
    }

    @Test
    @DisplayName("Span captures sandbox.id when sandbox is invoked")
    void testSpanCapturesSandboxIdWhenInvoked() {
        Context context = Context.current()
            .with(SemConv.CTX_SANDBOX_ID, "sandbox-12345");

        try (Scope scope = context.makeCurrent()) {
            Span span = tracer.spanBuilder("tool.call").startSpan();
            span.end();
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData spanData = spans.get(0);
        String sandboxId = spanData.getAttributes().get(SANDBOX_ID_KEY);
        assertEquals("sandbox-12345", sandboxId,
            "Span should capture sandbox.id when sandbox is invoked");
    }

    @Test
    @DisplayName("Span has no sandbox.id attribute when sandbox not invoked")
    void testSpanHasNoSandboxIdWhenNotInvoked() {
        // No sandbox context set
        Span span = tracer.spanBuilder("non-sandbox-operation").startSpan();
        span.end();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData spanData = spans.get(0);
        String sandboxId = spanData.getAttributes().get(SANDBOX_ID_KEY);
        assertNull(sandboxId,
            "Span should not have sandbox.id attribute when sandbox not invoked");
    }

    @Test
    @DisplayName("Span captures new sandbox.id after sandbox rebuild")
    void testSpanCapturesNewSandboxIdAfterRebuild() {
        // First call with old sandbox id
        Context oldContext = Context.current()
            .with(SemConv.CTX_SANDBOX_ID, "sandbox-old-id");

        try (Scope scope = oldContext.makeCurrent()) {
            Span span = tracer.spanBuilder("tool.call.1").startSpan();
            span.end();
        }

        // Second call after sandbox rebuild with new id
        Context newContext = Context.current()
            .with(SemConv.CTX_SANDBOX_ID, "sandbox-new-id");

        try (Scope scope = newContext.makeCurrent()) {
            Span span = tracer.spanBuilder("tool.call.2").startSpan();
            span.end();
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(2, spans.size());

        String firstSandboxId = spans.get(0).getAttributes().get(SANDBOX_ID_KEY);
        String secondSandboxId = spans.get(1).getAttributes().get(SANDBOX_ID_KEY);

        assertEquals("sandbox-old-id", firstSandboxId,
            "First span should capture old sandbox.id");
        assertEquals("sandbox-new-id", secondSandboxId,
            "Second span should capture new sandbox.id after rebuild");
    }

    @Test
    @DisplayName("Span captures error_message when sandbox operation fails")
    void testSpanCapturesErrorMessageOnFailure() {
        Context errorContext = Context.current()
            .with(SemConv.CTX_SANDBOX_ID, "sandbox-12345")
            .with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, "Connection timeout: sandbox unreachable");

        try (Scope scope = errorContext.makeCurrent()) {
            // The failure is carried by the context error message; the failed call is
            // represented by an error status instead of a thrown raw exception.
            Span span = tracer.spanBuilder("tool.call.failed").startSpan();
            span.setStatus(StatusCode.ERROR, "Connection timeout: sandbox unreachable");
            span.end();
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData spanData = spans.get(0);
        String sandboxId = spanData.getAttributes().get(SANDBOX_ID_KEY);
        String errorMessage = spanData.getAttributes().get(ERROR_MESSAGE_KEY);

        assertEquals("sandbox-12345", sandboxId, "Span should capture sandbox.id");
        assertEquals("Connection timeout: sandbox unreachable", errorMessage,
            "Span should capture error_message on failure");
    }

    @Test
    @DisplayName("Span has no error_message when operation succeeds")
    void testSpanHasNoErrorMessageOnSuccess() {
        Context context = Context.current()
            .with(SemConv.CTX_SANDBOX_ID, "sandbox-12345");

        try (Scope scope = context.makeCurrent()) {
            Span span = tracer.spanBuilder("tool.call.success").startSpan();
            span.end();
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());

        SpanData spanData = spans.get(0);
        String sandboxId = spanData.getAttributes().get(SANDBOX_ID_KEY);
        String errorMessage = spanData.getAttributes().get(ERROR_MESSAGE_KEY);

        assertEquals("sandbox-12345", sandboxId, "Span should capture sandbox.id");
        assertNull(errorMessage, "Span should not have error_message on success");
    }
}
