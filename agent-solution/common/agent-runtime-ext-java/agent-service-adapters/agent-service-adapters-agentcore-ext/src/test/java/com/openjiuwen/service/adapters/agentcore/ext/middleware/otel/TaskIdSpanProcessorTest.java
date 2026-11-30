/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;

/**
 * TaskIdSpanProcessor 的单元测试：chain span 写 openjiuwen.task.id、非 chain 不写、
 * carrier/会话/runId 缺失 no-op。
 */
class TaskIdSpanProcessorTest {
    @AfterEach
    void cleanup() {
        SessionContextHolder.clearCurrentSession();
    }

    private static TraceContextCarrier carrierWithRunId(String runId) {
        TraceContextCarrier carrier = TraceContextCarrier.create(86400L);
        TraceContextCarrier.Entry entry = new TraceContextCarrier.Entry(
                "t", false, "a2a", "tenant", Instant.now());
        carrier.put("conv-1", entry);
        carrier.updateCurrentRunId("conv-1", runId);
        return carrier;
    }

    private static ReadWriteSpan chainSpan() {
        ReadWriteSpan span = mock(ReadWriteSpan.class);
        when(span.getName()).thenReturn("chain.EDPAgent");
        return span;
    }

    private static void setSession(String sessionId) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(sessionId);
        SessionContextHolder.setCurrentSession(session);
    }

    @Test
    void writesTaskIdOnChainSpanViaSupplierFallback() {
        TraceContextCarrier carrier = carrierWithRunId("task-1#3");
        setSession("conv-1");

        ReadWriteSpan span = chainSpan();
        new TaskIdSpanProcessor(() -> carrier).onStart(Context.root(), span);
        verify(span).setAttribute(TaskIdSpanProcessor.TASK_ID, "task-1");
    }

    @Test
    void writesTaskIdOnChainSpanViaHostedCarrier() {
        TraceContextCarrier carrier = carrierWithRunId("task-1#3");
        setSession("conv-1");

        Context parentContext = Context.root()
                .with(TurnIndexSpanProcessor.HOSTED_OBSERVATION, true)
                .with(TurnIndexSpanProcessor.LOCAL_CARRIER, carrier);

        ReadWriteSpan span = chainSpan();
        new TaskIdSpanProcessor(() -> null).onStart(parentContext, span);
        verify(span).setAttribute(TaskIdSpanProcessor.TASK_ID, "task-1");
    }

    @Test
    void skipsNonChainSpan() {
        TraceContextCarrier carrier = carrierWithRunId("task-1#3");
        setSession("conv-1");

        ReadWriteSpan span = mock(ReadWriteSpan.class);
        when(span.getName()).thenReturn("llm.model-x");
        new TaskIdSpanProcessor(() -> carrier).onStart(Context.root(), span);
        verify(span, never()).setAttribute(eq(TaskIdSpanProcessor.TASK_ID), anyString());
    }

    @Test
    void skipsWhenCarrierMissing() {
        setSession("conv-1");

        ReadWriteSpan span = chainSpan();
        new TaskIdSpanProcessor(() -> null).onStart(Context.root(), span);
        verify(span, never()).setAttribute(eq(TaskIdSpanProcessor.TASK_ID), anyString());
    }

    @Test
    void writesWholeRunIdWhenNoSeparator() {
        TraceContextCarrier carrier = carrierWithRunId("task-x");
        setSession("conv-1");

        ReadWriteSpan span = chainSpan();
        new TaskIdSpanProcessor(() -> carrier).onStart(Context.root(), span);
        verify(span).setAttribute(TaskIdSpanProcessor.TASK_ID, "task-x");
    }

    @Test
    void skipsWhenNoSession() {
        TraceContextCarrier carrier = carrierWithRunId("task-1#3");

        ReadWriteSpan span = chainSpan();
        new TaskIdSpanProcessor(() -> carrier).onStart(Context.root(), span);
        verify(span, never()).setAttribute(eq(TaskIdSpanProcessor.TASK_ID), anyString());
    }

    @Test
    void carrierFailureDoesNotEscapeSpanStart() {
        ReadWriteSpan span = chainSpan();

        new TaskIdSpanProcessor(() -> {
            throw new IllegalStateException("carrier unavailable");
        }).onStart(Context.root(), span);

        verify(span, never()).setAttribute(eq(TaskIdSpanProcessor.TASK_ID), anyString());
    }
}
