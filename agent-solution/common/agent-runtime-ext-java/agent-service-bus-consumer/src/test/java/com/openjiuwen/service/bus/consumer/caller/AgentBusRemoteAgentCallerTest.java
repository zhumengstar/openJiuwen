/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.caller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingReceipt;
import com.openjiuwen.bus.forwarding.spi.broker.BrokerInboundMessage;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.bus.consumer.a2a.A2aJsonRpcResponseSerializer;
import com.openjiuwen.service.bus.consumer.model.BusResponseProjection;
import com.openjiuwen.service.bus.consumer.projection.AgentBusProjectionJsonCodec;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Tests the non-streaming Runtime-to-Runtime Agent Bus caller path.
 *
 * @since 2026-08-04
 */
class AgentBusRemoteAgentCallerTest {
    private HttpServer server;
    private List<ForwardingEnvelope> submitted;
    private AgentBusRequestSubmitter requestSubmitter;
    private AgentBusRemoteAgentCaller caller;
    private Executor callerExecutor = Runnable::run;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/agents/agent-b/instances", exchange -> respond(exchange, 200,
                "{\"agentId\":\"agent-b\",\"instances\":[{\"serviceId\":\"runtime-b\","
                        + "\"routeHandle\":\"route-b\"}]}"));
        server.createContext("/v2/route-handle:resolve", exchange -> respond(exchange, 200,
                "{\"endpointUrl\":\"http://runtime-b:8080\",\"instanceId\":\"runtime-b-1\"}"));
        server.start();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        submitted = new CopyOnWriteArrayList<>();
        requestSubmitter = envelope -> {
            submitted.add(envelope);
            return ForwardingReceipt.accepted(envelope.messageId(), envelope.tenantId(),
                    System.currentTimeMillis());
        };
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void queriesTaskWhenNonStreamingTerminalArrivesFirst() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));

        assertThat(submitted).singleElement().satisfies(record -> {
            assertThat(record.eventType()).isEqualTo(AgentBusEventType.A2A_CALL_REQUESTED);
            assertThat(record.targetServiceId()).isEqualTo("runtime-b");
            assertThat(record.routeHandle().value()).isEqualTo("route-b");
            assertThat(record.originalCaller()).isEqualTo("runtime-a");
            assertThat(record.inlinePayload()).contains("\"method\":\"SendMessage\"")
                    .contains("\"messageId\":\"" + record.messageId().value() + "\"")
                    .contains("\"contextId\":\"context-a\"");
        });

        ForwardingEnvelope request = submitted.get(0);
        assertThat(caller.accept(response(request, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(request, AgentBusEventType.A2A_CALL_ACCEPTED, "task-b",
                        Map.of("idempotencyResult", "NEW"))))).isTrue();

        Task completed = Task.builder().id("task-b").contextId("context-a")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
        String json = A2aJsonRpcResponseSerializer.streamingEvent(request.messageId().value(), completed);
        caller.accept(response(request, AgentBusEventType.A2A_CALL_TERMINAL,
                projection(request, AgentBusEventType.A2A_CALL_TERMINAL, "task-b",
                        Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json))));

        assertThat(future).isNotDone();
        completeQuery("task-b", completed);

        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
        assertThat(future.join().remoteTaskId()).isEqualTo("task-b");
        assertThat(caller.pendingCount()).isZero();
        assertThat(caller.accept(response(request, AgentBusEventType.A2A_CALL_TERMINAL,
                "legacy-descriptor"))).isFalse();
    }

    @Test
    void rejectsLegacyBareTaskAndMessageProjectionFormats() {
        AgentBusProjectionDecoder decoder = new AgentBusProjectionDecoder();
        assertThatThrownBy(() -> decoder.decode("a2aResponseType=Task", "A2A_CALL_RESPONSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROJECTION_PAYLOAD_INVALID");
        assertThatThrownBy(() -> decoder.decode("a2aResponseType=Message", "A2A_CALL_RESPONSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PROJECTION_PAYLOAD_INVALID");
    }

    @Test
    void mapsRejectedProjectionToRemoteRejectedOutcome() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();

        assertThat(caller.accept(response(request, AgentBusEventType.A2A_CALL_REJECTED,
                projection(request, AgentBusEventType.A2A_CALL_REJECTED, "task-b",
                        Map.of("reason", "denied", "retryable", false))))).isTrue();

        assertThat(future.join().resultCategory()).isEqualTo("REMOTE_REJECTED");
        assertThat(future.join().remoteTaskId()).isEqualTo("task-b");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void rejectsCallbackModeBeforeSubmittingToBus() {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                        Map.of("runtime.a2a.callbackUrl", "http://callback.example/a2a")),
                observer(new ArrayList<>()));

        assertThatThrownBy(future::join).hasCauseInstanceOf(UnsupportedOperationException.class);
        assertThat(submitted).isEmpty();
    }

    @Test
    void rejectsMismatchedJsonRpcResponseId() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();
        Task completed = task("task-b", TaskState.TASK_STATE_COMPLETED);
        String json = A2aJsonRpcResponseSerializer.streamingEvent("another-request", completed);

        caller.accept(response(request, AgentBusEventType.A2A_CALL_TERMINAL,
                projection(request, AgentBusEventType.A2A_CALL_TERMINAL, "task-b",
                        Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json))));

        assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("response id");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void rejectsResponseFromUnexpectedTenantOrRoute() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();
        String accepted = projection(request, AgentBusEventType.A2A_CALL_ACCEPTED, "task-b",
                Map.of("idempotencyResult", "NEW"));
        BrokerInboundMessage wrongRoute = new BrokerInboundMessage("tenant-a", "response-wrong", "eventbus-01",
                "runtime-a", "runtime-caller-runtime-a", null, request.correlationId(),
                AgentBusEventType.A2A_CALL_ACCEPTED, request.traceId(), request.idempotencyKey(),
                "route-x", "agent-runtime-response", request.deadlineMillisEpoch(), accepted, null);

        assertThat(caller.accept(wrongRoute)).isTrue();
        assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("route");
        assertThat(caller.pendingCount()).isZero();
    }

    /**
     * The relay overwrites {@code sourceServiceId} with its own serviceId on every hop, so a
     * response observed on the Bus never carries the callee's serviceId — pinning the responder
     * on that field rejects every real BUS remote call. The responder identity lives in the
     * pass-through {@code routeHandle} instead.
     *
     * @throws Exception when the relayed response fixture cannot be serialized
     */
    @Test
    void acceptsResponseRelayedWithRewrittenSourceServiceId() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();
        String json = A2aJsonRpcResponseSerializer.streamingEvent(request.messageId().value(),
                task("task-b", TaskState.TASK_STATE_COMPLETED));
        String terminal = projection(request, AgentBusEventType.A2A_CALL_TERMINAL, "task-b",
                Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json));
        BrokerInboundMessage relayed = new BrokerInboundMessage("tenant-a", "response-relayed", "eventbus-01",
                "runtime-a", "runtime-caller-runtime-a", null, request.correlationId(),
                AgentBusEventType.A2A_CALL_TERMINAL, request.traceId(), request.idempotencyKey(),
                request.routeHandle().value(), "agent-runtime-response", request.deadlineMillisEpoch(),
                terminal, null);

        assertThat(caller.accept(relayed)).isTrue();
        completeQuery("task-b", task("task-b", TaskState.TASK_STATE_COMPLETED));
        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
        assertThat(future.join().remoteTaskId()).isEqualTo("task-b");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void mapsEmbeddedJsonRpcErrorToExceptionalCompletion() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();
        String error = "{\"jsonrpc\":\"2.0\",\"id\":\"" + request.messageId().value()
                + "\",\"error\":{\"code\":-32603,\"message\":\"remote failure\"}}";

        caller.accept(response(request, AgentBusEventType.A2A_CALL_FAILED,
                projection(request, AgentBusEventType.A2A_CALL_FAILED, null,
                        Map.of("errorCode", "REMOTE_FAILURE", "retryable", false, "a2aResponse", error))));

        assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("remote failure");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void removesPendingCallAfterResponseTimeout() throws Exception {
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 20L);

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));

        assertThatThrownBy(future::join).hasCauseInstanceOf(TimeoutException.class);
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void opensSseAfterStreamReadyAndForwardsChunks() throws Exception {
        AtomicReference<BusTaskSubscriptionClient.SubscriptionRequest> subscriptionRequest = new AtomicReference<>();
        AtomicReference<Consumer<ClientEvent>> streamEvents = new AtomicReference<>();
        AtomicBoolean subscriptionClosed = new AtomicBoolean();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, (request, events, completion, error) -> {
                    subscriptionRequest.set(request);
                    streamEvents.set(events);
                    return () -> subscriptionClosed.set(true);
                });
        List<TaskArtifactUpdateEvent> artifacts = new ArrayList<>();
        RemoteAgentCaller.EventObserver eventObserver = observer(artifacts);

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), eventObserver);
        ForwardingEnvelope request = submittedSingle();
        assertThat(request.inlinePayload()).contains("\"method\":\"SendStreamingMessage\"");
        caller.accept(response(request, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(request, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(request, AgentBusEventType.A2A_STREAM_READY,
                projection(request, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "ref-1"))));

        assertThat(subscriptionRequest.get().endpointUrl()).isEqualTo("http://runtime-b:8080");
        assertThat(subscriptionRequest.get().taskId()).isEqualTo("task-stream");
        assertThat(subscriptionRequest.get().streamReference()).isEqualTo("ref-1");
        streamEvents.get().accept(artifactEvent("task-stream", "partial"));
        streamEvents.get().accept(new TaskEvent(task("task-stream", TaskState.TASK_STATE_COMPLETED)));

        assertThat(artifacts).singleElement().satisfies(update ->
                assertThat(update.artifact().parts()).singleElement().isEqualTo(new TextPart("partial")));
        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
        assertThat(subscriptionClosed).isTrue();
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void refreshesStreamReferenceOnceAfterSubscriptionFailure() throws Exception {
        List<Consumer<ClientEvent>> streamEvents = new ArrayList<>();
        List<Consumer<Throwable>> streamErrors = new ArrayList<>();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, (request, events, completion, error) -> {
                    streamEvents.add(events);
                    streamErrors.add(error);
                    return () -> { };
                });

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(new ArrayList<>()));
        ForwardingEnvelope create = submittedSingle();
        caller.accept(response(create, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(create, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(create, AgentBusEventType.A2A_STREAM_READY,
                projection(create, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "expired"))));
        streamErrors.get(0).accept(new IllegalStateException("expired stream reference"));

        assertThat(submitted).hasSize(2);
        ForwardingEnvelope refresh = submitted.stream()
                .filter(record -> record.eventType() == AgentBusEventType.A2A_STREAM_SUBSCRIBE_REQUESTED)
                .findFirst().orElseThrow();
        assertThat(refresh.inlinePayload()).contains("\"method\":\"SubscribeToTask\"")
                .contains("\"id\":\"task-stream\"");
        assertThat(refresh.correlationId()).isEqualTo(create.correlationId());

        caller.accept(response(refresh, AgentBusEventType.A2A_STREAM_READY,
                projection(refresh, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "fresh"))));
        assertThat(streamEvents).hasSize(2);
        streamEvents.get(1).accept(new TaskEvent(task("task-stream", TaskState.TASK_STATE_COMPLETED)));
        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
    }

    @Test
    void validatesErrorResponseAgainstRefreshedSubscriptionRequestId() throws Exception {
        AtomicReference<Consumer<Throwable>> streamError = new AtomicReference<>();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, (request, events, completion, error) -> {
                    streamError.set(error);
                    return () -> { };
                });

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(new ArrayList<>()));
        ForwardingEnvelope create = submittedSingle();
        caller.accept(response(create, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(create, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(create, AgentBusEventType.A2A_STREAM_READY,
                projection(create, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "expired"))));
        streamError.get().accept(new IllegalStateException("expired stream reference"));
        ForwardingEnvelope refresh = submitted.get(1);
        String error = "{\"jsonrpc\":\"2.0\",\"id\":\"" + refresh.messageId().value()
                + "\",\"error\":{\"code\":-32603,\"message\":\"refresh failed\"}}";

        caller.accept(response(refresh, AgentBusEventType.A2A_CALL_FAILED,
                projection(refresh, AgentBusEventType.A2A_CALL_FAILED, "task-stream",
                        Map.of("errorCode", "REFRESH_FAILED", "retryable", false, "a2aResponse", error))));

        assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refresh failed");
    }

    @Test
    void cancellingFutureClosesLocalSseSubscription() throws Exception {
        AtomicBoolean subscriptionClosed = new AtomicBoolean();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, (request, events, completion, error) ->
                        () -> subscriptionClosed.set(true));

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(new ArrayList<>()));
        ForwardingEnvelope request = submittedSingle();
        caller.accept(response(request, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(request, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(request, AgentBusEventType.A2A_STREAM_READY,
                projection(request, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "ref-1"))));

        assertThat(future.cancel(true)).isTrue();
        assertThat(subscriptionClosed).isTrue();
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void queriesTaskWhenRemoteTaskIsAlreadyTerminal() throws Exception {
        AtomicReference<Consumer<Throwable>> streamError = new AtomicReference<>();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, (request, events, completion, error) -> {
                    streamError.set(error);
                    return () -> { };
                });
        List<TaskArtifactUpdateEvent> artifacts = new ArrayList<>();

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(artifacts));
        ForwardingEnvelope create = submittedSingle();
        caller.accept(response(create, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(create, AgentBusEventType.A2A_CALL_ACCEPTED, "task-fast",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(create, AgentBusEventType.A2A_STREAM_READY,
                projection(create, AgentBusEventType.A2A_STREAM_READY, "task-fast",
                        Map.of("streamRef", "ref-1"))));
        streamError.get().accept(new UnsupportedOperationError(null,
                "Cannot subscribe to task task-fast - task is in terminal state: TASK_STATE_COMPLETED", null));

        assertThat(submitted).hasSize(2);
        assertThat(future).isNotDone();

        String json = A2aJsonRpcResponseSerializer.streamingEvent(create.messageId().value(),
                taskWithArtifact("task-fast", "final result"));
        caller.accept(response(create, AgentBusEventType.A2A_CALL_TERMINAL,
                projection(create, AgentBusEventType.A2A_CALL_TERMINAL, "task-fast",
                        Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json))));

        assertThat(future).isNotDone();
        completeQuery("task-fast", taskWithArtifact("task-fast", "final result"));

        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
        assertThat(artifacts).singleElement().satisfies(update ->
                assertThat(update.artifact().parts()).singleElement()
                        .isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("final result")));
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void waitsForTheBusTerminalProjectionAfterStreamRefreshesAreExhausted() throws Exception {
        List<Consumer<Throwable>> streamErrors = new ArrayList<>();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, 30_000L, (request, events, completion, error) -> {
                    streamErrors.add(error);
                    return () -> { };
                });

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(new ArrayList<>()));
        ForwardingEnvelope create = submittedSingle();
        caller.accept(response(create, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(create, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(create, AgentBusEventType.A2A_STREAM_READY,
                projection(create, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "expired"))));
        streamErrors.get(0).accept(new IllegalStateException("expired stream reference"));
        ForwardingEnvelope refresh = submitted.get(1);
        caller.accept(response(refresh, AgentBusEventType.A2A_STREAM_READY,
                projection(refresh, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "fresh"))));
        streamErrors.get(1).accept(new IllegalStateException("expired stream reference"));

        assertThat(future).isNotDone();
        String json = A2aJsonRpcResponseSerializer.streamingEvent(refresh.messageId().value(),
                task("task-stream", TaskState.TASK_STATE_COMPLETED));
        caller.accept(response(refresh, AgentBusEventType.A2A_CALL_TERMINAL,
                projection(refresh, AgentBusEventType.A2A_CALL_TERMINAL, "task-stream",
                        Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json))));

        completeQuery("task-stream", taskWithArtifact("task-stream", "recovered"));

        assertThat(future.join().resultCategory()).isEqualTo("COMPLETED");
    }

    @Test
    void failsAfterTheGraceWindowWhenNoTerminalProjectionArrives() throws Exception {
        List<Consumer<Throwable>> streamErrors = new ArrayList<>();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        caller = new AgentBusRemoteAgentCaller(registry, requestSubmitter, Runnable::run,
                "tenant-a", "runtime-a", 30_000L, 50L, (request, events, completion, error) -> {
                    streamErrors.add(error);
                    return () -> { };
                });

        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), observer(new ArrayList<>()));
        ForwardingEnvelope create = submittedSingle();
        caller.accept(response(create, AgentBusEventType.A2A_CALL_ACCEPTED,
                projection(create, AgentBusEventType.A2A_CALL_ACCEPTED, "task-stream",
                        Map.of("idempotencyResult", "NEW"))));
        caller.accept(response(create, AgentBusEventType.A2A_STREAM_READY,
                projection(create, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "expired"))));
        streamErrors.get(0).accept(new IllegalStateException("expired stream reference"));
        ForwardingEnvelope refresh = submitted.get(1);
        caller.accept(response(refresh, AgentBusEventType.A2A_STREAM_READY,
                projection(refresh, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "fresh"))));
        streamErrors.get(1).accept(new IllegalStateException("stream is gone"));

        assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stream is gone");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void ignoresProtocolFailureWithoutCorrelationId() {
        caller.failProtocol(null, new IllegalArgumentException("correlationId is required"));

        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void terminalWaitLetsSseFinishWithoutQuery() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.events.get().accept(artifactEvent("task-stream", "partial"));
        sendTerminal(fixture.create);
        assertThat(fixture.future).isNotDone();
        assertThat(fixture.closed).isFalse();
        fixture.events.get().accept(new TaskEvent(taskWithArtifact("task-stream", "complete")));

        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("complete");
        assertThat(fixture.closed).isTrue();
        assertThat(submitted).hasSize(1);
    }

    @Test
    void sseFirstIgnoresLateTerminalAndSdkCancellation() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.events.get().accept(new TaskEvent(taskWithArtifact("task-stream", "complete")));
        fixture.error.get().accept(new IllegalStateException("SDK cancelled completed stream"));
        sendTerminal(fixture.create);

        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("complete");
        assertThat(submitted).hasSize(1);
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void terminalWaitQueriesOnceAndReplacesPartialArtifacts() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.events.get().accept(artifactEvent("task-stream", "partial"));
        long started = System.nanoTime();
        sendTerminal(fixture.create);
        sendTerminal(fixture.create);
        assertThat(fixture.querySubmitted.await(250, TimeUnit.MILLISECONDS)).isFalse();
        sendTerminal(fixture.create);
        assertThat(fixture.querySubmitted.await(2, TimeUnit.SECONDS)).isTrue();
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isBetween(390L, 650L);
        assertThat(fixture.closed).isTrue();
        assertThat(fixture.future).isNotDone();
        ForwardingEnvelope query = submitted.get(1);
        assertThat(query.correlationId()).isEqualTo(fixture.create.correlationId());
        assertThat(query.idempotencyKey()).isEqualTo(fixture.create.idempotencyKey());
        assertThat(query.deadlineMillisEpoch()).isEqualTo(fixture.create.deadlineMillisEpoch());
        assertThat(query.routeHandle()).isEqualTo(fixture.create.routeHandle());
        assertThat(query.messageId()).isNotEqualTo(fixture.create.messageId());
        sendTerminal(fixture.create);
        fixture.events.get().accept(artifactEvent("task-stream", "stale"));
        fixture.events.get().accept(new TaskEvent(taskWithArtifact("task-stream", "stale final")));
        assertThat(fixture.future).isNotDone();
        completeQuery("task-stream", taskWithArtifact("task-stream", "complete"));

        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("complete");
        assertThat(fixture.artifacts).hasSize(2);
        assertThat(fixture.artifacts.get(1).append()).isFalse();
        assertThat(fixture.artifacts.get(1).lastChunk()).isTrue();
        assertThat(fixture.order).containsExactly("artifact", "artifact", "status", "complete");
        assertThat(submitted).hasSize(2);
    }

    @Test
    void eofDuringTerminalWaitQueriesImmediately() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        sendTerminal(fixture.create);
        fixture.completion.get().run();
        assertThat(fixture.querySubmitted.getCount()).isZero();
        completeQuery("task-stream", taskWithArtifact("task-stream", "restored"));
        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("restored");
    }

    @Test
    void busSubscribeTerminalErrorQueriesWithoutAnotherRefresh() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new IllegalStateException("expired"));
        ForwardingEnvelope refresh = submitted.get(1);
        String json = "{\"jsonrpc\":\"2.0\",\"id\":\"" + refresh.messageId().value()
                + "\",\"error\":{\"code\":-32004,\"message\":\"task already terminal\"}}";
        caller.accept(response(refresh, AgentBusEventType.A2A_CALL_FAILED,
                projection(refresh, AgentBusEventType.A2A_CALL_FAILED, "task-stream",
                        Map.of("errorCode", "UNSUPPORTED", "retryable", false, "a2aResponse", json))));
        assertThat(fixture.querySubmitted.getCount()).isZero();
        sendTerminal(fixture.create);
        completeQuery("task-stream", taskWithArtifact("task-stream", "restored"));
        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("restored");
        assertThat(submitted).hasSize(3);
    }

    @Test
    void lateCreationResponseCannotCompleteQueryRecovery() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new UnsupportedOperationError());
        String json = A2aJsonRpcResponseSerializer.queryResult(fixture.create.messageId().value(),
                taskWithArtifact("task-stream", "old response"));
        caller.accept(response(fixture.create, AgentBusEventType.A2A_CALL_RESPONSE,
                projection(fixture.create, AgentBusEventType.A2A_CALL_RESPONSE, "task-stream",
                        Map.of("a2aResponse", json))));
        assertThat(fixture.future).isNotDone();
        completeQuery("task-stream", taskWithArtifact("task-stream", "restored"));
        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("restored");
    }

    @Test
    void rejectsNonTerminalGetTaskSnapshot() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new UnsupportedOperationError());
        completeQuery("task-stream", task("task-stream", TaskState.TASK_STATE_WORKING));
        assertThatThrownBy(fixture.future::join).hasMessageContaining("expected terminal Task");
        assertThat(fixture.artifacts).isEmpty();
    }

    @Test
    void rejectsGetTaskContextOrTerminalStateMismatch() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        sendTerminal(fixture.create);
        fixture.completion.get().run();
        completeQuery("task-stream", Task.builder().id("task-stream").contextId("wrong-context")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build());
        assertThatThrownBy(fixture.future::join).hasMessageContaining("contextId");

        fixture = startStream(30_000L);
        sendTerminal(fixture.create);
        fixture.completion.get().run();
        completeQuery("task-stream", task("task-stream", TaskState.TASK_STATE_FAILED));
        assertThatThrownBy(fixture.future::join).hasMessageContaining("expected terminal Task");
    }

    @Test
    void cancellationAndDeadlineStopTerminalWait() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        sendTerminal(fixture.create);
        fixture.future.cancel(false);
        assertThat(fixture.querySubmitted.await(450, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(fixture.closed).isTrue();

        fixture = startStream(200L);
        sendTerminal(fixture.create);
        assertThatThrownBy(fixture.future::join).hasCauseInstanceOf(TimeoutException.class);
        assertThat(fixture.querySubmitted.await(450, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(fixture.closed).isTrue();
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void fullNonStreamingResponseNeedsNoQuery() throws Exception {
        var future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null, Map.of()),
                observer(new ArrayList<>()));
        ForwardingEnvelope create = submittedSingle();
        String json = A2aJsonRpcResponseSerializer.queryResult(create.messageId().value(),
                taskWithArtifact("task-stream", "complete"));
        caller.accept(response(create, AgentBusEventType.A2A_CALL_RESPONSE,
                projection(create, AgentBusEventType.A2A_CALL_RESPONSE, "task-stream",
                        Map.of("a2aResponse", json))));
        assertThat(future.get(2, TimeUnit.SECONDS).result()).isEqualTo("complete");
        assertThat(submitted).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queryProtocolFailureClosesCallWithoutRetry(boolean failedProjection) throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new UnsupportedOperationError());
        ForwardingEnvelope query = submitted.get(1);
        String json = "{\"jsonrpc\":\"2.0\",\"id\":\"" + query.messageId().value()
                + "\",\"error\":{\"code\":-32001,\"message\":\"task not found\"}}";
        AgentBusEventType type = failedProjection
                ? AgentBusEventType.A2A_CALL_FAILED : AgentBusEventType.A2A_CALL_RESPONSE;
        caller.accept(response(query, type, projection(query, type, "task-stream",
                Map.of("a2aResponse", json, "errorCode", "TASK_NOT_FOUND", "retryable", false))));
        assertThatThrownBy(fixture.future::join).hasMessageContaining("task not found");
        assertThat(fixture.closed).isTrue();
        assertThat(caller.pendingCount()).isZero();
        assertThat(submitted).hasSize(2);
    }

    @Test
    void queryRecoveryKeepsOriginalDeadline() throws Exception {
        StreamFixture fixture = startStream(200L);
        fixture.error.get().accept(new UnsupportedOperationError());
        assertThat(submitted).hasSize(2);
        assertThat(submitted.get(1).deadlineMillisEpoch()).isEqualTo(fixture.create.deadlineMillisEpoch());
        assertThatThrownBy(fixture.future::join).hasCauseInstanceOf(TimeoutException.class);
        assertThat(caller.pendingCount()).isZero();
        assertThat(fixture.closed).isTrue();
    }

    @Test
    void rejectsGetTaskForAnotherTask() throws Exception {
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new UnsupportedOperationError());
        completeQuery("wrong-task", taskWithArtifact("wrong-task", "wrong result"));
        assertThatThrownBy(fixture.future::join).hasMessageContaining("Task id");
        assertThat(fixture.artifacts).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void obsoleteRefreshFailureCannotAbortQuery(boolean rejectReceipt) throws Exception {
        AgentBusRequestSubmitter original = requestSubmitter;
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        requestSubmitter = envelope -> {
            if (envelope.eventType() != AgentBusEventType.A2A_STREAM_SUBSCRIBE_REQUESTED) {
                return original.submit(envelope);
            }
            started.countDown();
            awaitRefreshRelease(release);
            if (rejectReceipt) {
                return ForwardingReceipt.rejected(envelope.messageId(), envelope.tenantId(),
                        ForwardingFailureCode.RECEIVER_UNAVAILABLE, System.currentTimeMillis());
            }
            throw new IllegalStateException("obsolete refresh failed");
        };
        StreamFixture fixture = startStream(30_000L);
        CompletableFuture<Void> refresh = CompletableFuture.runAsync(
                () -> fixture.error.get().accept(new IllegalStateException("stream broken")));
        try {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            sendTerminal(fixture.create);
            assertThat(fixture.querySubmitted.getCount()).isZero();
            release.countDown();
            refresh.get(2, TimeUnit.SECONDS);
            assertThat(fixture.future).isNotDone();
            completeQuery("task-stream", taskWithArtifact("task-stream", "restored"));
            assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("restored");
        } finally {
            release.countDown();
            fixture.future.cancel(false);
        }
    }

    @Test
    void activeRefreshSubmissionFailureStillFailsCall() throws Exception {
        AgentBusRequestSubmitter original = requestSubmitter;
        requestSubmitter = envelope -> {
            if (envelope.eventType() == AgentBusEventType.A2A_STREAM_SUBSCRIBE_REQUESTED) {
                throw new IllegalStateException("active refresh failed");
            }
            return original.submit(envelope);
        };
        StreamFixture fixture = startStream(30_000L);
        fixture.error.get().accept(new IllegalStateException("stream broken"));
        assertThatThrownBy(fixture.future::join).hasMessageContaining("active refresh failed");
        assertThat(caller.pendingCount()).isZero();
    }

    @Test
    void terminalChecksUseProvidedExecutor() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        callerExecutor = command -> {
            executions.incrementAndGet();
            command.run();
        };
        StreamFixture fixture = startStream(30_000L);
        sendTerminal(fixture.create);
        assertThat(fixture.querySubmitted.await(2, TimeUnit.SECONDS)).isTrue();
        // Initial submission, four terminal checkpoints, and GetTask submission.
        assertThat(executions).hasValue(6);
        completeQuery("task-stream", taskWithArtifact("task-stream", "restored"));
        assertThat(fixture.future.get(2, TimeUnit.SECONDS).result()).isEqualTo("restored");
    }

    private static void awaitRefreshRelease(CountDownLatch release) {
        try {
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("refresh release timed out");
            }
        } catch (InterruptedException failure) {
            throw new IllegalStateException("test interrupted", failure);
        }
    }

    private StreamFixture startStream(long timeout) throws Exception {
        submitted.clear();
        StreamFixture fixture = new StreamFixture();
        RuntimeRdcClient registry = new RuntimeRdcClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "token");
        AgentBusRequestSubmitter submitter = envelope -> {
            ForwardingReceipt receipt = requestSubmitter.submit(envelope);
            if (envelope.eventType() == AgentBusEventType.A2A_CALL_QUERY_REQUESTED) {
                fixture.querySubmitted.countDown();
            }
            return receipt;
        };
        caller = new AgentBusRemoteAgentCaller(registry, submitter, callerExecutor,
                "tenant-a", "runtime-a", timeout, (request, events, completion, error) -> {
                    fixture.events.set(events);
                    fixture.error.set(error);
                    fixture.completion.set(completion);
                    return () -> fixture.closed.set(true);
                });
        fixture.future = caller.callOutcome(new RemoteCall("agent-b", "hello", "context-a", null,
                Map.of(), Map.of(), true), new RemoteAgentCaller.EventObserver() {
                    /** {@inheritDoc} */
                    @Override
                    public void onStatus(TaskStatusUpdateEvent event) {
                        fixture.order.add("status");
                    }

                    /** {@inheritDoc} */
                    @Override
                    public void onArtifact(TaskArtifactUpdateEvent event) {
                        fixture.artifacts.add(event);
                        fixture.order.add("artifact");
                    }
                });
        fixture.future.whenComplete((outcome, failure) -> fixture.order.add("complete"));
        fixture.create = submittedSingle();
        caller.accept(response(fixture.create, AgentBusEventType.A2A_STREAM_READY,
                projection(fixture.create, AgentBusEventType.A2A_STREAM_READY, "task-stream",
                        Map.of("streamRef", "ref-1"))));
        return fixture;
    }

    private void sendTerminal(ForwardingEnvelope create) throws Exception {
        String json = A2aJsonRpcResponseSerializer.terminalFacts(create.messageId().value(),
                task("task-stream", TaskState.TASK_STATE_COMPLETED));
        caller.accept(response(create, AgentBusEventType.A2A_CALL_TERMINAL,
                projection(create, AgentBusEventType.A2A_CALL_TERMINAL, "task-stream",
                        Map.of("taskState", "TASK_STATE_COMPLETED", "a2aResponse", json))));
    }

    private static final class StreamFixture {
        private final AtomicReference<Consumer<ClientEvent>> events = new AtomicReference<>();
        private final AtomicReference<Consumer<Throwable>> error = new AtomicReference<>();
        private final AtomicReference<Runnable> completion = new AtomicReference<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final CountDownLatch querySubmitted = new CountDownLatch(1);
        private final List<TaskArtifactUpdateEvent> artifacts = new CopyOnWriteArrayList<>();
        private final List<String> order = new CopyOnWriteArrayList<>();
        private CompletableFuture<RemoteCallOutcome> future;
        private ForwardingEnvelope create;
    }

    private void completeQuery(String taskId, Task task) throws Exception {
        ForwardingEnvelope query = submitted.get(submitted.size() - 1);
        assertThat(query.eventType()).isEqualTo(AgentBusEventType.A2A_CALL_QUERY_REQUESTED);
        assertThat(query.inlinePayload()).contains("\"method\":\"GetTask\"");
        String json = A2aJsonRpcResponseSerializer.queryResult(query.messageId().value(), task);
        caller.accept(response(query, AgentBusEventType.A2A_CALL_RESPONSE,
                projection(query, AgentBusEventType.A2A_CALL_RESPONSE, taskId, Map.of("a2aResponse", json))));
    }

    private ForwardingEnvelope submittedSingle() {
        assertThat(submitted).hasSize(1);
        return submitted.get(0);
    }

    private static TaskUpdateEvent artifactEvent(String taskId, String text) {
        Task working = task(taskId, TaskState.TASK_STATE_WORKING);
        Artifact artifact = Artifact.builder().artifactId("artifact-1").parts(new TextPart(text)).build();
        TaskArtifactUpdateEvent update = TaskArtifactUpdateEvent.builder().taskId(taskId).contextId("context-a")
                .artifact(artifact).append(true).lastChunk(false).build();
        return new TaskUpdateEvent(working, update);
    }

    private static Task task(String taskId, TaskState state) {
        return Task.builder().id(taskId).contextId("context-a").status(new TaskStatus(state)).build();
    }

    private static Task taskWithArtifact(String taskId, String text) {
        Artifact artifact = Artifact.builder().artifactId("artifact-1").parts(new TextPart(text)).build();
        return Task.builder().id(taskId).contextId("context-a")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).artifacts(List.of(artifact)).build();
    }

    private static RemoteAgentCaller.EventObserver observer(List<TaskArtifactUpdateEvent> artifacts) {
        return new RemoteAgentCaller.EventObserver() {
            @Override
            public void onStatus(TaskStatusUpdateEvent event) {
            }

            @Override
            public void onArtifact(TaskArtifactUpdateEvent event) {
                artifacts.add(event);
            }
        };
    }

    private static BrokerInboundMessage response(ForwardingEnvelope request, AgentBusEventType type,
            String inlinePayload) {
        return new BrokerInboundMessage("tenant-a", "response-" + type, "runtime-b", "runtime-a",
                "runtime-caller-runtime-a", null, request.correlationId(), type, request.traceId(),
                request.idempotencyKey(), request.routeHandle().value(), "agent-runtime-response",
                request.deadlineMillisEpoch(), inlinePayload, null);
    }

    private static String projection(ForwardingEnvelope request, AgentBusEventType type, String taskId,
            Map<String, Object> data) {
        BusResponseProjection projection = new BusResponseProjection("event-" + type, type.name(),
                request.tenantId(), request.correlationId(), taskId, Instant.EPOCH, data, request.traceId(),
                request.targetServiceId(), request.sourceServiceId(), request.routeHandle().value(),
                request.idempotencyKey(), request.messageId().value(), kind(type), 0L);
        return new AgentBusProjectionJsonCodec().encode(projection);
    }

    private static String kind(AgentBusEventType type) {
        String name = type.name();
        for (String kind : List.of("INPUT_REQUIRED", "STREAM_READY", "ACCEPTED", "REJECTED", "FAILED",
                "RESPONSE", "TERMINAL")) {
            if (name.endsWith("_" + kind)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("Unsupported test projection event type " + type);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
