/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.bus.consumer.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.service.bus.consumer.model.AgentBusEventEnvelope;
import com.openjiuwen.service.bus.consumer.model.BusDispatchResult;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.InvalidRequestError;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Bridges bus control events to the same public A2A RequestHandler used by HTTP.
 *
 * @since 2026-07-22
 */
public class RequestHandlerBusA2aBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger(RequestHandlerBusA2aBridge.class);
    private static final long FIRST_STREAM_EVENT_TIMEOUT_SECONDS = 30L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Neutral rejection message, mirroring the package-private
     * {@code A2AAgentExecutor.ADMISSION_REJECTED_MESSAGE} constant of the
     * runtime app module; the rejection cause travels in the A2A error
     * details businessCode.
     */
    private static final String ADMISSION_REJECTED_MESSAGE = "Agent Runtime is temporarily unavailable";

    private final Supplier<RequestHandler> requestHandler;
    private final Supplier<TaskStore> taskStore;
    private final Supplier<TaskAdmissionService> admissionService;
    private final BusA2AJsonRpcSupport jsonRpcSupport;

    /**
     * Creates a new instance.
     *
     * @param requestHandler
     *            the requestHandler value
     */
    public RequestHandlerBusA2aBridge(RequestHandler requestHandler) {
        this(() -> Objects.requireNonNull(requestHandler, "requestHandler is required"));
    }

    /**
     * Creates a bridge whose handler is resolved lazily after Runtime auto-configuration.
     *
     * @param requestHandler lazy RequestHandler resolver
     */
    public RequestHandlerBusA2aBridge(Supplier<RequestHandler> requestHandler) {
        this(requestHandler, () -> null);
    }

    /**
     * Creates a bridge with a TaskStore resolver for bus continuation identity recovery.
     *
     * @param requestHandler lazy RequestHandler resolver
     * @param taskStore lazy TaskStore resolver (may yield null; taskId fallback then applies)
     */
    public RequestHandlerBusA2aBridge(Supplier<RequestHandler> requestHandler, Supplier<TaskStore> taskStore) {
        this(requestHandler, taskStore, () -> null);
    }

    /**
     * Creates a bridge with a TaskStore resolver and the front admission
     * service. Admission runs the unified two-level classification and
     * acquires a permit before the request enters the SDK pipeline, handing
     * it over through the call-context marker; a null-yielding service
     * resolver (bean missing — new ext paired with an old runtime) keeps the
     * executor-authoritative behavior.
     *
     * @param requestHandler lazy RequestHandler resolver
     * @param taskStore lazy TaskStore resolver (may yield null; taskId fallback then applies)
     * @param admissionService lazy TaskAdmissionService resolver (may yield null)
     * @since 0.1.4
     */
    public RequestHandlerBusA2aBridge(Supplier<RequestHandler> requestHandler, Supplier<TaskStore> taskStore,
            Supplier<TaskAdmissionService> admissionService) {
        this.requestHandler = Objects.requireNonNull(requestHandler, "requestHandler resolver is required");
        this.taskStore = Objects.requireNonNull(taskStore, "taskStore resolver is required");
        this.admissionService = Objects.requireNonNull(admissionService, "admissionService resolver is required");
        this.jsonRpcSupport = new BusA2AJsonRpcSupport();
    }

    /**
     * Creates an unbound bridge for SDK-internal test doubles.
     */
    protected RequestHandlerBusA2aBridge() {
        this(() -> null);
    }

    /**
     * Dispatches a bus event through the shared A2A request handler.
     *
     * @param envelope
     *            validated event envelope
     * @param payload
     *            decoded request payload
     *
     * @return normalized A2A dispatch result
     */
    public BusDispatchResult handle(AgentBusEventEnvelope envelope, byte[] payload) {
        RequestHandler handler = requireRequestHandler();
        ServerCallContext context = context(envelope);
        BusA2AJsonRpcSupport.ParsedA2ARequest decoded = decode(payload, envelope.tenantId());
        try {
            return switch (envelope.eventType()) {
                case "CLIENT_INVOCATION_REQUESTED", "A2A_CALL_REQUESTED" -> send(envelope, payload, decoded,
                        context, handler);
                case "CLIENT_INVOCATION_QUERY_REQUESTED", "A2A_CALL_QUERY_REQUESTED" -> {
                    requireMethod(decoded, "GetTask");
                    TaskQueryParams params = params(decoded, TaskQueryParams.class);
                    yield BusDispatchResult.task(handler.onGetTask(params, context));
                }
                case "CLIENT_STREAM_SUBSCRIBE_REQUESTED", "A2A_STREAM_SUBSCRIBE_REQUESTED" -> {
                    requireMethod(decoded, "SubscribeToTask");
                    TaskIdParams params = params(decoded, TaskIdParams.class);
                    ensureSubscribable(params, context, handler);
                    yield BusDispatchResult.stream(params.id());
                }
                default -> throw new InvalidRequestError("Unsupported A2A bus event: " + envelope.eventType());
            };
        } catch (A2AError failure) {
            throw requestFailure(decoded.originalId(), failure, failure);
        }
    }

    /**
     * Returns the existing Task id carried by a continuation request.
     *
     * @param envelope
     *            event envelope
     * @param payload
     *            request payload
     *
     * @return existing Task id, if present
     */
    public Optional<String> requestedTaskId(AgentBusEventEnvelope envelope, byte[] payload) {
        if (requestHandler.get() == null) {
            return Optional.empty();
        }
        if (!envelope.eventType().endsWith("INVOCATION_REQUESTED")
                && !"A2A_CALL_REQUESTED".equals(envelope.eventType())) {
            return Optional.empty();
        }
        BusA2AJsonRpcSupport.ParsedA2ARequest decoded = decode(payload, envelope.tenantId());
        try {
            MessageSendParams params = params(decoded, MessageSendParams.class);
            return Optional.ofNullable(params.message().taskId()).filter(value -> !value.isBlank());
        } catch (A2AError failure) {
            throw requestFailure(decoded.originalId(), failure, failure);
        }
    }

    /**
     * Returns the JSON-RPC request identity carried by an A2A bus payload.
     *
     * @param payload decoded request payload
     * @return exact non-null request identity
     */
    public Object requestId(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("PAYLOAD_EMPTY");
        }
        try {
            return jsonRpcSupport.parseRequestId(new String(payload, StandardCharsets.UTF_8));
        } catch (BusA2AJsonRpcSupport.RequestException failure) {
            throw requestFailure(failure.getRequestId(), failure.getError(), failure);
        }
    }

    /**
     * Serializes a bridge result through the same response serializer used by the HTTP controller.
     *
     * @param payload original A2A JSON-RPC request
     * @param result handler dispatch result
     * @return complete standard A2A JSON-RPC response
     */
    public String response(byte[] payload, BusDispatchResult result) {
        BusA2AJsonRpcSupport.ParsedA2ARequest decoded = decode(payload, null);
        try {
            if (isMethod(decoded, "GetTask")) {
                return A2aJsonRpcResponseSerializer.queryResult(decoded.originalId(), result.task());
            }
            return A2aJsonRpcResponseSerializer.sendMessage(decoded.originalId(), result.response());
        } catch (org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException failure) {
            throw new IllegalStateException("Failed to serialize A2A bridge response", failure);
        }
    }

    /**
     * Serializes an A2A error response with the request id retained by the original payload parse, so
     * the gateway can pass the runtime's -32004 (or other) error through with the same semantics as the
     * DIRECT (HTTP) path.
     *
     * @param code numeric A2A error code (e.g. A2AErrorCodes.UNSUPPORTED_OPERATION.code() = -32004)
     * @param message human-readable message
     * @param requestId validated JSON-RPC request id, or {@code null} when parsing could not recover it
     * @return complete standard A2A JSON-RPC error response
     */
    public String errorResponseJson(int code, String message, Object requestId) {
        return errorResponseJson(code, message, requestId, null);
    }

    /**
     * Serializes an A2A error response carrying structured details. A
     * businessCode-carrying details map is relocated to the JSON-RPC standard
     * {@code error.data} slot by the shared serializer, matching the runtime's
     * HTTP wire shape.
     *
     * @param code numeric A2A error code (e.g. A2AErrorCodes.INTERNAL.code() = -32603)
     * @param message human-readable message
     * @param requestId validated JSON-RPC request id, or {@code null} when parsing could not recover it
     * @param details structured error details (e.g. {@code businessCode}); may be null
     * @return complete standard A2A JSON-RPC error response
     * @since 0.1.4
     */
    public String errorResponseJson(int code, String message, Object requestId, Map<String, Object> details) {
        if (requestId != null && !(requestId instanceof String) && !(requestId instanceof Number)) {
            throw new IllegalArgumentException("requestId must be null, a string, or a number");
        }
        A2AError error = new A2AError(code, message, details);
        try {
            return A2aJsonRpcResponseSerializer.errorResponse(requestId, error);
        } catch (org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException failure) {
            throw new IllegalStateException("Failed to serialize A2A error response", failure);
        }
    }

    /**
     * Returns whether the upstream request handler accepts a caller-reserved Task id.
     *
     * @return {@code true} when reserved Task ids are supported
     */
    public boolean supportsReservedTaskId() {
        return false;
    }

    /**
     * Dispatches with a caller-reserved Task id when the upstream runtime supports it.
     *
     * @param envelope
     *            event envelope
     * @param payload
     *            request payload
     * @param reservedTaskId
     *            caller-reserved Task id
     *
     * @return normalized A2A dispatch result
     */
    public BusDispatchResult handle(AgentBusEventEnvelope envelope, byte[] payload, String reservedTaskId) {
        throw new IllegalStateException("A2A request handler does not support caller-reserved Task ids");
    }

    private BusDispatchResult send(AgentBusEventEnvelope envelope, byte[] payload,
            BusA2AJsonRpcSupport.ParsedA2ARequest decoded, ServerCallContext context, RequestHandler handler)
            throws A2AError {
        MessageSendParams params = params(decoded, MessageSendParams.class);
        if (params.message().taskId() != null) {
            // 先由 handler 校验续跑 task 合法，再做标识解析绑定——防他租户 taskId 探入 carrier
            handler.validateRequestedTask(params.message().taskId());
        }
        BusA2AJsonRpcSupport.ParsedA2ARequest effective = bindBusIdentity(envelope, payload, decoded);
        params = params(effective, MessageSendParams.class);
        boolean streaming = isMethod(effective, "SendStreamingMessage");
        context.getState().put("_a2a_stream", streaming);
        acquireAdmission(context, params);
        // Any synchronous failure (A2AError protocol rejections included — it
        // is a RuntimeException subclass) must return the pre-acquired permit
        // when it is still ours, so the compensation rides the finally side
        // on every non-local exit before the executor adopts the permit.
        boolean dispatchSucceeded = false;
        try {
            if (streaming) {
                Flow.Publisher<StreamingEventKind> publisher = handler.onMessageSendStream(params, context);
                BusDispatchResult streamingResult = BusDispatchResult.streaming(firstEvent(publisher));
                dispatchSucceeded = true;
                return streamingResult;
            }
            requireMethod(effective, "SendMessage");
            BusDispatchResult sendResult = BusDispatchResult.response(handler.onMessageSend(params, context));
            dispatchSucceeded = true;
            return sendResult;
        } finally {
            if (!dispatchSucceeded) {
                returnPreAcquiredAdmission(context);
            }
        }
    }

    /**
     * Front authoritative admission (pre-acquire and handover): runs the
     * unified two-level classification and acquires a permit before the
     * request enters the SDK pipeline, marking the call context so the agent
     * executor adopts the already-held permit. A rejection throws before any
     * task state transition, so a bus continuation cannot transcribe the
     * original task to FAILED. A missing service (bean absent) falls back to
     * executor-authoritative admission.
     *
     * @param context the bus call context carrying the handover marker
     * @param params the decoded message send parameters (logging only)
     * @throws A2AError when the request is rejected by admission control
     */
    private void acquireAdmission(ServerCallContext context, MessageSendParams params) throws A2AError {
        TaskAdmissionService service = admissionService();
        if (service == null) {
            return;
        }
        Optional<String> eventRejection = service.checkEventSafety();
        if (eventRejection.isPresent()) {
            logRejected(params.message().contextId(), eventRejection.get());
            throw admissionError(eventRejection.get());
        }
        if (!service.tryAcquire()) {
            String businessCode = service.classifyPoolExhaustion();
            logRejected(params.message().contextId(), businessCode);
            throw admissionError(businessCode);
        }
        context.getState().put(TaskAdmissionService.HANDOVER_MARKER_KEY, Boolean.TRUE);
    }

    /**
     * Returns the pre-acquired permit when the dispatch failed synchronously
     * before the agent executor adopted it. The state-map removal is atomic,
     * so exactly one of {this bridge, the executor's release coordinator}
     * releases the permit; on the normal path the executor wins and this
     * method is a no-op.
     *
     * @param context the bus call context carrying the handover marker
     */
    private void returnPreAcquiredAdmission(ServerCallContext context) {
        if (context.getState().remove(TaskAdmissionService.HANDOVER_MARKER_KEY) == null) {
            return;
        }
        TaskAdmissionService service = admissionService();
        if (service != null) {
            service.release();
            LOGGER.info("[CONCURRENCY] admission_returned reason=\"sync_failure_before_execution\"");
        }
    }

    private TaskAdmissionService admissionService() {
        return admissionService.get();
    }

    private static A2AError admissionError(String businessCode) {
        return new A2AError(A2AErrorCodes.INTERNAL.code(), ADMISSION_REJECTED_MESSAGE,
                Map.of("businessCode", businessCode));
    }

    private void logRejected(String conversationId, String businessCode) {
        LOGGER.warn("[CONCURRENCY] task_rejected conversationId={} businessCode={}", conversationId, businessCode);
    }

    private static void ensureSubscribable(TaskIdParams params, ServerCallContext context, RequestHandler handler)
            throws A2AError {
        Task task = handler.onGetTask(new TaskQueryParams(params.id(), null, params.tenant()), context);
        if (task.status().state().isFinal()) {
            throw new UnsupportedOperationError(null,
                    "Cannot subscribe to task " + task.id() + " - task is in terminal state: "
                            + task.status().state(), null);
        }
    }

    /**
     * Binds the bus ingress identity into the shared trace identity bridge (invoked after
     * the handler validates the requested continuation task, so a cross-tenant taskId is
     * rejected before it can probe the carrier): envelope traceId is the single source;
     * first-hop requests missing both contextId and taskId get a generated contextId
     * injected into the payload (same caliber as the HTTP ingress filter); continuation
     * with only a taskId resolves the real contextId through the TaskStore. Non-message
     * events (query/subscribe) are not bound.
     *
     * @param envelope validated event envelope
     * @param payload raw request payload
     * @param decoded decoded request (replaced when the payload is rewritten)
     * @return the decoded request to dispatch (rewritten when contextId was injected)
     */
    private BusA2AJsonRpcSupport.ParsedA2ARequest bindBusIdentity(AgentBusEventEnvelope envelope,
            byte[] payload, BusA2AJsonRpcSupport.ParsedA2ARequest decoded) {
        if (!(decoded.params() instanceof MessageSendParams params)) {
            return decoded;
        }
        String contextId = params.message().contextId();
        String taskId = params.message().taskId();
        BusA2AJsonRpcSupport.ParsedA2ARequest effective = decoded;
        String carrierKey = contextId;
        if (isBlank(contextId) && isBlank(taskId)) {
            String generated = UUID.randomUUID().toString();
            byte[] rewritten = injectContextId(payload, generated);
            if (rewritten.length == 0) {
                return decoded;
            }
            carrierKey = generated;
            effective = decode(rewritten, envelope.tenantId());
        } else if (isBlank(contextId)) {
            carrierKey = resolveContextIdByTask(taskId);
        } else {
            LOGGER.debug("bus ingress identity binds as-is: {}", carrierKey);
        }
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(
                carrierKey, envelope.traceId(), envelope.tenantId(), "bus"));
        return effective;
    }

    private String resolveContextIdByTask(String taskId) {
        TaskStore store = taskStore.get();
        if (store != null) {
            Task task = store.get(taskId);
            if (task != null && task.contextId() != null && !task.contextId().isBlank()) {
                return task.contextId();
            }
        }
        return taskId;
    }

    private static byte[] injectContextId(byte[] payload, String contextId) {
        try {
            JsonNode root = MAPPER.readTree(payload);
            if (root == null || !(root.path("params").path("message") instanceof ObjectNode messageNode)) {
                return new byte[0];
            }
            messageNode.put("contextId", contextId);
            return MAPPER.writeValueAsBytes(root);
        } catch (java.io.IOException e) {
            return new byte[0];
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private RequestHandler requireRequestHandler() {
        return Objects.requireNonNull(requestHandler.get(), "A2A RequestHandler is unavailable");
    }

    private static StreamingEventKind firstEvent(Flow.Publisher<StreamingEventKind> publisher) {
        if (publisher == null) {
            throw new IllegalStateException("A2A stream publisher is unavailable");
        }
        CompletableFuture<StreamingEventKind> first = new CompletableFuture<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription value) {
                subscription = value;
                value.request(1);
            }

            @Override
            public void onNext(StreamingEventKind item) {
                first.complete(item);
                subscription.cancel();
            }

            @Override
            public void onError(Throwable failure) {
                first.completeExceptionally(failure);
            }

            @Override
            public void onComplete() {
                first.completeExceptionally(new IllegalStateException("A2A stream completed without an event"));
            }
        });
        try {
            return first.get(FIRST_STREAM_EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            throw new IllegalStateException("Interrupted while waiting for the first A2A stream event", failure);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("A2A stream failed before its first event", failure.getCause());
        } catch (TimeoutException failure) {
            throw new IllegalStateException("Timed out waiting for the first A2A stream event", failure);
        }
    }

    private static ServerCallContext context(AgentBusEventEnvelope envelope) {
        Map<String, Object> state = new HashMap<>();
        state.put("tenantId", envelope.tenantId());
        state.put("correlationId", envelope.correlationId());
        state.put("idempotencyKey", envelope.idempotencyKey());
        state.put("traceId", envelope.traceId());
        state.put("sourceServiceId", envelope.sourceServiceId());
        state.put("targetServiceId", envelope.targetServiceId());
        state.put("deadline", envelope.deadline());
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of());
    }

    private BusA2AJsonRpcSupport.ParsedA2ARequest decode(byte[] payload, String expectedTenant) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("PAYLOAD_EMPTY");
        }
        try {
            return jsonRpcSupport.parseRequest(new String(payload, StandardCharsets.UTF_8), expectedTenant);
        } catch (BusA2AJsonRpcSupport.RequestException failure) {
            throw requestFailure(failure.getRequestId(), failure.getError(), failure);
        }
    }

    private static A2ARequestFailure requestFailure(Object requestId, A2AError error, Throwable cause) {
        return new A2ARequestFailure(requestId, error, cause);
    }

    private static <T> T params(BusA2AJsonRpcSupport.ParsedA2ARequest request, Class<T> type) {
        if (!type.isInstance(request.params())) {
            throw new InvalidRequestError("A2A method does not match bus event");
        }
        return type.cast(request.params());
    }

    private static void requireMethod(BusA2AJsonRpcSupport.ParsedA2ARequest payload, String expected) {
        if (isMethod(payload, expected)) {
            return;
        }
        throw new InvalidRequestError("A2A method does not match bus event");
    }

    private static boolean isMethod(BusA2AJsonRpcSupport.ParsedA2ARequest payload, String expected) {
        return expected.equals(payload.method());
    }

    /**
     * Preserves the A2A error and any request id recovered during the original parse.
     *
     * @since 2026-08-28
     */
    public static final class A2ARequestFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient Object requestId;
        private final A2AError error;

        private A2ARequestFailure(Object requestId, A2AError error, Throwable cause) {
            super(Objects.requireNonNull(error).getMessage(), cause);
            this.requestId = requestId;
            this.error = error;
        }

        /**
         * Returns the request id recovered before the failure.
         *
         * @return recovered request id, if valid
         */
        public Optional<Object> requestId() {
            return Optional.ofNullable(requestId);
        }

        /**
         * Returns the A2A protocol error.
         *
         * @return A2A protocol error
         */
        public A2AError error() {
            return error;
        }
    }
}
