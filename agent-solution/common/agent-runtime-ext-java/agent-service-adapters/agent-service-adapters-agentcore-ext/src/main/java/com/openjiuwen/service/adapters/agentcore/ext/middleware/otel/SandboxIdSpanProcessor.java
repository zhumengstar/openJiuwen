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
 * Copies the current physical sandbox id from OTel context to a span.
 *
 * <p>SandboxGatewayClientMixin owns the business-layer context propagation. This processor keeps
 * the observability-specific attribute writing in the runtime extension.</p>
 *
 * @since 0.1.14
 */
public final class SandboxIdSpanProcessor implements SpanProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxIdSpanProcessor.class);
    private static final AttributeKey<String> SANDBOX_ID_ATTRIBUTE =
            AttributeKey.stringKey(SemConv.OJ_SANDBOX_ID);

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
        try {
            writeSandboxId(parentContext, span);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            LOGGER.warn("otel span processor SandboxIdSpanProcessor failed; ignoring telemetry enrichment: {}",
                    e.getClass().getSimpleName());
        }
    }

    private void writeSandboxId(Context parentContext, ReadWriteSpan span) {
        if (parentContext == null) {
            return;
        }
        String sandboxId = parentContext.get(SemConv.CTX_SANDBOX_ID);
        if (sandboxId == null || sandboxId.isBlank()) {
            return;
        }
        span.setAttribute(SANDBOX_ID_ATTRIBUTE, sandboxId);
    }

    @Override
    public void onEnd(ReadableSpan span) {
        // The sandbox id is written entirely at span start time.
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
