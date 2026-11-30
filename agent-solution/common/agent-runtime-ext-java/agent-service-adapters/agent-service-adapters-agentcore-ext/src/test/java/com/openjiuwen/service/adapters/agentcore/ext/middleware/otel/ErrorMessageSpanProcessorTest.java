/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.openjiuwen.extensions.tracerotel.SemConv;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for ErrorMessageSpanProcessor.
 *
 * @since 0.1.14
 */
class ErrorMessageSpanProcessorTest {
    private static final AttributeKey<String> ERROR_MESSAGE_ATTRIBUTE =
            AttributeKey.stringKey(SemConv.OJ_SANDBOX_ERROR_MESSAGE);

    @Test
    @DisplayName("onStart writes error message attribute when present in context")
    void testOnStartWritesErrorMessageWhenPresent() {
        ErrorMessageSpanProcessor processor = new ErrorMessageSpanProcessor();
        ReadWriteSpan span = mock(ReadWriteSpan.class);

        Context context = Context.current()
            .with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, "Sandbox operation failed");

        processor.onStart(context, span);

        verify(span, times(1)).setAttribute(ERROR_MESSAGE_ATTRIBUTE, "Sandbox operation failed");
    }

    @Test
    @DisplayName("onStart does not write attribute when error message is null")
    void testOnStartDoesNotWriteWhenNull() {
        ErrorMessageSpanProcessor processor = new ErrorMessageSpanProcessor();
        ReadWriteSpan span = mock(ReadWriteSpan.class);

        Context context = Context.current();

        processor.onStart(context, span);

        verifyNoInteractions(span);
    }

    @Test
    @DisplayName("onStart does not write attribute when error message is blank")
    void testOnStartDoesNotWriteWhenBlank() {
        ErrorMessageSpanProcessor processor = new ErrorMessageSpanProcessor();
        ReadWriteSpan span = mock(ReadWriteSpan.class);

        Context context = Context.current()
            .with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, "   ");

        processor.onStart(context, span);

        verifyNoInteractions(span);
    }

    @Test
    @DisplayName("onStart isolates span attribute failures")
    void testOnStartIsolatesAttributeFailure() {
        ErrorMessageSpanProcessor processor = new ErrorMessageSpanProcessor();
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        doThrow(new IllegalStateException("span closed"))
                .when(span).setAttribute(ERROR_MESSAGE_ATTRIBUTE, "Sandbox operation failed");
        Context context = Context.current()
                .with(SemConv.CTX_SANDBOX_ERROR_MESSAGE, "Sandbox operation failed");

        processor.onStart(context, span);
    }

    @Test
    @DisplayName("onStart handles null parent context gracefully")
    void testOnStartHandlesNullContextGracefully() {
        ErrorMessageSpanProcessor processor = new ErrorMessageSpanProcessor();
        ReadWriteSpan span = mock(ReadWriteSpan.class);

        processor.onStart(null, span);

        // Should not throw and should not write any attribute
        verifyNoInteractions(span);
    }
}
