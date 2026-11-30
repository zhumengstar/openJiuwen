/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.extensions.tracerotel.OtelRail;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventBridge;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SessionFilteredAgentRail 会话过滤的单元测试。
 */
class SessionFilteredAgentRailTest {
    /**
     * Records delegated calls without touching any tracer infrastructure.
     */
    private static class RecordingRail extends OtelRail {
        private int beforeInvokeCount;
        private int afterInvokeCount;
        private int modelCallCount;

        @Override
        public void beforeInvoke(AgentCallbackContext ctx) {
            beforeInvokeCount++;
        }

        @Override
        public void afterInvoke(AgentCallbackContext ctx) {
            afterInvokeCount++;
        }

        @Override
        public void beforeModelCall(AgentCallbackContext ctx) {
            modelCallCount++;
        }
    }

    private AgentSessionApi sessionOf(String id) {
        return new AgentSession() {
            @Override
            public String getSessionId() {
                return id;
            }

            @Override
            public Object getState(String key) {
                return null;
            }

            @Override
            public void updateState(Map<String, Object> state) {
            }
        };
    }

    private AgentCallbackContext ctxWithSession(String sessionId) {
        return AgentCallbackContext.builder().session(sessionOf(sessionId)).build();
    }

    @Test
    void matchingSession_delegatesAllHooks() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null);
        AgentCallbackContext ctx = ctxWithSession("conv-1");
        rail.beforeInvoke(ctx);
        rail.beforeModelCall(ctx);
        rail.afterInvoke(ctx);
        assertThat(delegate.beforeInvokeCount).isEqualTo(1);
        assertThat(delegate.modelCallCount).isEqualTo(1);
        assertThat(delegate.afterInvokeCount).isEqualTo(1);
    }

    @Test
    void foreignSession_isNotDelegated() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null);
        AgentCallbackContext foreign = ctxWithSession("conv-2");
        rail.beforeInvoke(foreign);
        rail.beforeModelCall(foreign);
        rail.afterInvoke(foreign);
        assertThat(delegate.beforeInvokeCount).isZero();
        assertThat(delegate.modelCallCount).isZero();
        assertThat(delegate.afterInvokeCount).isZero();
    }

    @Test
    void subSessionDerivedId_matches() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null);
        rail.beforeInvoke(ctxWithSession("conv-1_sub_task_ab12cd34"));
        assertThat(delegate.beforeInvokeCount).isEqualTo(1);
    }

    @Test
    void numericSuffixDerivedId_matches() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null);
        rail.beforeInvoke(ctxWithSession("conv-1_12"));
        assertThat(delegate.beforeInvokeCount).isEqualTo(1);
    }

    @Test
    void nullSession_isNotDelegatedAndDoesNotThrow() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null);
        AgentCallbackContext ctx = AgentCallbackContext.builder().build();
        assertThatCode(() -> rail.beforeInvoke(ctx)).doesNotThrowAnyException();
        assertThat(delegate.beforeInvokeCount).isZero();
    }

    @Test
    void priority_isZero() {
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", new RecordingRail(), null);
        assertThat(rail.getPriority()).isZero();
    }

    @Test
    void beforeInvoke_publishesAgentIdIntoContext() {
        RecordingRail delegate = new RecordingRail();
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, null,
                null, null, null, "EDPAgent");
        AgentCallbackContext ctx = ctxWithSession("conv-1");
        rail.beforeInvoke(ctx);
        assertThat(Context.current().get(AgentInstanceIdSpanProcessor.CTX_AGENT_ID)).isEqualTo("EDPAgent");
        rail.afterInvoke(ctx);
    }

    @Test
    void bridge_makesHttpSpanCurrentDuringDelegate() {
        Span httpSpan = Span.wrap(SpanContext.create(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb",
                io.opentelemetry.api.trace.TraceFlags.getSampled(),
                io.opentelemetry.api.trace.TraceState.getDefault()));
        final SpanContext[] seen = new SpanContext[1];
        OtelRail delegate = new OtelRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext ctx) {
                seen[0] = Span.fromContext(Context.current()).getSpanContext();
            }
        };
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", delegate, httpSpan);
        AgentCallbackContext ctx = ctxWithSession("conv-1");
        rail.beforeInvoke(ctx);
        assertThat(seen[0].getTraceId()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        rail.afterInvoke(ctx);
        assertThat(Span.fromContext(Context.current()).getSpanContext().isValid()).isFalse();
    }

    @Test
    void delegateException_isSwallowedWithWarn() {
        OtelRail failing = new OtelRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext ctx) {
                throw new IllegalStateException("boom");
            }
        };
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail("conv-1", failing, null);
        assertThatCode(() -> rail.beforeInvoke(ctxWithSession("conv-1"))).doesNotThrowAnyException();
    }

    @Test
    void afterInvokeFailureRestoresWorkerContext() {
        var carrier = TraceContextCarrier.create(60);
        OtelRail failing = new OtelRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext ctx) {
                assertThat(Context.current().get(TurnIndexSpanProcessor.LOCAL_CARRIER)).isSameAs(carrier);
            }

            @Override
            public void afterInvoke(AgentCallbackContext ctx) {
                throw new IllegalStateException("delegate end failed");
            }
        };
        var first = new SessionFilteredAgentRail("same", failing, null, new EgressContextStash.Local(),
                null, carrier, null);
        Context previous = Context.current();
        first.beforeInvoke(ctxWithSession("same"));
        first.afterInvoke(ctxWithSession("same"));
        assertThat(Context.current()).isSameAs(previous);
        OtelRail checking = new OtelRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext ctx) {
                assertThat(Context.current().get(TurnIndexSpanProcessor.HOSTED_OBSERVATION)).isTrue();
                assertThat(Context.current().get(TurnIndexSpanProcessor.LOCAL_CARRIER)).isNull();
            }
        };
        var second = new SessionFilteredAgentRail("same", checking, null, new EgressContextStash.Local(),
                null, null, null);
        second.beforeInvoke(ctxWithSession("same"));
        second.afterInvoke(ctxWithSession("same"));
        assertThat(Context.current()).isSameAs(previous);
    }

    @Test
    void targetWithoutTrajectoryMasksAndRestoresOuterCarrier() {
        var outerCarrier = TraceContextCarrier.create(60);
        OtelRail checking = new OtelRail() {
            @Override
            public void beforeInvoke(AgentCallbackContext ctx) {
                assertThat(Context.current().get(TurnIndexSpanProcessor.LOCAL_CARRIER)).isNull();
            }
        };
        Context outer = Context.root().with(TurnIndexSpanProcessor.HOSTED_OBSERVATION, true)
                .with(TurnIndexSpanProcessor.LOCAL_CARRIER, outerCarrier);
        try (var scope = outer.makeCurrent()) {
            var inner = new SessionFilteredAgentRail("same", checking, null,
                    new EgressContextStash.Local(), null, null, null);
            inner.beforeInvoke(ctxWithSession("same"));
            inner.afterInvoke(ctxWithSession("same"));
            assertThat(Context.current().get(TurnIndexSpanProcessor.LOCAL_CARRIER)).isSameAs(outerCarrier);
        }
    }

    @Test
    void agentIdentityContextIsRestoredForCallbackOnAnotherThread() {
        AtomicReference<String> observedAgentId = new AtomicReference<>();
        AtomicReference<String> observedAgentInstanceUuid = new AtomicReference<>();
        RecordingRail delegate = new RecordingRail() {
            @Override
            public void beforeModelCall(AgentCallbackContext ctx) {
                observedAgentId.set(Context.current().get(AgentInstanceIdSpanProcessor.CTX_AGENT_ID));
                observedAgentInstanceUuid.set(
                        Context.current().get(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID));
            }
        };
        SessionFilteredAgentRail rail = new SessionFilteredAgentRail(
                "conv-1", delegate, null, null, null, null, "edp-agent", "agent-uuid-1");
        AgentCallbackContext ctx = ctxWithSession("conv-1");

        rail.beforeInvoke(ctx);
        CompletableFuture.runAsync(() -> rail.beforeModelCall(ctx)).join();
        rail.afterInvoke(ctx);

        assertThat(observedAgentId).hasValue("edp-agent");
        assertThat(observedAgentInstanceUuid).hasValue("agent-uuid-1");
    }

    @Test
    void sameConversationUsesBoundCollector() {
        var firstCollector = org.mockito.Mockito.mock(AuditEventCollector.class);
        var secondCollector = org.mockito.Mockito.mock(AuditEventCollector.class);
        var firstInputs = org.mockito.Mockito.mock(InvokeInputs.class);
        var secondInputs = org.mockito.Mockito.mock(InvokeInputs.class);
        org.mockito.Mockito.when(firstInputs.getQuery()).thenReturn("query-a");
        org.mockito.Mockito.when(firstInputs.getResult()).thenReturn(Map.of("content", "answer-a"));
        org.mockito.Mockito.when(secondInputs.getQuery()).thenReturn("query-b");
        org.mockito.Mockito.when(secondInputs.getResult()).thenReturn(Map.of("content", "answer-b"));
        var firstContext = AgentCallbackContext.builder().session(sessionOf("same")).inputs(firstInputs).build();
        var secondContext = AgentCallbackContext.builder().session(sessionOf("same")).inputs(secondInputs).build();
        var first = new SessionFilteredAgentRail("same", new RecordingRail(), null,
                new EgressContextStash.Local(), firstCollector, null, null);
        var second = new SessionFilteredAgentRail("same", new RecordingRail(), null,
                new EgressContextStash.Local(), secondCollector, null, null);
        try (var global = org.mockito.Mockito.mockStatic(AuditEventBridge.class)) {
            first.beforeInvoke(firstContext);
            second.beforeInvoke(secondContext);
            second.afterInvoke(secondContext);
            first.afterInvoke(firstContext);
            org.mockito.Mockito.verify(firstCollector).recordExchange("same", "query-a", "{content=answer-a}");
            org.mockito.Mockito.verify(secondCollector).recordExchange("same", "query-b", "{content=answer-b}");
            org.mockito.Mockito.verifyNoMoreInteractions(firstCollector, secondCollector);
            global.verifyNoInteractions();
        }
    }
}
