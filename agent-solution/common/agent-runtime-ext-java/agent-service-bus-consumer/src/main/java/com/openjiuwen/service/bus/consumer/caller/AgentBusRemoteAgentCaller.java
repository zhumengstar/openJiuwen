/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.caller;

import com.openjiuwen.bus.forwarding.spi.AgentBusEventType;
import com.openjiuwen.bus.forwarding.spi.AgentBusRequestSubmitter;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingReceipt;
import com.openjiuwen.bus.forwarding.spi.ForwardingRouteHandle;
import com.openjiuwen.bus.forwarding.spi.broker.BrokerInboundMessage;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.bus.consumer.projection.AgentBusProjectionJsonCodec;

import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.A2AException;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runtime-to-Runtime caller that uses Agent Bus for its control plane.
 *
 * @since 2026-08-04
 */
public final class AgentBusRemoteAgentCaller implements RemoteAgentCaller {
    private static final Logger LOG = LoggerFactory.getLogger(AgentBusRemoteAgentCaller.class);
    private static final String CAPABILITY = "a2a-call";
    private static final int MAX_STREAM_REFERENCE_REFRESHES = 1;
    private static final long[] TERMINAL_CHECKPOINTS_MILLIS = {50L, 100L, 200L, 400L};
    private static final String CALLBACK_URL_METADATA = "runtime.a2a.callbackUrl";

    /**
     * Time a call waits for the authoritative Bus terminal projection after the data-plane
     * subscription is definitively gone.
     */
    private static final long DEFAULT_STREAM_FAILURE_GRACE_MILLIS = 2_000L;

    private final RuntimeRdcClient registry;
    private final AgentBusRequestSubmitter requestSubmitter;
    private final RemoteCallOutcomeMapper outcomeMapper;
    private final BusRemoteCallEventConsumer eventConsumer;
    private final AgentBusRequestEncoder requestEncoder = new AgentBusRequestEncoder();
    private final AgentBusProjectionDecoder projectionDecoder = new AgentBusProjectionDecoder();
    private final Map<String, PendingRemoteCall> pending = new ConcurrentHashMap<>();
    private final Executor executor;
    private final StreamSubscriber streamSubscriber;
    private final String tenantId;
    private final String sourceServiceId;
    private final long responseTimeoutMillis;
    private final long streamFailureGraceMillis;

    /**
     * Creates an Agent Bus caller with the standard A2A subscription client.
     *
     * @param registry registry discovery client
     * @param requestSubmitter Agent Bus high-level request submitter
     * @param executor blocking discovery/submission executor
     * @param tenantId trusted tenant scope
     * @param sourceServiceId local Runtime service identifier
     * @param responseTimeoutMillis overall response timeout
     */
    public AgentBusRemoteAgentCaller(RuntimeRdcClient registry, AgentBusRequestSubmitter requestSubmitter,
            Executor executor,
            String tenantId, String sourceServiceId, long responseTimeoutMillis) {
        this(registry, requestSubmitter, executor, tenantId, sourceServiceId, responseTimeoutMillis,
                subscriber(new BusTaskSubscriptionClient(new A2ATaskSubscriptionClient())));
    }

    /**
     * Creates an Agent Bus caller that reuses the Runtime A2A Task subscription client.
     *
     * @param registry registry discovery client
     * @param requestSubmitter Agent Bus high-level request submitter
     * @param executor blocking discovery/submission executor
     * @param tenantId trusted tenant scope
     * @param sourceServiceId local Runtime service identifier
     * @param responseTimeoutMillis overall response timeout
     * @param subscriptionClient standard A2A Task subscription client
     */
    public AgentBusRemoteAgentCaller(RuntimeRdcClient registry, AgentBusRequestSubmitter requestSubmitter,
            Executor executor, String tenantId, String sourceServiceId, long responseTimeoutMillis,
            A2ATaskSubscriptionClient subscriptionClient) {
        this(registry, requestSubmitter, executor, tenantId, sourceServiceId, responseTimeoutMillis,
                subscriber(new BusTaskSubscriptionClient(subscriptionClient)));
    }

    AgentBusRemoteAgentCaller(RuntimeRdcClient registry, AgentBusRequestSubmitter requestSubmitter,
            Executor executor, String tenantId, String sourceServiceId, long responseTimeoutMillis,
            StreamSubscriber streamSubscriber) {
        this(registry, requestSubmitter, executor, tenantId, sourceServiceId, responseTimeoutMillis,
                DEFAULT_STREAM_FAILURE_GRACE_MILLIS, streamSubscriber);
    }

    AgentBusRemoteAgentCaller(RuntimeRdcClient registry, AgentBusRequestSubmitter requestSubmitter,
            Executor executor, String tenantId, String sourceServiceId, long responseTimeoutMillis,
            long streamFailureGraceMillis, StreamSubscriber streamSubscriber) {
        this.registry = Objects.requireNonNull(registry, "registry is required");
        this.requestSubmitter = Objects.requireNonNull(requestSubmitter, "requestSubmitter is required");
        this.executor = Objects.requireNonNull(executor, "executor is required");
        this.tenantId = require(tenantId, "tenantId");
        this.sourceServiceId = require(sourceServiceId, "sourceServiceId");
        this.responseTimeoutMillis = positive(responseTimeoutMillis, "responseTimeoutMillis");
        this.streamFailureGraceMillis = Math.max(0L, streamFailureGraceMillis);
        this.streamSubscriber = Objects.requireNonNull(streamSubscriber, "streamSubscriber is required");
        this.outcomeMapper = new RemoteCallOutcomeMapper();
        this.eventConsumer = new BusRemoteCallEventConsumer();
    }

    @Override
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call,
            RemoteAgentCaller.EventObserver eventObserver) {
        Objects.requireNonNull(call, "call is required");
        Objects.requireNonNull(eventObserver, "eventObserver is required");
        if (isCallbackRequested(call)) {
            return CompletableFuture.failedFuture(
                    new UnsupportedOperationException("Agent Bus caller does not support callback mode"));
        }
        CompletableFuture<RemoteCallOutcome> result = new CompletableFuture<>();
        result.orTimeout(responseTimeoutMillis, TimeUnit.MILLISECONDS);
        long deadline = System.currentTimeMillis() + responseTimeoutMillis;
        try {
            executor.execute(() -> startCall(call, eventObserver, result, deadline));
        } catch (RejectedExecutionException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    /**
     * Applies one response message polled by the caller lifecycle.
     *
     * @param message Agent Bus response
     * @return true when the response matched a pending call
     */
    public boolean accept(BrokerInboundMessage message) {
        PendingRemoteCall call = pending.get(message.correlationId());
        if (call == null) {
            return false;
        }
        try {
            validateResponseEnvelope(message, call);
            AgentBusProjectionJsonCodec.DecodedProjection projection = projectionDecoder.decode(
                    message.inlinePayload(), message.eventType().name());
            synchronized (call) {
                validateResponseId(projection, call);
                if (call.result.isDone() || call.finishing || call.ignoreResponse(message.eventType(), projection)) {
                    return true;
                }
            }
            if (projection.responseError() != null) {
                if (call.isSubscriptionResponse(projection)
                        && projection.responseError().path("code").asInt() == -32004) {
                    recoverTask(call);
                } else {
                    failResponse(call, message.eventType(), projection);
                }
                return true;
            }
            apply(message.eventType(), call, projection);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            call.result.completeExceptionally(failure);
        }
        return true;
    }

    /**
     * Completes a matching call exceptionally after a deterministic protocol error.
     *
     * <p>A missing {@code correlationId} is one of the protocol errors that lead here, so it must be
     * tolerated: {@code pending} is a {@code ConcurrentHashMap} and would throw on a null lookup,
     * and that throw would escape the caller's own catch block and kill its polling thread.
     *
     * @param correlationId response correlation identifier, may be null for malformed responses
     * @param failure protocol failure
     */
    public void failProtocol(String correlationId, RuntimeException failure) {
        if (correlationId == null) {
            return;
        }
        PendingRemoteCall call = pending.get(correlationId);
        if (call != null) {
            call.result.completeExceptionally(failure);
        }
    }

    int pendingCount() {
        return pending.size();
    }

    private void startCall(RemoteCall call, RemoteAgentCaller.EventObserver eventObserver,
            CompletableFuture<RemoteCallOutcome> result, long deadline) {
        try {
            RuntimeRdcClient.RouteCandidate route = firstRoute(call.agentName());
            RuntimeRdcClient.ResolvedRoute resolved = call.isCallerStreaming()
                    ? registry.resolve(tenantId, route.routeHandle()) : null;
            if (result.isDone()) {
                return;
            }
            String correlationId = UUID.randomUUID().toString();
            String idempotencyKey = UUID.randomUUID().toString();
            ForwardingEnvelope envelope = creationEnvelope(call, route, correlationId, idempotencyKey, deadline);
            PendingRemoteCall pendingCall = new PendingRemoteCall(result, eventObserver, call.isCallerStreaming(),
                    route, resolved == null ? null : resolved.endpointUrl(),
                    correlationId, idempotencyKey, envelope.messageId().value(), deadline);
            pending.put(correlationId, pendingCall);
            result.whenComplete((outcome, failure) -> {
                pending.remove(correlationId, pendingCall);
                pendingCall.closeStream();
            });
            if (result.isDone()) {
                pending.remove(correlationId, pendingCall);
                return;
            }
            submit(envelope, result);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException failure) {
            result.completeExceptionally(failure);
        }
    }

    private RuntimeRdcClient.RouteCandidate firstRoute(String agentName) {
        List<RuntimeRdcClient.RouteCandidate> candidates = registry.findCandidates(tenantId,
                require(agentName, "agentName"));
        if (candidates.isEmpty()) {
            throw new IllegalStateException("No Runtime route registered for agentId=" + agentName);
        }
        return candidates.get(0);
    }

    private ForwardingEnvelope creationEnvelope(RemoteCall call, RuntimeRdcClient.RouteCandidate route,
            String correlationId, String idempotencyKey, long deadline) {
        String requestId = "bus-" + UUID.randomUUID();
        String payload = requestEncoder.encode(call, requestId, tenantId);
        EnvelopeIdentity identity = new EnvelopeIdentity(correlationId, idempotencyKey,
                traceId(call.metadata(), correlationId), requestId, deadline);
        return envelope(AgentBusEventType.A2A_CALL_REQUESTED, route, identity, payload);
    }

    private ForwardingEnvelope subscriptionEnvelope(PendingRemoteCall call) {
        String requestId = "bus-stream-" + UUID.randomUUID();
        String payload = requestEncoder.encodeSubscription(call.taskId, requestId, tenantId);
        call.subscriptionRequestId = requestId;
        EnvelopeIdentity identity = new EnvelopeIdentity(call.correlationId, call.idempotencyKey,
                call.correlationId, requestId, call.deadline);
        return envelope(AgentBusEventType.A2A_STREAM_SUBSCRIBE_REQUESTED, call.route, identity, payload);
    }

    private ForwardingEnvelope envelope(AgentBusEventType eventType, RuntimeRdcClient.RouteCandidate route,
            EnvelopeIdentity identity, String payload) {
        return new ForwardingEnvelope(new ForwardingMessageId(identity.requestId), eventType, tenantId,
                identity.traceId, identity.correlationId, identity.idempotencyKey,
                new ForwardingRouteHandle(route.routeHandle(), tenantId), CAPABILITY, sourceServiceId,
                route.serviceId(), identity.deadline, ForwardingEnvelope.PayloadPolicy.DATA_BEARING,
                null, payload, sourceServiceId);
    }

    private void submit(ForwardingEnvelope envelope, CompletableFuture<RemoteCallOutcome> result) {
        ForwardingReceipt receipt = requestSubmitter.submit(envelope);
        if (!receipt.accepted()) {
            result.completeExceptionally(new IllegalStateException(
                    "Agent Bus rejected remote call submission: " + receipt.failureCode()));
        }
    }

    private void apply(AgentBusEventType eventType, PendingRemoteCall call,
            AgentBusProjectionJsonCodec.DecodedProjection projection) {
        if (eventType == null) {
            throw new IllegalArgumentException("Response projection eventType is required");
        }
        call.captureTaskId(projection.taskId());
        switch (eventType) {
            case A2A_CALL_ACCEPTED -> {
                return;
            }
            case A2A_STREAM_READY -> openStream(call, requiredProjection(projection.streamRef(), "streamRef"));
            case A2A_CALL_REJECTED -> completeState(call, projection, TaskState.TASK_STATE_REJECTED);
            case A2A_CALL_FAILED -> completeState(call, projection, TaskState.TASK_STATE_FAILED);
            case A2A_CALL_TERMINAL -> terminalArrived(call, projection);
            case A2A_CALL_RESPONSE, A2A_CALL_INPUT_REQUIRED ->
                    completeA2a(call, projection, eventType);
            default -> throw new IllegalArgumentException("Unexpected Agent Bus response type: " + eventType);
        }
    }

    private void openStream(PendingRemoteCall call, String streamReference) {
        int generation;
        Optional<StreamHandle> previous;
        synchronized (call) {
            generation = call.beginStream(streamReference);
            if (generation < 0) {
                return;
            }
            previous = call.detachSubscription();
        }
        previous.ifPresent(StreamHandle::close);
        try {
            BusTaskSubscriptionClient.SubscriptionRequest request =
                    new BusTaskSubscriptionClient.SubscriptionRequest(call.endpointUrl, call.taskId,
                            streamReference);
            StreamHandle subscription = streamSubscriber.subscribe(request,
                    event -> acceptStreamEvent(call, generation, event),
                    () -> streamFailed(call, generation,
                            new IllegalStateException("SubscribeToTask stream closed before a terminal event")),
                    failure -> streamFailed(call, generation, failure));
            call.installStream(generation, subscription);
        } catch (A2AException | IllegalArgumentException | IllegalStateException failure) {
            streamFailed(call, generation, failure);
        }
    }

    private void acceptStreamEvent(PendingRemoteCall call, int generation, ClientEvent event) {
        CompletableFuture<RemoteCallOutcome> delivery = new CompletableFuture<>();
        synchronized (call) {
            if (generation != call.streamGeneration || call.unavailable() || call.queryRequestId != null) {
                return;
            }
            Task task = event instanceof TaskEvent snapshot ? snapshot.getTask()
                    : event instanceof TaskUpdateEvent update ? update.getTask() : null;
            try {
                call.captureTask(task);
                eventConsumer.accept(event, delivery, call.eventObserver, call);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                delivery.completeExceptionally(failure);
            }
            call.finishing = delivery.isDone();
        }
        transferCompletion(delivery, call.result);
    }

    private void streamFailed(PendingRemoteCall call, int generation, Throwable failure) {
        boolean recover;
        RefreshDecision decision;
        int recoveryGeneration;
        Optional<StreamHandle> previous;
        synchronized (call) {
            if (generation != call.streamGeneration || call.unavailable() || call.queryRequestId != null) {
                return;
            }
            call.streamFailed = true;
            recover = call.terminalState != null || isRemoteTaskAlreadyTerminal(failure);
            decision = recover ? RefreshDecision.STALE : call.beginStreamReferenceRefresh(generation);
            recoveryGeneration = call.streamGeneration;
            previous = call.detachSubscription();
        }
        previous.ifPresent(StreamHandle::close);
        if (recover) {
            recoverTask(call);
            return;
        }
        switch (decision) {
            case STALE -> LOG.debug("Ignoring stale stream failure for {}", call.correlationId);
            case EXHAUSTED -> failAfterGrace(call, recoveryGeneration, failure);
            case REFRESH -> {
                try {
                    executor.execute(() -> refreshStreamReference(call, recoveryGeneration));
                } catch (RejectedExecutionException rejected) {
                    failStreamRecovery(call, recoveryGeneration, rejected);
                }
            }
            default -> throw new IllegalStateException("Unexpected stream refresh decision");
        }
    }

    private void terminalArrived(PendingRemoteCall call,
            AgentBusProjectionJsonCodec.DecodedProjection projection) {
        boolean recover;
        synchronized (call) {
            if (call.unavailable()) {
                return;
            }
            Task task = projection.task();
            if (task == null || task.status() == null || !terminal(task.status().state())
                    || state(projection.status()).orElseThrow() != task.status().state()) {
                throw new IllegalArgumentException("TERMINAL must contain consistent terminal Task facts");
            }
            call.captureTask(task);
            if (call.terminalState != null) {
                if (call.terminalState != task.status().state()) {
                    throw new IllegalArgumentException("Conflicting terminal Task states");
                }
                return;
            }
            call.terminalState = task.status().state();
            call.terminalStartedNanos = System.nanoTime();
            call.cancelTimer();
            if (call.queryRequestId != null) {
                return;
            }
            recover = !call.streaming || call.streamFailed;
        }
        if (recover) {
            recoverTask(call);
        } else {
            scheduleTerminalCheck(call, 0);
        }
    }

    private void scheduleTerminalCheck(PendingRemoteCall call, int checkpoint) {
        synchronized (call) {
            if (call.unavailable() || call.queryRequestId != null) {
                return;
            }
            long target = call.terminalStartedNanos
                    + TimeUnit.MILLISECONDS.toNanos(TERMINAL_CHECKPOINTS_MILLIS[checkpoint]);
            long delay = Math.max(0L, target - System.nanoTime());
            call.timer = CompletableFuture.runAsync(() -> {
                if (checkpoint == TERMINAL_CHECKPOINTS_MILLIS.length - 1) {
                    recoverTask(call);
                } else {
                    scheduleTerminalCheck(call, checkpoint + 1);
                }
            }, CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS, executor));
        }
    }

    private void recoverTask(PendingRemoteCall call) {
        ForwardingEnvelope query;
        synchronized (call) {
            if (call.unavailable() || call.queryRequestId != null) {
                return;
            }
            call.queryRequestId = "bus-query-" + UUID.randomUUID();
            call.streamGeneration++;
            call.cancelTimer();
            String payload = requestEncoder.encodeQuery(call.taskId, call.queryRequestId, tenantId);
            EnvelopeIdentity identity = new EnvelopeIdentity(call.correlationId, call.idempotencyKey,
                    call.correlationId, call.queryRequestId, call.deadline);
            query = envelope(AgentBusEventType.A2A_CALL_QUERY_REQUESTED, call.route, identity, payload);
        }
        call.closeSubscription();
        try {
            executor.execute(() -> {
                if (call.result.isDone()) {
                    return;
                }
                if (System.currentTimeMillis() >= call.deadline) {
                    call.result.completeExceptionally(new IllegalStateException("Remote call deadline exceeded"));
                    return;
                }
                try {
                    submit(query, call.result);
                } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException failure) {
                    call.result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException failure) {
            call.result.completeExceptionally(failure);
        }
    }

    private static boolean terminal(TaskState state) {
        return state == TaskState.TASK_STATE_COMPLETED || state == TaskState.TASK_STATE_FAILED
                || state == TaskState.TASK_STATE_CANCELED || state == TaskState.TASK_STATE_REJECTED;
    }

    private static void transferCompletion(CompletableFuture<RemoteCallOutcome> delivery,
            CompletableFuture<RemoteCallOutcome> result) {
        if (delivery.isDone()) {
            delivery.whenComplete((outcome, failure) -> {
                if (failure == null) {
                    result.complete(outcome);
                } else {
                    result.completeExceptionally(failure);
                }
            });
        }
    }

    /**
     * Fails the call, but only after giving the Bus control plane a last chance to land its terminal
     * projection.
     *
     * <p>The data plane is gone at this point, yet the Bus response for the same call may still be a
     * few milliseconds behind; failing synchronously would turn an already-completed remote Task into
     * a caller-side error.
     *
     * @param call pending call whose subscription is definitively gone
     * @param generation stream recovery generation
     * @param failure the subscription failure to report if nothing arrives in time
     */
    private void failAfterGrace(PendingRemoteCall call, int generation, Throwable failure) {
        Throwable cause = failure == null
                ? new IllegalStateException("SubscribeToTask failed") : failure;
        long grace = Math.min(streamFailureGraceMillis,
                Math.max(0L, call.deadline - System.currentTimeMillis()));
        if (grace <= 0L) {
            failStreamRecovery(call, generation, cause);
            return;
        }
        LOG.warn("SubscribeToTask exhausted stream reference refreshes for correlationId={} taskId={}; "
                + "waiting {}ms for a Bus terminal projection before failing",
                call.correlationId, call.taskId, grace);
        try {
            synchronized (call) {
                if (!call.ownsStreamRecovery(generation)) {
                    return;
                }
                call.timer = CompletableFuture.runAsync(() -> failStreamRecovery(call, generation, cause),
                        CompletableFuture.delayedExecutor(grace, TimeUnit.MILLISECONDS, executor));
            }
        } catch (RejectedExecutionException rejected) {
            failStreamRecovery(call, generation, cause);
        }
    }

    /**
     * Detects the A2A error the callee raises when the Task being subscribed to is already terminal.
     *
     * <p>Per the A2A specification {@code SubscribeToTask} on a terminal Task must answer
     * {@code UnsupportedOperationError} ({@code -32004}); the SDK rebuilds that JSON-RPC error into an
     * {@link A2AError} before handing it to the stream error handler.
     *
     * @param failure subscription failure reported by the stream subscriber
     * @return true when the failure means "the remote Task already finished"
     */
    private static boolean isRemoteTaskAlreadyTerminal(Throwable failure) {
        for (Throwable cursor = failure; cursor != null && cursor != cursor.getCause();
                cursor = cursor.getCause()) {
            if (cursor instanceof A2AError error && error.getCode() != null
                    && error.getCode() == A2AErrorCodes.UNSUPPORTED_OPERATION.code()) {
                return true;
            }
        }
        return false;
    }

    private void refreshStreamReference(PendingRemoteCall call, int generation) {
        try {
            ForwardingEnvelope refresh;
            synchronized (call) {
                if (!call.ownsStreamRecovery(generation)) {
                    return;
                }
                if (System.currentTimeMillis() >= call.deadline) {
                    throw new IllegalStateException("Remote call deadline exceeded");
                }
                refresh = subscriptionEnvelope(call);
            }
            ForwardingReceipt receipt = requestSubmitter.submit(refresh);
            if (!receipt.accepted()) {
                failStreamRecovery(call, generation, new IllegalStateException(
                        "Agent Bus rejected remote call submission: " + receipt.failureCode()));
            }
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException failure) {
            failStreamRecovery(call, generation, failure);
        }
    }

    private void failStreamRecovery(PendingRemoteCall call, int generation, Throwable failure) {
        synchronized (call) {
            if (!call.ownsStreamRecovery(generation)) {
                return;
            }
            call.finishing = true;
        }
        call.result.completeExceptionally(failure);
    }

    private void completeA2a(PendingRemoteCall call, AgentBusProjectionJsonCodec.DecodedProjection projection,
            AgentBusEventType eventType) {
        CompletableFuture<RemoteCallOutcome> delivery = new CompletableFuture<>();
        synchronized (call) {
            if (call.unavailable() || call.ignoreResponse(eventType, projection)) {
                return;
            }
            if (call.queryRequestId != null) {
                Task task = projection.task();
                if (task == null || task.status() == null || !terminal(task.status().state())
                        || (call.terminalState != null && call.terminalState != task.status().state())) {
                    throw new IllegalArgumentException("GetTask did not return the expected terminal Task");
                }
            }
            if (projection.task() != null) {
                call.captureTask(projection.task());
                eventConsumer.accept(new TaskEvent(projection.task()), delivery, call.eventObserver, call);
            } else if (projection.message() != null) {
                call.captureTaskId(projection.message().taskId());
                outcomeMapper.mapMessage(projection.message()).ifPresent(delivery::complete);
            } else {
                TaskState fallback = eventType == AgentBusEventType.A2A_CALL_INPUT_REQUIRED
                        ? TaskState.TASK_STATE_INPUT_REQUIRED : state(projection.status()).orElse(null);
                if (fallback == null) {
                    throw new IllegalArgumentException("A2A response result is neither a Task nor a Message");
                }
                outcomeMapper.mapTask(call.taskId, fallback, projection.reason(), null, false)
                        .ifPresent(delivery::complete);
            }
            call.finishing = delivery.isDone();
        }
        transferCompletion(delivery, call.result);
    }

    private void failResponse(PendingRemoteCall call, AgentBusEventType type,
            AgentBusProjectionJsonCodec.DecodedProjection projection) {
        synchronized (call) {
            if (call.unavailable() || call.ignoreResponse(type, projection)) {
                return;
            }
            call.finishing = true;
        }
        call.result.completeExceptionally(remoteProtocolFailure(projection.responseError()));
    }

    private void completeState(PendingRemoteCall call, AgentBusProjectionJsonCodec.DecodedProjection projection,
            TaskState state) {
        CompletableFuture<RemoteCallOutcome> delivery = new CompletableFuture<>();
        synchronized (call) {
            AgentBusEventType type = state == TaskState.TASK_STATE_REJECTED
                    ? AgentBusEventType.A2A_CALL_REJECTED : AgentBusEventType.A2A_CALL_FAILED;
            if (call.unavailable() || call.ignoreResponse(type, projection)) {
                return;
            }
            String reason = firstNonBlank(projection.reason(), projection.errorCode());
            if (call.queryRequestId != null) {
                delivery.completeExceptionally(new IllegalStateException("GetTask recovery failed: " + reason));
            } else {
                outcomeMapper.mapTask(projection.taskId(), state, reason, null, false).ifPresent(delivery::complete);
            }
            call.finishing = delivery.isDone();
        }
        transferCompletion(delivery, call.result);
    }

    private static boolean isCallbackRequested(RemoteCall call) {
        Object rawUrl = call.metadata().get(CALLBACK_URL_METADATA);
        return rawUrl instanceof String url && !url.isBlank();
    }

    private static String requiredProjection(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required in A2A stream projection");
        }
        return value;
    }

    /**
     * Validates that an inbound response envelope really belongs to {@code call}.
     *
     * <p>The responder identity is checked against {@code routeHandle}, NOT
     * {@code sourceServiceId}: the relay overwrites {@code sourceServiceId} with its own
     * serviceId on every hop (see {@code EventBusRelayWorker#buildHop2Envelope} and the
     * {@code BrokerInboundMessage#originalCaller} javadoc), so on the Bus it always reads
     * {@code eventbus-*} and can never equal the callee's serviceId. {@code routeHandle} is
     * passed through unchanged and encodes the resolved target ({@code tenantId} /
     * {@code agentId} / {@code serviceId} / {@code instanceId}), which is exactly the
     * responder identity we want to pin. It is nullable for control-only / legacy messages,
     * in which case the check is skipped — the tenant / target / correlation triple below
     * still bounds the match.
     *
     * @param message inbound response envelope
     * @param call the pending call the response was matched to by correlationId
     */
    private void validateResponseEnvelope(BrokerInboundMessage message, PendingRemoteCall call) {
        if (!tenantId.equals(message.tenantId())) {
            throw new IllegalArgumentException("Response tenant does not match pending call");
        }
        if (message.routeHandle() != null && !call.route.routeHandle().equals(message.routeHandle())) {
            throw new IllegalArgumentException("Response route does not match pending call");
        }
        if (!sourceServiceId.equals(message.targetServiceId())) {
            throw new IllegalArgumentException("Response target does not match local Runtime");
        }
        if (!call.correlationId.equals(message.correlationId())) {
            throw new IllegalArgumentException("Response correlation does not match pending call");
        }
    }

    private static void validateResponseId(AgentBusProjectionJsonCodec.DecodedProjection projection,
            PendingRemoteCall call) {
        if (projection.responseId() == null) {
            return;
        }
        if (!projection.responseId().isTextual()
                || !call.matchesResponseId(projection.responseId().textValue())) {
            throw new IllegalArgumentException("JSON-RPC response id does not match pending request");
        }
    }

    private static IllegalStateException remoteProtocolFailure(com.fasterxml.jackson.databind.JsonNode error) {
        String code = error.has("code") ? error.get("code").asText() : "unknown";
        String message = error.has("message") ? error.get("message").asText() : "Remote A2A protocol error";
        return new IllegalStateException("Remote A2A protocol error code=" + code + " message=" + message);
    }

    private static Optional<TaskState> state(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        if (!normalized.startsWith("TASK_STATE_")) {
            normalized = "TASK_STATE_" + normalized;
        }
        try {
            return Optional.of(TaskState.valueOf(normalized));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Unsupported A2A task status: " + value, failure);
        }
    }

    private static String traceId(Map<String, Object> metadata, String fallback) {
        Object value = metadata.get("traceId");
        return value instanceof String text && !text.isBlank() ? text : fallback;
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private static long positive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be greater than zero");
        }
        return value;
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static StreamSubscriber subscriber(BusTaskSubscriptionClient subscriptionClient) {
        BusTaskSubscriptionClient client = Objects.requireNonNull(subscriptionClient,
                "subscriptionClient is required");
        return (request, eventConsumer, completionHandler, errorHandler) -> {
            A2ATaskSubscriptionClient.TaskSubscription subscription = client.subscribe(request, eventConsumer,
                    completionHandler, errorHandler);
            return subscription::close;
        };
    }

    private record EnvelopeIdentity(String correlationId, String idempotencyKey, String traceId,
            String requestId, long deadline) {
    }

    /** Outcome of a stream reference refresh attempt. */
    private enum RefreshDecision {
        /** The reporting callback no longer owns the current stream generation. */
        STALE,
        /** A new stream reference must be requested from the callee. */
        REFRESH,
        /** No refresh budget is left for this call. */
        EXHAUSTED
    }

    @FunctionalInterface
    interface StreamSubscriber {
        /**
         * Opens the standard A2A Task event stream.
         *
         * @param request subscription coordinates
         * @param eventConsumer decoded event consumer
         * @param completionHandler completion callback
         * @param errorHandler error callback
         * @return local stream handle
         */
        StreamHandle subscribe(
                BusTaskSubscriptionClient.SubscriptionRequest request,
                Consumer<ClientEvent> eventConsumer, Runnable completionHandler, Consumer<Throwable> errorHandler);
    }

    @FunctionalInterface
    interface StreamHandle {
        /**
         * Closes the local stream subscription.
         */
        void close();
    }

    private static final class PendingRemoteCall implements BusRemoteCallEventConsumer.ArtifactDelivery {
        private final CompletableFuture<RemoteCallOutcome> result;
        private final RemoteAgentCaller.EventObserver eventObserver;
        private final boolean streaming;
        private final RuntimeRdcClient.RouteCandidate route;
        private final String endpointUrl;
        private final String correlationId;
        private final String idempotencyKey;
        private final String creationRequestId;
        private String subscriptionRequestId;
        private String queryRequestId;
        private String contextId;
        private TaskState terminalState;
        private long terminalStartedNanos;
        private CompletableFuture<Void> timer;
        private boolean streamFailed;
        private boolean finishing;
        private final long deadline;
        private String taskId;
        private String streamReference;
        private int streamGeneration;
        private int streamReferenceRefreshes;
        private StreamHandle subscription;
        private boolean artifactDelivered;

        private PendingRemoteCall(CompletableFuture<RemoteCallOutcome> result,
                RemoteAgentCaller.EventObserver eventObserver, boolean streaming,
                RuntimeRdcClient.RouteCandidate route, String endpointUrl, String correlationId,
                String idempotencyKey, String requestId, long deadline) {
            this.result = result;
            this.eventObserver = eventObserver;
            this.streaming = streaming;
            this.route = route;
            this.endpointUrl = endpointUrl;
            this.correlationId = correlationId;
            this.idempotencyKey = idempotencyKey;
            this.creationRequestId = requestId;
            this.deadline = deadline;
        }

        /** {@inheritDoc} */
        @Override
        public synchronized boolean hasDelivered() {
            return artifactDelivered;
        }

        /** {@inheritDoc} */
        @Override
        public synchronized void markDelivered() {
            artifactDelivered = true;
        }

        private synchronized void captureTaskId(String value) {
            if (value == null || value.isBlank()) {
                return;
            }
            if (taskId != null && !taskId.equals(value)) {
                throw new IllegalArgumentException("Response Task id does not match pending Task");
            }
            taskId = value;
        }

        private void captureTask(Task task) {
            if (task == null) {
                return;
            }
            captureTaskId(task.id());
            if (contextId != null && !contextId.equals(task.contextId())) {
                throw new IllegalArgumentException("Response contextId does not match pending Task");
            }
            contextId = task.contextId();
            if (terminalState != null && task.status() != null && terminal(task.status().state())
                    && terminalState != task.status().state()) {
                throw new IllegalArgumentException("Response state does not match terminal Task");
            }
        }

        private boolean unavailable() {
            return result.isDone() || finishing;
        }

        private boolean ownsStreamRecovery(int generation) {
            return generation == streamGeneration && !unavailable() && terminalState == null && queryRequestId == null;
        }

        private boolean matchesResponseId(String value) {
            return value.equals(creationRequestId) || value.equals(subscriptionRequestId)
                    || value.equals(queryRequestId);
        }

        private synchronized boolean isSubscriptionResponse(AgentBusProjectionJsonCodec.DecodedProjection value) {
            return value.responseId() != null && value.responseId().asText().equals(subscriptionRequestId);
        }

        private boolean ignoreResponse(AgentBusEventType type,
                AgentBusProjectionJsonCodec.DecodedProjection value) {
            if (type == AgentBusEventType.A2A_CALL_TERMINAL) {
                return false;
            }
            if (queryRequestId != null) {
                return value.responseId() == null || !queryRequestId.equals(value.responseId().asText());
            }
            return terminalState != null && (type == AgentBusEventType.A2A_STREAM_READY
                    || isSubscriptionResponse(value));
        }

        private int beginStream(String value) {
            if (!streaming || unavailable() || queryRequestId != null || taskId == null || endpointUrl == null) {
                return -1;
            }
            if (value.equals(streamReference) && subscription != null) {
                return -1;
            }
            streamReference = value;
            streamFailed = false;
            return ++streamGeneration;
        }

        private void installStream(int generation, StreamHandle value) {
            synchronized (this) {
                if (generation == streamGeneration && !unavailable() && queryRequestId == null) {
                    subscription = value;
                    return;
                }
            }
            value.close();
        }

        private RefreshDecision beginStreamReferenceRefresh(int generation) {
            if (generation != streamGeneration || unavailable()) {
                return RefreshDecision.STALE;
            }
            streamGeneration++;
            streamReference = null;
            if (streamReferenceRefreshes >= MAX_STREAM_REFERENCE_REFRESHES) {
                return RefreshDecision.EXHAUSTED;
            }
            streamReferenceRefreshes++;
            return RefreshDecision.REFRESH;
        }

        private void cancelTimer() {
            if (timer != null) {
                timer.cancel(false);
                timer = null;
            }
        }

        private void closeStream() {
            synchronized (this) {
                streamGeneration++;
                cancelTimer();
            }
            closeSubscription();
        }

        private synchronized Optional<StreamHandle> detachSubscription() {
            Optional<StreamHandle> previous = Optional.ofNullable(subscription);
            subscription = null;
            return previous;
        }

        private void closeSubscription() {
            detachSubscription().ifPresent(StreamHandle::close);
        }
    }
}
