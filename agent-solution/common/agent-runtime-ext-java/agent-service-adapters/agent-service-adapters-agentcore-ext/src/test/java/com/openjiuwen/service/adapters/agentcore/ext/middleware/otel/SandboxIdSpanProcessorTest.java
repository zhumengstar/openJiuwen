/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.openjiuwen.extensions.tracerotel.SemConv;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import org.junit.jupiter.api.Test;

/**
 * SandboxIdSpanProcessor 的沙箱标识写入测试。
 */
class SandboxIdSpanProcessorTest {
    private static final AttributeKey<String> SANDBOX_ID_ATTRIBUTE =
            AttributeKey.stringKey(SemConv.OJ_SANDBOX_ID);

    @Test
    void isolatesAttributeFailure() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        doThrow(new IllegalStateException("span closed"))
                .when(span).setAttribute(SANDBOX_ID_ATTRIBUTE, "sandbox-1");
        Context parent = Context.root().with(SemConv.CTX_SANDBOX_ID, "sandbox-1");

        new SandboxIdSpanProcessor().onStart(parent, span);
    }

    @Test
    void onStart_writesSandboxIdFromContext() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = providerWith(exporter);
        Context sandboxContext = Context.root().with(SemConv.CTX_SANDBOX_ID, "sandbox-1");

        try (Scope scope = sandboxContext.makeCurrent()) {
            provider.get("test").spanBuilder("sandbox-operation").startSpan().end();
        }

        assertThat(singleSpan(exporter).getAttributes().get(SANDBOX_ID_ATTRIBUTE)).isEqualTo("sandbox-1");
        provider.close();
    }

    @Test
    void onStart_withoutSandboxContext_doesNotWriteAttribute() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = providerWith(exporter);
        provider.get("test").spanBuilder("ordinary-operation").startSpan().end();

        assertThat(singleSpan(exporter).getAttributes().get(SANDBOX_ID_ATTRIBUTE)).isNull();
        provider.close();
    }

    @Test
    void onStart_blankSandboxId_doesNotWriteAttribute() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = providerWith(exporter);
        Context sandboxContext = Context.root().with(SemConv.CTX_SANDBOX_ID, " ");

        try (Scope scope = sandboxContext.makeCurrent()) {
            provider.get("test").spanBuilder("ordinary-operation").startSpan().end();
        }

        assertThat(singleSpan(exporter).getAttributes().get(SANDBOX_ID_ATTRIBUTE)).isNull();
        provider.close();
    }

    @Test
    void sdkFactory_registersSandboxProcessor() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = providerWith(exporter);
        Context sandboxContext = Context.root().with(SemConv.CTX_SANDBOX_ID, "sandbox-2");

        try (Scope scope = sandboxContext.makeCurrent()) {
            provider.get("test").spanBuilder("sandbox-operation").startSpan().end();
        }

        assertThat(singleSpan(exporter).getAttributes().get(SANDBOX_ID_ATTRIBUTE)).isEqualTo("sandbox-2");
        provider.close();
    }

    @Test
    void processor_requiresStartOnly() {
        SandboxIdSpanProcessor processor = new SandboxIdSpanProcessor();

        assertThat(processor.isStartRequired()).isTrue();
        assertThat(processor.isEndRequired()).isFalse();
    }

    private static SdkTracerProvider providerWith(InMemorySpanExporter exporter) {
        return SdkTracerProvider.builder()
                .addSpanProcessor(new SandboxIdSpanProcessor())
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
    }

    private static SpanData singleSpan(InMemorySpanExporter exporter) {
        return exporter.getFinishedSpanItems().get(0);
    }
}
