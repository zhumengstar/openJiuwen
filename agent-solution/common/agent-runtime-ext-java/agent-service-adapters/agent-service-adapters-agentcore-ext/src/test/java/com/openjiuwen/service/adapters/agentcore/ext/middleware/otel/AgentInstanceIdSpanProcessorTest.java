/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;

import org.junit.jupiter.api.Test;

/**
 * AgentInstanceIdSpanProcessor tests for logical identity plus per-object UUID attributes.
 */
class AgentInstanceIdSpanProcessorTest {
    private static final AttributeKey<String> AGENT_INSTANCE_ID_KEY =
            AttributeKey.stringKey("openjiuwen.agent.instance_id");

    @Test
    void writesLogicalAndObjectIdentityFromContext() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        Context parent = Context.root()
                .with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent")
                .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, "uuid-1");

        new AgentInstanceIdSpanProcessor().onStart(parent, span);

        verify(span).setAttribute(AGENT_INSTANCE_ID_KEY, "EDPAgent@uuid-1");
    }

    @Test
    void withoutAgentId_doesNotWriteAttribute() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        Context parent = Context.root()
                .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, "uuid-1");

        new AgentInstanceIdSpanProcessor().onStart(parent, span);

        verify(span, never()).setAttribute(eq(AGENT_INSTANCE_ID_KEY), anyString());
    }

    @Test
    void withoutAgentInstanceUuid_doesNotWriteAttribute() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        Context parent = Context.root().with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent");

        new AgentInstanceIdSpanProcessor().onStart(parent, span);

        verify(span, never()).setAttribute(eq(AGENT_INSTANCE_ID_KEY), anyString());
    }

    @Test
    void blankIdentity_doesNotWriteAttribute() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        Context parent = Context.root()
                .with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent")
                .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, " ");

        new AgentInstanceIdSpanProcessor().onStart(parent, span);

        verify(span, never()).setAttribute(eq(AGENT_INSTANCE_ID_KEY), anyString());
    }
}
