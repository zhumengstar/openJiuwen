/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.extensions.tracerotel.SemConv;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies agent error messages from OTel context to span attributes.
 *
 * <p>When sandbox operations or other agent operations encounter errors,
 * the error message is propagated through OTel Context and captured here
 * as a span attribute for observability.</p>
 *
 * @since 0.1.14
 */
public final class ErrorMessageSpanProcessor implements SpanProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ErrorMessageSpanProcessor.class);
    private static final AttributeKey<String> ERROR_MESSAGE_ATTRIBUTE =
            AttributeKey.stringKey(SemConv.OJ_SANDBOX_ERROR_MESSAGE);

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
        try {
            writeErrorMessage(parentContext, span);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            LOGGER.warn("otel span processor ErrorMessageSpanProcessor failed; ignoring telemetry enrichment: {}",
                    e.getClass().getSimpleName());
        }
    }

    private void writeErrorMessage(Context parentContext, ReadWriteSpan span) {
        if (parentContext == null) {
            return;
        }
        String errorMessage = parentContext.get(SemConv.CTX_SANDBOX_ERROR_MESSAGE);
        if (errorMessage == null || errorMessage.isBlank()) {
            return;
        }
        span.setAttribute(ERROR_MESSAGE_ATTRIBUTE, errorMessage);
    }

    @Override
    public void onEnd(ReadableSpan span) {
        // Error messages are written entirely at span start time.
    }

    @Override
    public boolean isStartRequired() {
        return true;
    }

    @Override
    public boolean isEndRequired() {
        return false;
    }
}
