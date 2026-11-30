/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.bus.consumer.a2a.RequestHandlerBusA2aBridge;
import com.openjiuwen.service.bus.consumer.model.AgentBusEventEnvelope;
import com.openjiuwen.service.bus.consumer.model.BusConsumptionDecision;
import com.openjiuwen.service.bus.consumer.model.BusDispatchResult;
import com.openjiuwen.service.bus.consumer.model.BusResponseProjection;
import com.openjiuwen.service.bus.consumer.projection.AgentBusProjectionJsonCodec;
import com.openjiuwen.service.bus.consumer.store.InMemoryBusTaskAdmissionStore;
import com.openjiuwen.service.bus.consumer.validation.BusEnvelopeValidator;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;

import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Tests RuntimeBusEventConsumer behavior.
 *
 * @since 2026-07-22
 */
class RuntimeBusEventConsumerTest {
    @Test
    void consumesOnceAndDeduplicatesCreation() {
        AtomicInteger calls = new AtomicInteger();
        RequestHandlerBusA2aBridge bridge = bridge((e, payload) -> {
            calls.incrementAndGet();
            return new BusDispatchResult("task-1", null, null, false);
        });
        RuntimeBusEventConsumer consumer = consumer(bridge, e -> e.inlinePayload());
        AgentBusEventEnvelope event = event("CLIENT_INVOCATION_REQUESTED", "idem-1");
        assertThat(consumer.consume(event, null).type()).isEqualTo(BusConsumptionDecision.Type.ACK_CONSUMED);
        assertThat(consumer.consume(event, null).type()).isEqualTo(BusConsumptionDecision.Type.ACK_CONSUMED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void retriesTransientBridgeFailure() {
        RuntimeBusEventConsumer consumer = consumer(bridge((e, p) -> {
            throw new IllegalStateException("down");
        }), e -> e.inlinePayload());
        assertThat(consumer.consume(event("A2A_CALL_REQUESTED", "idem-2"), null).type())
                .isEqualTo(BusConsumptionDecision.Type.RETRY);
    }

    @Test
    void passesReservedTaskIdToTaskAwareBridge() {
        AtomicInteger calls = new AtomicInteger();
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge() {
            @Override
            public boolean supportsReservedTaskId() {
                return true;
            }

            @Override
            public BusDispatchResult handle(AgentBusEventEnvelope event, byte[] payload, String reservedTaskId) {
                calls.incrementAndGet();
                assertThat(reservedTaskId).startsWith("bus-");
                return new BusDispatchResult(reservedTaskId, null, null, false);
            }
        };
        RuntimeBusEventConsumer consumer = consumer(bridge, e -> e.inlinePayload());
        assertThat(consumer.consume(event("CLIENT_INVOCATION_REQUESTED", "idem-aware"), null).type())
                .isEqualTo(BusConsumptionDecision.Type.ACK_CONSUMED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void continuationUsesExistingTaskIdWithoutTaskIdAwareExtension() {
        AtomicInteger calls = new AtomicInteger();
        RequestHandlerBusA2aBridge bridge = new RequestHandlerBusA2aBridge() {
            @Override
            public BusDispatchResult handle(AgentBusEventEnvelope event, byte[] payload) {
                calls.incrementAndGet();
                return new BusDispatchResult("existing-task", null, null, false);
            }

            @Override
            public Optional<String> requestedTaskId(AgentBusEventEnvelope event, byte[] payload) {
                return Optional.of("existing-task");
            }
        };
        assertThat(consumer(bridge, e -> e.inlinePayload())
                .consume(event("CLIENT_INVOCATION_REQUESTED", "continuation"), null).type())
                .isEqualTo(BusConsumptionDecision.Type.ACK_CONSUMED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void controlTaskNotFoundPublishesDeterministicFailedProjection() {
        var published = new ArrayList<BusResponseProjection>();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        RuntimeBusEventConsumer consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                e -> e.inlinePayload(),
                new InMemoryBusTaskAdmissionStore(),
                bridge((e, p) -> new BusDispatchResult(null, null, null, false)),
                new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));
        var decision = consumer.consume(event("CLIENT_INVOCATION_QUERY_REQUESTED", "query-missing"), null);
        assertThat(decision.type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(published).singleElement().satisfies(projection -> {
            assertThat(projection.eventType()).isEqualTo("INVOCATION_FAILED");
            assertThat(projection.data()).containsEntry("errorCode", "TASK_NOT_FOUND").containsEntry("retryable",
                    false);
            var codec = new AgentBusProjectionJsonCodec();
            var decoded = codec.decode(codec.encode(projection), projection.eventType());
            assertThat(decoded.responseId().asText()).isEqualTo("query-missing");
            assertThat(decoded.responseError().path("message").asText()).isEqualTo("TASK_NOT_FOUND");
        });
    }

    @Test
    void malformedJsonPublishesPayloadInvalidWithJsonRpcParseError() {
        var published = new ArrayList<BusResponseProjection>();
        var admissionStore = new InMemoryBusTaskAdmissionStore();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        RuntimeBusEventConsumer consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                AgentBusEventEnvelope::inlinePayload, admissionStore, bridge((event, payload) -> {
                    throw new AssertionError("malformed payload must not reach dispatch");
                }), new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));
        AgentBusEventEnvelope malformed = new AgentBusEventEnvelope("CLIENT_INVOCATION_REQUESTED", "message-bad",
                "tenant-a", "source", "runtime-a", null, "corr-bad", "trace-bad", "idem-bad",
                now.plusSeconds(60), "not-json".getBytes(java.nio.charset.StandardCharsets.UTF_8), null);

        assertThat(consumer.consume(malformed, null).type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(admissionStore.find("tenant-a", "idem-bad")).isEmpty();
        assertThat(published).singleElement().satisfies(projection -> {
            assertThat(projection.eventType()).isEqualTo("INVOCATION_FAILED");
            assertThat(projection.taskId()).isNull();
            assertThat(projection.data()).containsEntry("errorCode", "PAYLOAD_INVALID")
                    .containsEntry("retryable", false);
            assertThat(projection.data().get("a2aResponse")).isInstanceOfSatisfying(String.class, response ->
                    assertThat(response).contains("\"jsonrpc\":\"2.0\"", "\"id\":null",
                            "\"code\":-32700", "\"message\":\"Parse error\""));
        });
    }

    @Test
    void getTaskProtocolErrorRetainsQueryId() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onGetTask(any(), any())).thenThrow(new TaskNotFoundError());
        var published = new ArrayList<BusResponseProjection>();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        var consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                AgentBusEventEnvelope::inlinePayload, new InMemoryBusTaskAdmissionStore(),
                new RequestHandlerBusA2aBridge(handler), new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));
        byte[] payload = ("{\"jsonrpc\":\"2.0\",\"id\":\"query-1\",\"method\":\"GetTask\","
                + "\"params\":{\"id\":\"missing-task\",\"tenant\":\"tenant-a\"}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var envelope = new AgentBusEventEnvelope("A2A_CALL_QUERY_REQUESTED", "message-query", "tenant-a", "source",
                "runtime-a", null, "corr-query", "trace-query", "idem-query", now.plusSeconds(60), payload, null);
        assertThat(consumer.consume(envelope, payload).type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(published).singleElement().satisfies(projection -> {
            var codec = new AgentBusProjectionJsonCodec();
            var decoded = codec.decode(codec.encode(projection), projection.eventType());
            assertThat(decoded.responseId().asText()).isEqualTo("query-1");
            assertThat(decoded.responseError().path("code").asInt()).isEqualTo(-32001);
            assertThat(decoded.errorCode()).isEqualTo("TASK_NOT_FOUND");
        });
    }

    @Test
    void admissionRejectionProjectsBusinessCodeAndRetryable() {
        RequestHandler handler = mock(RequestHandler.class);
        TaskAdmissionService service = mock(TaskAdmissionService.class);
        when(service.checkEventSafety()).thenReturn(Optional.empty());
        when(service.tryAcquire()).thenReturn(false);
        when(service.classifyPoolExhaustion())
                .thenReturn(TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
        var published = new ArrayList<BusResponseProjection>();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        var consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                AgentBusEventEnvelope::inlinePayload, new InMemoryBusTaskAdmissionStore(),
                new RequestHandlerBusA2aBridge(() -> handler, () -> null, () -> service),
                new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));

        var decision = consumer.consume(sendEvent("idem-adm"), null);

        assertThat(decision.type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(published).singleElement().satisfies(projection -> {
            assertThat(projection.data()).containsEntry("errorCode", "A2A_ERROR_-32603")
                    .containsEntry("retryable", true)
                    .containsEntry("businessCode", TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_OVERLOADED);
            assertThat(projection.data().get("a2aResponse")).isInstanceOfSatisfying(String.class, response -> {
                assertThat(response).contains("\"code\":-32603",
                        "\"message\":\"Agent Runtime is temporarily unavailable\"",
                        "\"data\":{\"businessCode\":\"EVENT_QUEUE_OVERLOADED\"}");
                assertThat(response).doesNotContain("details");
            });
        });
    }

    @Test
    void legacyAdmissionMessageStillProjectsRetryable() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new A2AError(A2AErrorCodes.INTERNAL.code(),
                "Service Unavailable: concurrent task limit reached", null));
        var published = new ArrayList<BusResponseProjection>();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        var consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                AgentBusEventEnvelope::inlinePayload, new InMemoryBusTaskAdmissionStore(),
                new RequestHandlerBusA2aBridge(() -> handler, () -> null, () -> null),
                new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));

        var decision = consumer.consume(sendEvent("idem-legacy"), null);

        assertThat(decision.type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(published).singleElement().satisfies(projection -> {
            assertThat(projection.data()).containsEntry("retryable", true)
                    .containsEntry("businessCode", TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED);
        });
    }

    @Test
    void neutralMessageWithoutBusinessCodeIsNotAdmission() {
        RequestHandler handler = mock(RequestHandler.class);
        when(handler.onMessageSend(any(), any())).thenThrow(new A2AError(A2AErrorCodes.INTERNAL.code(),
                "Agent Runtime is temporarily unavailable", null));
        var published = new ArrayList<BusResponseProjection>();
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        var consumer = new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"),
                AgentBusEventEnvelope::inlinePayload, new InMemoryBusTaskAdmissionStore(),
                new RequestHandlerBusA2aBridge(() -> handler, () -> null, () -> null),
                new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(),
                        published::add));

        var decision = consumer.consume(sendEvent("idem-neutral"), null);

        assertThat(decision.type()).isEqualTo(BusConsumptionDecision.Type.ACK_REJECTED);
        assertThat(published).singleElement()
                .satisfies(projection -> assertThat(projection.data()).containsEntry("retryable", false));
    }

    private RuntimeBusEventConsumer consumer(RequestHandlerBusA2aBridge bridge,
            Function<AgentBusEventEnvelope, byte[]> resolver) {
        Instant now = Instant.parse("2026-07-20T00:00:00Z");
        return new RuntimeBusEventConsumer(
                new BusEnvelopeValidator(Clock.fixed(now, ZoneOffset.UTC), "tenant-a", "runtime-a"), resolver,
                new InMemoryBusTaskAdmissionStore(), bridge, new BusTaskProjectionCoordinator(
                        new com.openjiuwen.service.bus.consumer.store.InMemoryBusResponseProjectionStore(), p -> {
                        }));
    }

    private static RequestHandlerBusA2aBridge bridge(
            BiFunction<AgentBusEventEnvelope, byte[], BusDispatchResult> dispatch) {
        return new RequestHandlerBusA2aBridge() {
            @Override
            public BusDispatchResult handle(AgentBusEventEnvelope event, byte[] payload) {
                return dispatch.apply(event, payload);
            }
        };
    }

    private AgentBusEventEnvelope event(String type, String key) {
        byte[] payload = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + key
                + "\",\"method\":\"SendMessage\",\"params\":{}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new AgentBusEventEnvelope(type, key, "tenant-a", "source", "runtime-a", null, "corr-1", "trace-1",
                key, Instant.parse("2026-07-20T00:01:00Z"), payload, null);
    }

    private AgentBusEventEnvelope sendEvent(String key) {
        byte[] payload = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + key
                + "\",\"method\":\"SendMessage\",\"params\":{\"message\":{"
                + "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hi\"}],\"messageId\":\"m1\"}}}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new AgentBusEventEnvelope("CLIENT_INVOCATION_REQUESTED", key, "tenant-a", "source", "runtime-a",
                null, "corr-1", "trace-1", key, Instant.parse("2026-07-20T00:01:00Z"), payload, null);
    }
}
