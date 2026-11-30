/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.part.A2aPartLimits;
import com.openjiuwen.service.spec.part.A2aPartRules;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;

/**
 * Bridges a host-defined REST request to the runtime A2A request handler and response projections.
 *
 * @since 0.1.0
 */
final class CustomRestA2ABridge {
    static final String STREAM_STATE_KEY = "_a2a_stream";
    private static final Logger log = LoggerFactory.getLogger(CustomRestA2ABridge.class);

    private final CustomRestProtocolAdapter adapter;
    private final RequestHandler requestHandler;
    private final CustomRestA2ATaskResolver resolver;
    private final AgentReadiness readiness;
    private final ConcurrentHashMap<String, Object> reservations = new ConcurrentHashMap<>();
    private ObjectProvider<TaskAdmissionGate> admissionGateProvider;
    private ObjectProvider<TaskAdmissionService> admissionServiceProvider;
    private ObjectProvider<AgentHandler> agentHandlerProvider;
    private ObjectProvider<HostedAgentDefinitions> hostedDefinitionsProvider;

    CustomRestA2ABridge(
            CustomRestProtocolAdapter adapter, RequestHandler requestHandler, TaskStore taskStore,
            AgentReadiness readiness) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.requestHandler = Objects.requireNonNull(requestHandler, "requestHandler");
        this.resolver = new CustomRestA2ATaskResolver(Objects.requireNonNull(taskStore, "taskStore"));
        this.readiness = readiness;
    }

    @Autowired
    void setAgentHandlerProvider(ObjectProvider<AgentHandler> provider) {
        agentHandlerProvider = provider;
    }

    @Autowired
    void setHostedDefinitionsProvider(
            ObjectProvider<HostedAgentDefinitions> provider) {
        hostedDefinitionsProvider = provider;
    }

    private void requireSkillReadiness() {
        // This ingress dispatches through the default A2A handler. Check that handler only;
        // other hosted Agents and unrelated business handlers must remain independently available.
        var definitions = hostedDefinitionsProvider == null ? null : hostedDefinitionsProvider.getIfAvailable();
        var handler = definitions == null ? (agentHandlerProvider == null ? null : agentHandlerProvider.getIfUnique())
                : definitions.entries().stream().filter(entry -> entry.agentId().equals(definitions.defaultAgentId()))
                .findFirst().orElseThrow().handler();
        if (handler instanceof SkillInvocationReadiness skills) {
            try {
                skills.requireSkillsReady();
            } catch (AgentExecutionException failure) {
                if (!"SKILLS_NOT_READY".equals(failure.getDescriptor().code())) {
                    throw failure;
                }
                throw new CustomRestFailure(
                        503, "skills_not_ready", "SkillHub skills are not" + " ready", failure.getDescriptor().code());
            }
        }
    }

    @Autowired
    void setAdmissionGateProvider(ObjectProvider<TaskAdmissionGate> admissionGateProvider) {
        this.admissionGateProvider = admissionGateProvider;
    }

    @Autowired
    void setAdmissionServiceProvider(ObjectProvider<TaskAdmissionService> admissionServiceProvider) {
        this.admissionServiceProvider = admissionServiceProvider;
    }

    Prepared prepare(CustomRestProtocolAdapter.Context context, boolean acceptsSse) {
        CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);
        validateCommand(command);
        validateParts(command);
        if (command.stream() && !acceptsSse) {
            throw new CustomRestFailure(406, "stream_not_acceptable", "The request does not accept an SSE response");
        }
        if (readiness != null && !readiness.isAgentLoaded()) {
            throw new CustomRestFailure(503, "agent_not_ready", "The agent is not ready");
        }
        requireSkillReadiness();
        Optional<TaskAdmissionService> admissionService = admissionService();
        if (admissionService.isEmpty() && isAdmissionOverloaded()) {
            logRejected(command.params().message().contextId());
            throw new CustomRestFailure(503, "concurrent_limit_reached", "Concurrent task limit reached");
        }
        boolean preAcquiredAdmission = admissionService.isPresent()
                && acquireAdmissionPermit(admissionService.get(), command);

        MessageSendParams preparedParams = command.params();
        Message original = preparedParams.message();
        String tenantId = preparedParams.tenant();
        String conversationId = original.contextId();
        boolean preparedSuccessfully = false;
        Object token = null;
        try {
            token = acquire(conversationId);
            if (original.taskId() == null) {
                String resolvedTaskId = resolver.resolveTaskId(tenantId, conversationId).orElse(null);
                if (resolvedTaskId != null) {
                    Message resumedMessage = Message.builder(original).taskId(resolvedTaskId).build();
                    preparedParams = new MessageSendParams(
                            resumedMessage, preparedParams.configuration(), preparedParams.metadata(), tenantId);
                }
            }
            preparedSuccessfully = true;
            return new Prepared(context, preparedParams, command.stream(), token, preAcquiredAdmission);
        } finally {
            if (!preparedSuccessfully) {
                if (token != null) {
                    release(conversationId, token);
                }
                if (preAcquiredAdmission) {
                    admissionService.ifPresent(CustomRestA2ABridge::releasePreAcquiredAdmission);
                }
            }
        }
    }

    /**
     * Front authoritative admission for the pre-acquire-and-handover pattern:
     * runs the unified two-level classification and acquires one permit before
     * the request enters the A2A pipeline. The acquired permit is handed over
     * to the agent executor through the {@link ServerCallContext} state marker
     * ({@link TaskAdmissionService#HANDOVER_MARKER_KEY}); if the request fails
     * synchronously before adoption, the caller removes the marker and
     * compensates with {@link TaskAdmissionService#release()}.
     *
     * @param service the admission service exposed by the runtime
     * @param command the validated adapter command about to be dispatched
     * @return {@code true} when a permit was acquired and must be handed over
     */
    private boolean acquireAdmissionPermit(
            TaskAdmissionService service, CustomRestProtocolAdapter.A2ASendCommand command) {
        Optional<String> eventRejection = service.checkEventSafety();
        if (eventRejection.isPresent()) {
            logAdmissionRejected(command.params().message().contextId(), eventRejection.get());
            throw new CustomRestFailure(
                    503, "agent_runtime_unavailable", "Agent runtime is temporarily"
                    + " unavailable", eventRejection.get());
        }
        if (!service.tryAcquire()) {
            String businessCode = service.classifyPoolExhaustion();
            logAdmissionRejected(command.params().message().contextId(), businessCode);
            throw new CustomRestFailure(503, "concurrent_limit_reached", "Concurrent task limit reached", businessCode);
        }
        return true;
    }

    private Optional<TaskAdmissionService> admissionService() {
        return admissionServiceProvider != null ? Optional.ofNullable(admissionServiceProvider.getIfAvailable())
                : Optional.empty();
    }

    private static void logAdmissionRejected(String conversationId, String businessCode) {
        log.warn("[CONCURRENCY] task_rejected conversationId={} reason=\"{}\"", conversationId, businessCode);
    }

    /**
     * Compensating release for a permit acquired in {@link #prepare(CustomRestProtocolAdapter.Context, boolean)}
     * when preparation fails after the acquire — at that point no handover
     * marker exists, so the release is unconditional.
     *
     * @param service the admission service the permit was acquired from
     */
    private static void releasePreAcquiredAdmission(TaskAdmissionService service) {
        service.release();
        log.info("[CONCURRENCY] admission_returned reason=\"prepare_failure_before_handover\"");
    }

    /**
     * Compensating release for a pre-acquired permit after a synchronous
     * dispatch failure: removes the handover marker atomically, so the
     * compensating release runs at most once — after adoption the round lease
     * owns the release lifecycle (the coordinator releases on consequence
     * landing or TTL), otherwise this bridge compensates here.
     *
     * @param context the call context carrying the handover marker
     */
    private void returnPreAcquiredAdmission(ServerCallContext context) {
        if (context.getState().remove(TaskAdmissionService.HANDOVER_MARKER_KEY) == null) {
            return;
        }
        admissionService().ifPresent(service -> {
            service.release();
            log.info("[CONCURRENCY] admission_returned reason=\"sync_failure_before_execution\"");
        });
    }

    /**
     * Legacy read-only admission pre-check, used only when no
     * {@link TaskAdmissionService} bean is available (older runtime). It
     * carries no permit and has no release obligation; authoritative
     * admission happens in {@code A2AAgentExecutor.executeRequest()}.
     *
     * @return {@code true} if the admission limit is reached, {@code false} otherwise
     */
    private boolean isAdmissionOverloaded() {
        if (admissionGateProvider == null) {
            return false;
        }
        TaskAdmissionGate admissionGate = admissionGateProvider.getIfAvailable();
        return admissionGate != null && admissionGate.limit() >= 0
                && admissionGate.currentCount() >= admissionGate.limit();
    }

    private void logRejected(String conversationId) {
        TaskAdmissionGate gate = admissionGateProvider != null ? admissionGateProvider.getIfAvailable() : null;
        if (gate != null) {
            log.warn(
                    "[CONCURRENCY] task_rejected conversationId={} currentActive={}" + " " + "maxConcurrent={}"
                    + " reason=\"limit_reached\"", conversationId, gate.currentCount(), gate.limit());
        }
    }

    Object executeBlocking(Prepared prepared) {
        ServerCallContext context = callContext(prepared.stream(), prepared.preAcquiredAdmission());
        Task task;
        try {
            EventKind result = requestHandler.onMessageSend(prepared.params(), context);
            if (!(result instanceof Task)) {
                throw new CustomRestFailure(
                        502, "invalid_a2a_result", "The A2A runtime returned an" + " invalid blocking result");
            }
            task = (Task) result;
        } catch (A2AError error) {
            returnPreAcquiredAdmission(context);
            throw mapA2AError(error);
        } catch (CustomRestFailure failure) {
            returnPreAcquiredAdmission(context);
            throw failure;
        } catch (RuntimeException error) {
            returnPreAcquiredAdmission(context);
            throw new CustomRestFailure(
                    500, "adapter_execution_failed", "The A2A runtime could not" + " execute the request", error);
        } finally {
            release(prepared.params().message().contextId(), prepared.token());
        }
        return projectTask(task, prepared.httpContext());
    }

    Flow.Publisher<StreamingEventKind> executeStream(Prepared prepared) {
        ServerCallContext context = callContext(prepared.stream(), prepared.preAcquiredAdmission());
        try {
            return Objects.requireNonNull(
                    requestHandler.onMessageSendStream(prepared.params(), context),
                    "RequestHandler returned a null publisher");
        } catch (A2AError error) {
            returnPreAcquiredAdmission(context);
            release(prepared.params().message().contextId(), prepared.token());
            throw mapA2AError(error);
        } catch (RuntimeException error) {
            returnPreAcquiredAdmission(context);
            release(prepared.params().message().contextId(), prepared.token());
            throw new CustomRestFailure(500, "adapter_execution_failed", "The A2A stream could not be started", error);
        }
    }

    Object projectError(CustomRestFailure failure, CustomRestProtocolAdapter.Context context) {
        Object projected = adapter.fromError(failure.toError(), context);
        return projected != null ? projected : fallbackError(failure);
    }

    CustomRestProtocolAdapter
            .SseEvent projectStreamError(CustomRestFailure failure, CustomRestProtocolAdapter.Context context) {
        CustomRestProtocolAdapter.SseEvent projected = adapter.fromStreamError(failure.toError(), context);
        return projected != null ? projected : fallbackSseError(failure);
    }

    CustomRestProtocolAdapter
            .SseEvent projectEvent(StreamingEventKind event, CustomRestProtocolAdapter.Context context) {
        CustomRestProtocolAdapter.SseEvent projected = adapter.fromA2AStreamEvent(event, context);
        if (projected == null) {
            throw new CustomRestFailure(
                    500, "adapter_execution_failed", "The custom stream event could" + " not be projected");
        }
        return projected;
    }

    CustomRestFailure streamFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof CustomRestFailure failure) {
                return failure;
            }
            if (current instanceof A2AError error) {
                return mapA2AError(error);
            }
            current = current.getCause();
        }
        return new CustomRestFailure(500, "adapter_execution_failed", "The A2A stream failed");
    }

    boolean confirmObservable(String taskId, Prepared prepared) {
        return resolver.isObservableFormalParent(taskId, prepared.params().message().contextId());
    }

    void release(Prepared prepared) {
        release(prepared.params().message().contextId(), prepared.token());
    }

    private Object projectTask(Task task, CustomRestProtocolAdapter.Context context) {
        Object projected = adapter.fromA2ATask(task, context);
        if (projected == null) {
            throw new CustomRestFailure(500, "adapter_execution_failed", "The custom response could not be projected");
        }
        return projected;
    }

    private Object acquire(String conversationId) {
        Object token = new Object();
        if (reservations.putIfAbsent(conversationId, token) != null) {
            throw new CustomRestFailure(
                    409, "conversation_busy", "The conversation is currently" + " processing another request");
        }
        return token;
    }

    private void release(String conversationId, Object token) {
        reservations.remove(conversationId, token);
    }

    private static ServerCallContext callContext(boolean stream, boolean preAcquiredAdmission) {
        ServerCallContext context = new ServerCallContext(
                UnauthenticatedUser.INSTANCE, Map.of(STREAM_STATE_KEY, stream), Set.of());
        if (preAcquiredAdmission) {
            context.getState().put(TaskAdmissionService.HANDOVER_MARKER_KEY, Boolean.TRUE);
        }
        return context;
    }

    private static void validateCommand(CustomRestProtocolAdapter.A2ASendCommand command) {
        if (command == null || command.params() == null) {
            throw new CustomRestFailure(
                    500, "adapter_execution_failed", "The custom protocol adapter" + " returned an invalid command");
        }
        if (command.params().message().contextId() == null || command.params().message().contextId().isBlank()) {
            throw new CustomRestFailure(400, "invalid_custom_request", "conversationId is required");
        }
    }

    /**
     * Normalizes the adapter-produced message parts into the unified map representation
     * (design FEAT-036 §5.2) and applies the same protocol-level hygiene rules as the
     * standard {@code /a2a} inbound path, so multipart-originated requests share one
     * validation contract (§4.6). Violations surface as the existing 400 parameter error.
     *
     * @param command the adapter-produced A2A send command whose parts are validated
     * @throws CustomRestFailure when a part violates the shared hygiene rules
     */
    private static void validateParts(CustomRestProtocolAdapter.A2ASendCommand command) {
        List<Part<?>> parts = command.params().message().parts();
        if (parts == null || parts.isEmpty()) {
            return;
        }
        List<Map<String, Object>> normalized = new ArrayList<>(parts.size());
        for (Part<?> part : parts) {
            normalizePart(part).ifPresent(normalized::add);
        }
        A2aPartRules.validate(
                normalized, A2aPartLimits.DEFAULT_MAX_RAW_BYTES, A2aPartLimits.DEFAULT_MAX_TEXT_DATA_BYTES,
                A2aPartLimits.DEFAULT_MAX_PARTS).ifPresent(message -> {
                    throw new CustomRestFailure(400, "invalid_custom_request", "Invalid parts: " + message);
                });
    }

    private static Optional<Map<String, Object>> normalizePart(Part<?> part) {
        Map<String, Object> entry = new LinkedHashMap<>();
        if (part instanceof TextPart textPart) {
            if (textPart.text() == null || textPart.text().isBlank()) {
                return Optional.empty();
            }
            entry.put("kind", "text");
            entry.put("text", textPart.text());
            copyPartMetadata(entry, textPart.metadata());
        } else if (part instanceof FilePart filePart && filePart.file() instanceof FileWithBytes withBytes) {
            entry.put("kind", "raw");
            entry.put("bytesBase64", withBytes.bytes());
            putIfNotBlank(entry, "filename", withBytes.name());
            putIfNotBlank(entry, "mediaType", withBytes.mimeType());
            copyPartMetadata(entry, filePart.metadata());
        } else if (part instanceof FilePart filePart && filePart.file() instanceof FileWithUri withUri) {
            entry.put("kind", "url");
            entry.put("url", withUri.uri());
            putIfNotBlank(entry, "filename", withUri.name());
            putIfNotBlank(entry, "mediaType", withUri.mimeType());
            copyPartMetadata(entry, filePart.metadata());
        } else if (part instanceof DataPart dataPart) {
            entry.put("kind", "data");
            entry.put("data", dataPart.data());
            copyPartMetadata(entry, dataPart.metadata());
        } else {
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    /**
     * Copies part metadata into the normalized map so the shared hygiene rules
     * (including the metadata size limit) apply to custom-rest-originated parts
     * exactly as they do on the standard {@code /a2a} inbound path.
     *
     * @param entry the normalized part map under construction
     * @param metadata the SDK part metadata, or {@code null} when absent
     */
    private static void copyPartMetadata(Map<String, Object> entry, Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return;
        }
        Map<String, Object> copied = new LinkedHashMap<>(metadata.size());
        metadata.forEach(copied::put);
        entry.put("metadata", copied);
    }

    private static void putIfNotBlank(Map<String, Object> entry, String key, String value) {
        if (value != null && !value.isBlank()) {
            entry.put(key, value);
        }
    }

    private static CustomRestFailure mapA2AError(A2AError error) {
        Optional<String> businessCode = admissionBusinessCode(error);
        if (businessCode.isPresent()) {
            if (TaskAdmissionService.BUSINESS_CODE_EVENT_QUEUE_STATE_UNAVAILABLE.equals(businessCode.get())) {
                return new CustomRestFailure(
                        503, "agent_runtime_unavailable", "Agent runtime is"
                        + " temporarily unavailable", businessCode.get());
            }
            return new CustomRestFailure(
                    503, "concurrent_limit_reached", "Concurrent task limit" + " reached", businessCode.get());
        }
        int code = error.getCode() == null ? 0 : error.getCode();
        A2AErrorCodes known = A2AErrorCodes.fromCode(code);
        int status = known == null ? 500 : known.httpCode();
        return new CustomRestFailure(status, "a2a_" + code, "The A2A runtime rejected the request");
    }

    /**
     * Dual identification of an admission rejection raised by the runtime:
     * the business code carried in the error details is authoritative, and
     * the legacy message literal is honored while older runtimes still
     * reject with it. Any other INTERNAL error is not an admission rejection.
     *
     * @param error the A2A error raised by the runtime
     * @return the overload business code, empty when the error is
     *         not an admission rejection
     */
    private static Optional<String> admissionBusinessCode(A2AError error) {
        Integer code = error.getCode();
        if (code == null || code != A2AErrorCodes.INTERNAL.code()) {
            return Optional.empty();
        }
        if (error.getDetails() != null && error.getDetails().get("businessCode") instanceof String businessCode) {
            return Optional.of(businessCode);
        }
        if ("Service Unavailable: concurrent task limit reached".equals(error.getMessage())) {
            return Optional.of(TaskAdmissionService.BUSINESS_CODE_CONCURRENCY_LIMIT_REACHED);
        }
        return Optional.empty();
    }

    static Map<String, Object> fallbackError(CustomRestFailure failure) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", failure.getCode());
        error.put("message", failure.getMessage());
        if (failure.getBusinessCode() != null) {
            error.put("businessCode", failure.getBusinessCode());
        }
        return Map.of("error", error);
    }

    static CustomRestProtocolAdapter.SseEvent fallbackSseError(CustomRestFailure failure) {
        return new CustomRestProtocolAdapter.SseEvent("error", fallbackError(failure));
    }

    static boolean isSerializable(ObjectMapper objectMapper, Object value) {
        try {
            objectMapper.writeValueAsBytes(value);
            return true;
        } catch (JsonProcessingException | RuntimeException exception) {
            return false;
        }
    }

    record Prepared(
            CustomRestProtocolAdapter.Context httpContext, MessageSendParams params, boolean stream, Object token,
            boolean preAcquiredAdmission) {
    }
}
