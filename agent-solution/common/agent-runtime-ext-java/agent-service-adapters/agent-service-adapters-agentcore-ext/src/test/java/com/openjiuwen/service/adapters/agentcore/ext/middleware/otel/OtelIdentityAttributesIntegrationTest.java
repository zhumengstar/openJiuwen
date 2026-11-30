/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 端到端：经 {@link OtelSdkFactory} 真实 pipeline 导出的 span 上，{@code openjiuwen.task.id}
 * （chain span，取自 {@link TraceContextCarrier}）与 {@code openjiuwen.agent.instance_id}
 * （任意 span，取自 AgentCard id + per-agent-object UUID）确实落地。
 */
class OtelIdentityAttributesIntegrationTest {
    private static final AttributeKey<String> TASK_ID = AttributeKey.stringKey("openjiuwen.task.id");
    private static final AttributeKey<String> AGENT_INSTANCE_ID =
            AttributeKey.stringKey("openjiuwen.agent.instance_id");

    @AfterEach
    void cleanup() {
        SessionContextHolder.clearCurrentSession();
    }

    private static OtelTracerConfig config() {
        return OtelTracerConfig.builder()
                .exporterType("otlp")
                .exporterEndpoint("http://localhost:4317")
                .serviceName("edp-agent")
                .isRedactionEnabled(false)
                .maxAttrLength(-1)
                .build();
    }

    private static TraceContextCarrier carrierOf(String conversationId, String currentRunId) {
        TraceContextCarrier carrier = TraceContextCarrier.create(86400L);
        carrier.put(conversationId,
                new TraceContextCarrier.Entry("t", false, "a2a", "tenant", Instant.now()));
        carrier.updateCurrentRunId(conversationId, currentRunId);
        return carrier;
    }

    private static void bindSession(String conversationId) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(conversationId);
        SessionContextHolder.setCurrentSession(session);
    }

    @Test
    void chainSpanExportsTaskIdAndAgentInstanceId() {
        TraceContextCarrier carrier = carrierOf("conv-1", "task-9#2");
        bindSession("conv-1");

        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config(), exporter, "inst-1", () -> carrier);
        try {
            Context parent = Context.root()
                    .with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent")
                    .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, "agent-uuid-1");
            try (Scope ignored = parent.makeCurrent()) {
                Span span = provider.get("test").spanBuilder("chain.EDPAgent").startSpan();
                span.end();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);

            List<SpanData> spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(1);
            SpanData data = spans.get(0);
            assertThat(data.getAttributes().get(TASK_ID)).isEqualTo("task-9");
            assertThat(data.getAttributes().get(AGENT_INSTANCE_ID)).isEqualTo("EDPAgent@agent-uuid-1");
        } finally {
            provider.close();
        }
    }

    @Test
    void nonChainSpanExportsAgentInstanceIdWithoutTaskId() {
        TraceContextCarrier carrier = carrierOf("conv-1", "task-9#2");
        bindSession("conv-1");

        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config(), exporter, "inst-1", () -> carrier);
        try {
            Context parent = Context.root()
                    .with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent")
                    .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, "agent-uuid-1");
            try (Scope ignored = parent.makeCurrent()) {
                Span span = provider.get("test").spanBuilder("llm.model-x").startSpan();
                span.end();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);

            List<SpanData> spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(1);
            SpanData data = spans.get(0);
            assertThat(data.getAttributes().get(TASK_ID)).isNull();
            assertThat(data.getAttributes().get(AGENT_INSTANCE_ID)).isEqualTo("EDPAgent@agent-uuid-1");
        } finally {
            provider.close();
        }
    }

    @Test
    void sameProcessDistinguishesAgentObjectsWithSameLogicalId() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config(), exporter, "same-service", () -> null);
        try {
            for (String instanceUuid : List.of("agent-uuid-1", "agent-uuid-2")) {
                Context parent = Context.root()
                        .with(AgentInstanceIdSpanProcessor.CTX_AGENT_ID, "EDPAgent")
                        .with(AgentInstanceIdSpanProcessor.CTX_AGENT_INSTANCE_UUID, instanceUuid);
                try (Scope ignored = parent.makeCurrent()) {
                    provider.get("test").spanBuilder("chain.EDPAgent").startSpan().end();
                }
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);

            List<SpanData> spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(2);
            assertThat(spans)
                    .extracting(data -> data.getResource()
                            .getAttribute(AttributeKey.stringKey("service.instance.id")))
                    .containsOnly("same-service");
            assertThat(spans)
                    .extracting(data -> data.getAttributes().get(AGENT_INSTANCE_ID))
                    .containsExactlyInAnyOrder("EDPAgent@agent-uuid-1", "EDPAgent@agent-uuid-2");
        } finally {
            provider.close();
        }
    }

    @Test
    void withoutAgentIdentityOnlyServiceInstanceRemainsInResource() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config(), exporter, "inst-1", () -> null);
        try {
            Span span = provider.get("test").spanBuilder("chain.EDPAgent").startSpan();
            span.end();
            provider.forceFlush().join(5, TimeUnit.SECONDS);

            List<SpanData> spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(1);
            SpanData data = spans.get(0);
            assertThat(data.getAttributes().get(TASK_ID)).isNull();
            assertThat(data.getAttributes().get(AGENT_INSTANCE_ID)).isNull();
            assertThat(data.getResource()
                    .getAttribute(AttributeKey.stringKey("service.instance.id"))).isEqualTo("inst-1");
        } finally {
            provider.close();
        }
    }
}
