/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes {@code openjiuwen.agent.instance_id}（{@code {agentId}@{agentInstanceUuid}}）onto every
 * span at start time. The logical agent id and per-object UUID are carried in OTel Context by the
 * request-bound rail; the UUID is allocated once per hosted agent object and is independent of the
 * process-level {@code service.instance.id}.
 *
 * <p>Missing or blank context values leave the attribute absent. This processor applies to every
 * span, independent of its name.
 *
 * @since 2026-10-20
 */
public final class AgentInstanceIdSpanProcessor implements SpanProcessor {
    /** Logical agent identity carried by the OTel context, not by business DTOs. */
    static final ContextKey<String> CTX_AGENT_ID = ContextKey.named("runtime-hosted-agent-id");

    /** Per-object UUID carried by the OTel context, not by business DTOs. */
    static final ContextKey<String> CTX_AGENT_INSTANCE_UUID = ContextKey.named("runtime-hosted-agent-instance-uuid");

    private static final Logger LOGGER = LoggerFactory.getLogger(AgentInstanceIdSpanProcessor.class);
    private static final AttributeKey<String> AGENT_INSTANCE_ID =
            AttributeKey.stringKey("openjiuwen.agent.instance_id");
    private static final String INSTANCE_SEPARATOR = "@";

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
        try {
            writeAgentInstanceId(parentContext, span);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException
                | ClassCastException | UnsupportedOperationException e) {
            LOGGER.warn("otel span processor AgentInstanceIdSpanProcessor failed; ignoring telemetry enrichment: {}",
                    e.getClass().getSimpleName());
        }
    }

    private void writeAgentInstanceId(Context parentContext, ReadWriteSpan span) {
        if (parentContext == null) {
            return;
        }
        String agentId = parentContext.get(CTX_AGENT_ID);
        String agentInstanceUuid = parentContext.get(CTX_AGENT_INSTANCE_UUID);
        if (agentId == null || agentId.isBlank() || agentInstanceUuid == null || agentInstanceUuid.isBlank()) {
            return;
        }
        span.setAttribute(AGENT_INSTANCE_ID, agentId + INSTANCE_SEPARATOR + agentInstanceUuid);
    }

    @Override
    public void onEnd(ReadableSpan span) {
        // The agent instance id is written entirely at span start time; nothing to do on end.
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
