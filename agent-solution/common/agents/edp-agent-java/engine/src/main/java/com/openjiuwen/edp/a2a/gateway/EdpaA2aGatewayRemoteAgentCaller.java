/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.a2a.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.A2aErrorMetadata;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;

import jakarta.annotation.PreDestroy;

import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * EDPA A2A gateway {@link RemoteAgentCaller} (LLD Feat-Func-028 §5/§6): routes
 * {@code call_versatile} delegation via the A2A SDK {@link Client} to
 * {@code gatewayBaseUrl + "/a2a/" + agentId} and consumes SSE streaming events.
 *
 * <p>Outbound: the EDPA internal envelope ({@code RemoteCall#message()}, JSON
 * with {@code query/structured/parts}) is converted by
 * {@link EdpaA2aGatewayMessageBuilder} into standard A2A parts
 * ({@code TextPart + FilePart* + DataPart}). Messages that are not envelopes
 * (e.g. subagent delegation) fall back to a single {@code TextPart} so
 * non-versatile delegation keeps working in gateway mode (拍板点). Envelope
 * shape is strict: {@code structured} must be an object and {@code parts}
 * must be an array — a message carrying a business key named
 * {@code structured}/{@code parts} with a different JSON type is NOT an
 * envelope and falls back to {@code TextPart}; only an envelope-shaped
 * message whose {@code query} is not a plain string fails with
 * {@code EDPA_A2A_GATEWAY_QUERY_MIXED}.</p>
 *
 * <p>Headers: {@code token} (required; fail-fast when missing) plus per-call
 * {@code userid} resolved from the ingress-captured upstream headers map
 * ({@code RemoteCall#metadata()} under key {@code headers}, names lowercased)
 * via {@link EdpaA2aGatewayProperties#getUseridSourceHeader()} (default
 * {@code userid}; lowercase wire name — the gateway is case-sensitive). No
 * fallback to {@code ServeRequest#getUserId()} (LLD §3.5).</p>
 *
 * <p>Inbound: every artifact update is forwarded to the observer (the runtime
 * projects it to the frontend SSE). {@link EdpaA2aChunkClassifier} then gates
 * result extraction — only {@code EDPA_PROCESS} artifacts may become the
 * business result; all-empty chunks are never rewritten into results (LLD
 * §5.2). Streamed text accumulates per artifactId: {@code append=true} chunks
 * concatenate onto the same artifact's previous text, other updates replace
 * it, and a blank extraction never wipes prior non-blank content. Terminal
 * convergence follows LLD §5.1: INPUT_REQUIRED first, then FAILED status
 * message, then COMPLETED task snapshot &gt; streamed content &gt; status
 * message (the terminal task snapshot carried by a {@code TaskEvent} is the
 * authoritative accumulated state); {@code answer} envelopes carrying
 * {@code intent_id} are preserved verbatim. AUTH_REQUIRED (SDK 契约空白) is
 * explicitly classified as {@code REMOTE_AUTH_REQUIRED} rather than folded
 * into INPUT_REQUIRED — it signals downstream authentication/authorization
 * need, not a user-input wait. Terminal FAILED/COMPLETED
 * outcomes carry the structured failure descriptor decoded from the status
 * message metadata ({@link A2aErrorMetadata}), mirroring the runtime's
 * {@code RemoteInvocationBatchMapper.callbackOutcome}.</p>
 *
 * <p>Activated by {@code edpa.agent.a2a-gateway.enabled=true} (see
 * {@code EdpaA2aGatewayAutoConfiguration}).</p>
 *
 * @since 0.1.2
 */
public final class EdpaA2aGatewayRemoteAgentCaller implements RemoteAgentCaller {
    /** Metadata key carrying the ingress-captured upstream HTTP headers. */
    static final String METADATA_KEY_SOURCE_HEADERS = "headers";

    /** Uppercase A2A protocol binding matching TransportProtocol.JSONRPC.asString(). */
    static final String PROTOCOL_BINDING_JSONRPC = "JSONRPC";

    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaA2aGatewayRemoteAgentCaller.class);
    private static final String HEADER_TOKEN = "token";
    private static final String HEADER_USER_ID = "userid";
    private static final String ERROR_QUERY_MIXED = "EDPA_A2A_GATEWAY_QUERY_MIXED";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<Map<String, Object>>> PART_LIST_TYPE = new TypeReference<>() {
    };

    private final EdpaA2aGatewayProperties properties;
    private final RemoteAgentCardResolver cardResolver;
    private final EdpaA2aGatewayMessageBuilder messageBuilder;
    private final EdpaA2aChunkClassifier chunkClassifier;
    private final A2AHttpClient httpClient;
    private final Map<String, Client> clientCache = new ConcurrentHashMap<>();
    private final Set<String> ephemeralCardWarnedAgents = ConcurrentHashMap.newKeySet();

    /**
     * Constructs the gateway caller.
     *
     * @param properties      the gateway properties
     * @param cardResolver    the gateway card resolver (URL construction)
     * @param messageBuilder  the envelope-to-parts message builder
     * @param chunkClassifier the artifact chunk classifier
     */
    public EdpaA2aGatewayRemoteAgentCaller(EdpaA2aGatewayProperties properties,
            RemoteAgentCardResolver cardResolver, EdpaA2aGatewayMessageBuilder messageBuilder,
            EdpaA2aChunkClassifier chunkClassifier) {
        this.properties = properties;
        this.cardResolver = cardResolver;
        this.messageBuilder = messageBuilder;
        this.chunkClassifier = chunkClassifier;
        // 状态码校验包装：下游 4xx/5xx 显式失败（LLD §7.3），而非悬挂至 callTimeoutSeconds
        this.httpClient = new EdpaA2aStatusCheckingHttpClient();
    }

    @Override
    public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver eventObserver) {
        String agentId = call.agentName();
        if (properties.getToken() == null || properties.getToken().isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "EdpaA2aGatewayRemoteAgentCaller: edpa.agent.a2a-gateway.token is not configured", null));
        }
        String jsonRpcUrl = cardResolver.resolveJsonRpcUrl(agentId);
        if (jsonRpcUrl == null || jsonRpcUrl.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "EdpaA2aGatewayRemoteAgentCaller: cannot resolve JSON-RPC URL for agentId=" + agentId, null));
        }
        String contextId = call.contextId() != null ? call.contextId() : UUID.randomUUID().toString();
        Optional<String> userId = resolveUserId(call);
        LOGGER.info("EdpaA2A gateway call agent={} url={} userId={} messageLen={}",
                agentId, jsonRpcUrl, userId.orElse(null), call.message() != null ? call.message().length() : 0);

        MessageSendParams params;
        try {
            params = buildSendParams(call, contextId);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            // 信封 QUERY_MIXED 抛 IllegalStateException、附件非法抛 IllegalArgumentException：均走失败快速路径
            return CompletableFuture.failedFuture(ex);
        }
        AgentCard card = buildEphemeralCard(agentId, jsonRpcUrl);
        Client client = getOrCreateClient(card);
        ClientCallContext context = new ClientCallContext(Map.of(), buildHeaders(userId.orElse(null)));
        CompletableFuture<RemoteCallOutcome> result = new CompletableFuture<>();
        result.orTimeout(properties.getCallTimeoutSeconds(), TimeUnit.SECONDS);
        BiConsumer<ClientEvent, AgentCard> eventConsumer =
                createEventConsumer(agentId, result, eventObserver);
        try {
            client.sendMessage(params, List.of(eventConsumer),
                    error -> completeOnStreamEnd(agentId, result, error), context);
        } catch (A2AClientException ex) {
            // sendMessage 声明抛 A2AClientException（未受检，extends RuntimeException）：
            // 同步失败（如非法参数/连接拒绝）必须完成 future，不能逃逸到调用方
            result.completeExceptionally(new IllegalStateException(
                    "EdpaA2A gateway call failed for agentId=" + agentId, ex));
        }
        return result;
    }

    private MessageSendParams buildSendParams(RemoteCall call, String contextId) {
        Message message = buildOutboundMessage(call, contextId);
        Map<String, Object> metadata = call.metadata();
        if (metadata != null && metadata.containsKey(METADATA_KEY_SOURCE_HEADERS)) {
            // LLD §3.5：ingress 捕获的上游 headers（认证相关）不得进入出站 message metadata
            metadata = new LinkedHashMap<>(metadata);
            metadata.remove(METADATA_KEY_SOURCE_HEADERS);
        }
        return MessageSendParams.builder().message(message).metadata(metadata).build();
    }

    /**
     * Builds the outbound A2A message: envelope → standard parts, or plain
     * TextPart fallback for non-envelope messages.
     *
     * <p>Package-private for test access.</p>
     *
     * @param call      the remote call coordinates
     * @param contextId the conversation context id
     * @return the outbound A2A message
     * @throws IllegalStateException when the envelope query is not a plain string
     */
    Message buildOutboundMessage(RemoteCall call, String contextId) {
        String raw = call.message() != null ? call.message() : "";
        Optional<Envelope> envelope = parseEnvelope(raw);
        if (envelope.isEmpty()) {
            if (!raw.isBlank()) {
                LOGGER.warn("EdpaA2A gateway: message is not an EDPA envelope ({} bytes), "
                        + "sending as plain TextPart", raw.length());
            }
            return messageBuilder.build(raw, Map.of(), List.of(), contextId, call.taskId());
        }
        Envelope e = envelope.get();
        return messageBuilder.build(e.query(), e.structured(), e.parts(), contextId, call.taskId());
    }

    /**
     * Recognizes the EDPA internal envelope: a JSON object whose
     * {@code structured} key (if present) is an object and whose
     * {@code parts} key (if present) is an array. A message carrying a
     * business key named {@code structured}/{@code parts} with a different
     * JSON type is NOT envelope-shaped and falls back to a plain
     * {@code TextPart} (subagent payloads keep working). Only an
     * envelope-shaped message whose {@code query} is not a plain string is a
     * mixed payload and fails with {@code EDPA_A2A_GATEWAY_QUERY_MIXED}.
     *
     * @param raw the raw message JSON text (may be {@code null} or blank)
     * @return the parsed envelope, or empty when the message is not envelope-shaped
     */
    private Optional<Envelope> parseEnvelope(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(raw);
            if (!root.isObject()) {
                return Optional.empty();
            }
            JsonNode structuredNode = root.get("structured");
            JsonNode partsNode = root.get("parts");
            boolean structuredEnvelope = structuredNode != null && structuredNode.isObject();
            boolean partsEnvelope = partsNode != null && partsNode.isArray();
            if (!structuredEnvelope && !partsEnvelope) {
                return Optional.empty();
            }
            JsonNode queryNode = root.get("query");
            if (queryNode == null || !queryNode.isTextual()) {
                throw new IllegalStateException(ERROR_QUERY_MIXED
                        + ": query must be a plain string; structured fields must be carried in DataPart");
            }
            Map<String, Object> structured = structuredEnvelope
                    ? OBJECT_MAPPER.convertValue(structuredNode, MAP_TYPE)
                    : Map.of();
            List<Map<String, Object>> parts = partsEnvelope
                    ? OBJECT_MAPPER.convertValue(partsNode, PART_LIST_TYPE)
                    : List.of();
            return Optional.of(new Envelope(queryNode.asText(""), structured, parts));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /** Internal envelope coordinates parsed from RemoteCall#message(). */
    record Envelope(String query, Map<String, Object> structured, List<Map<String, Object>> parts) {
    }

    /**
     * Per-call accumulator for streamed EDPA_PROCESS artifact text (LLD §5.2):
     * text is kept per artifactId — {@code append=true} chunks concatenate
     * onto the same artifactId's previous text, other updates replace it.
     * Blank extractions never reach this accumulator (the caller skips them),
     * so they can never wipe prior non-blank content. The terminal
     * {@code streamedText} is the accumulated text of the most recently
     * updated artifactId.
     *
     * <p>Package-private for test access.</p>
     */
    static final class ArtifactTextAccumulator {
        private final Map<String, String> textById = new LinkedHashMap<>();
        private String lastArtifactId;

        void update(String artifactId, String text, boolean append) {
            if (artifactId == null) {
                return;
            }
            String previous = textById.get(artifactId);
            if (append && previous != null) {
                textById.put(artifactId, previous + text);
            } else {
                textById.put(artifactId, text);
            }
            lastArtifactId = artifactId;
        }

        String streamedText() {
            return lastArtifactId == null ? "" : textById.get(lastArtifactId);
        }
    }

    private BiConsumer<ClientEvent, AgentCard> createEventConsumer(String agentId,
            CompletableFuture<RemoteCallOutcome> result, EventObserver eventObserver) {
        ArtifactTextAccumulator accumulator = new ArtifactTextAccumulator();
        return (event, ignoredCard) -> {
            try {
                handleClientEvent(event, agentId, result, eventObserver, accumulator);
            } catch (IllegalStateException | IllegalArgumentException | NullPointerException
                    | ClassCastException | A2AClientException ex) {
                // 事件回调异常须转 future 完成而非穿透 SDK 回调；兜底由 result.orTimeout 保证不悬挂
                result.completeExceptionally(ex);
            }
        };
    }

    private void handleClientEvent(ClientEvent event, String agentId,
            CompletableFuture<RemoteCallOutcome> result, EventObserver eventObserver,
            ArtifactTextAccumulator accumulator) {
        if (result.isDone()) {
            return;
        }
        if (event instanceof TaskUpdateEvent tue) {
            if (tue.getUpdateEvent() instanceof TaskArtifactUpdateEvent aue) {
                handleArtifact(aue, result, eventObserver, accumulator);
            } else if (tue.getUpdateEvent() instanceof TaskStatusUpdateEvent sue) {
                handleStatusUpdate(sue, tue.getTask(), result, eventObserver, accumulator);
            } else {
                LOGGER.debug("EdpaA2A gateway: unrecognized TaskUpdateEvent payload class={}",
                        tue.getUpdateEvent() != null ? tue.getUpdateEvent().getClass().getName() : "null");
            }
        } else if (event instanceof TaskEvent te) {
            handleTaskEvent(te, result, eventObserver, accumulator);
        } else if (event instanceof MessageEvent me) {
            handleMessageEvent(me, result);
        } else {
            LOGGER.debug("EdpaA2A gateway: unrecognized ClientEvent class={}", event.getClass().getName());
        }
    }

    private void handleArtifact(TaskArtifactUpdateEvent aue, CompletableFuture<RemoteCallOutcome> result,
            EventObserver observer, ArtifactTextAccumulator accumulator) {
        if (result.isDone()) {
            return;
        }
        Artifact artifact = aue.artifact();
        if (artifact == null || artifact.parts() == null) {
            return;
        }
        // 透传前端：runtime MemberEventObserver 会把 artifact 事件投影到 SSE
        observer.onArtifact(aue);
        // 归属判定（LLD §5.2）：仅 EDPA_PROCESS 的 artifact 进入结果提取；
        // 空提取（如仅 FilePart 的 chunk）绝不抹掉先前非空流式内容，跳过更新
        if (chunkClassifier.classify(artifact) == EdpaA2aChunkDisposition.EDPA_PROCESS) {
            String text = A2aPartContent.extract(artifact.parts());
            if (!text.isBlank()) {
                accumulator.update(artifact.artifactId(), text, Boolean.TRUE.equals(aue.append()));
            }
        }
    }

    private void handleStatusUpdate(TaskStatusUpdateEvent sue, Task task,
            CompletableFuture<RemoteCallOutcome> result, EventObserver observer,
            ArtifactTextAccumulator accumulator) {
        if (result.isDone()) {
            return;
        }
        TaskState state = sue.status().state();
        observer.onStatus(sue);
        String statusText = sue.status().message() == null ? "" : extractText(sue.status().message().parts());
        if (state == TaskState.TASK_STATE_INPUT_REQUIRED) {
            String inputPrompt = statusText.isBlank() ? "Remote agent requires input" : statusText;
            result.complete(new RemoteCallOutcome(sue.taskId(), state, resultCategory(state), null, inputPrompt));
        } else if (state == TaskState.TASK_STATE_AUTH_REQUIRED) {
            // LLD §5.1 契约空白：AUTH_REQUIRED 是「下游需要认证/授权」，不是「等待用户输入」——
            // 显式分类为 REMOTE_AUTH_REQUIRED 并透出下游文案，不套用 input prompt，
            // 上层可据此触发认证续期/失败上报而非索要输入
            result.complete(new RemoteCallOutcome(sue.taskId(), state, resultCategory(state), statusText, null));
        } else if (state.isFinal()) {
            completeFinalTaskOutcome(sue.taskId(), sue.status(), task, result, accumulator);
        } else {
            LOGGER.debug("EdpaA2A gateway: non-terminal status update state={}", state);
        }
    }

    private void handleTaskEvent(TaskEvent te, CompletableFuture<RemoteCallOutcome> result,
            EventObserver observer, ArtifactTextAccumulator accumulator) {
        if (result.isDone()) {
            return;
        }
        Task task = te.getTask();
        TaskState state = task.status().state();
        observer.onStatus(new TaskStatusUpdateEvent(task.id(), task.status(), task.contextId(), Map.of()));
        String statusText = task.status().message() == null ? "" : extractText(task.status().message().parts());
        if (state == TaskState.TASK_STATE_INPUT_REQUIRED) {
            String inputPrompt = statusText.isBlank() ? "Remote agent requires input" : statusText;
            result.complete(new RemoteCallOutcome(task.id(), state, resultCategory(state), null, inputPrompt));
        } else if (state == TaskState.TASK_STATE_AUTH_REQUIRED) {
            // 同 handleStatusUpdate：AUTH_REQUIRED 显式分类，不折叠为「等待用户输入」
            result.complete(new RemoteCallOutcome(task.id(), state, resultCategory(state), statusText, null));
        } else if (state.isFinal()) {
            completeFinalTaskOutcome(task.id(), task.status(), task, result, accumulator);
        } else {
            LOGGER.debug("EdpaA2A gateway: non-terminal task event state={}", state);
        }
    }

    private static void handleMessageEvent(MessageEvent event, CompletableFuture<RemoteCallOutcome> result) {
        if (result.isDone() || event.getMessage() == null) {
            return;
        }
        Message message = event.getMessage();
        result.complete(new RemoteCallOutcome(message.taskId(), TaskState.TASK_STATE_COMPLETED, "COMPLETED",
                A2aPartContent.extract(message.parts()), null));
    }

    private static String resultCategory(TaskState state) {
        if (state == TaskState.TASK_STATE_COMPLETED) {
            return "COMPLETED";
        }
        // 中断态必须显式区分：INPUT_REQUIRED（等待用户输入）与 AUTH_REQUIRED（需要认证/授权）
        // 的 SDK 标志相同（isInterrupted()==true），不能用粗粒度 isInterrupted() 折叠——
        // AUTH_REQUIRED 走默认分支归为 REMOTE_AUTH_REQUIRED，绝不冒充「等待输入」
        if (state == TaskState.TASK_STATE_INPUT_REQUIRED) {
            return "INPUT_REQUIRED";
        }
        if (state == TaskState.TASK_STATE_FAILED) {
            return "REMOTE_BUSINESS_FAILURE";
        }
        return "REMOTE_" + state.name().replaceFirst("^TASK_STATE_", "");
    }

    /**
     * Decodes the structured failure descriptor carried by the status
     * message metadata (key {@code A2aErrorMetadata.KEY}), mirroring the
     * runtime's {@code RemoteInvocationBatchMapper.callbackOutcome}.
     *
     * @param status the terminal status (may be {@code null})
     * @return the failure descriptor, or empty when absent
     */
    private static Optional<AgentFailureDescriptor> failureDescriptor(TaskStatus status) {
        if (status == null || status.message() == null || status.message().metadata() == null) {
            return Optional.empty();
        }
        return A2aErrorMetadata.decode(status.message().metadata());
    }

    /**
     * Converges the terminal FAILED/COMPLETED outcome (LLD §5.1): COMPLETED
     * prefers the terminal task snapshot (classifier-filtered,
     * answer-envelope aware — the authoritative accumulated state), then
     * streamed EDPA_PROCESS content, then the status message; FAILED prefers
     * the status message, then streamed content, then the snapshot.
     *
     * <p>Package-private for test access.</p>
     *
     * @param taskId      the remote task id
     * @param status      the terminal status (carries state, message text and failure metadata)
     * @param task        the terminal task snapshot (may be {@code null})
     * @param result      the caller's result future
     * @param accumulator the streamed artifact accumulator
     */
    void completeFinalTaskOutcome(String taskId, TaskStatus status, Task task,
            CompletableFuture<RemoteCallOutcome> result, ArtifactTextAccumulator accumulator) {
        TaskState state = status.state();
        String statusText = status.message() == null ? "" : extractText(status.message().parts());
        String streamedText = accumulator.streamedText();
        String taskText = task == null ? "" : taskResult(task);
        String resultText;
        if (state == TaskState.TASK_STATE_COMPLETED) {
            // LLD §5.1 rule 3/4：终态 Task 快照（分类器过滤、answer 信封感知）> 流式 EDPA_PROCESS 内容 > status message
            resultText = !taskText.isBlank()
                    ? taskText
                    : (!streamedText.isBlank() ? streamedText : statusText);
        } else {
            // LLD §5.1 rule 2：FAILED 的 status message 优先于先前 artifact
            resultText = !statusText.isBlank()
                    ? statusText
                    : (!streamedText.isBlank() ? streamedText : taskText);
        }
        result.complete(new RemoteCallOutcome(taskId, state, resultCategory(state), resultText, null,
                failureDescriptor(status).orElse(null)));
    }

    /**
     * Extracts the terminal business text from a completed task snapshot,
     * skipping {@code agentEvent} artifacts and — per LLD §5.2 — any artifact
     * the classifier marks {@code FRONTEND_ONLY}. {@code answer} envelopes
     * carrying {@code intent_id} are preserved verbatim (LLD §5.1 rule 5).
     *
     * @param task the terminal task snapshot (may be {@code null})
     * @return the qualifying artifact text, or the extracted task result
     *         when no qualifying artifact is found
     */
    private String taskResult(Task task) {
        if (task.artifacts() != null) {
            for (Artifact artifact : task.artifacts()) {
                if (artifact.metadata() != null
                        && artifact.metadata().containsKey(RemoteAgentCaller.AGENT_EVENT_METADATA)) {
                    continue;
                }
                if (chunkClassifier.classify(artifact) == EdpaA2aChunkDisposition.FRONTEND_ONLY) {
                    continue;
                }
                // 读全 Part 内容（TextPart + DataPart，JSON 原样保留），而非仅 TextPart
                String raw = A2aPartContent.extract(artifact.parts());
                Optional<JsonNode> envelope = answerEnvelope(raw);
                if (envelope.isPresent() && envelope.get().has("intent_id")) {
                    return raw;
                }
            }
        }
        return A2aPartContent.extractTaskResult(task);
    }

    private static Optional<JsonNode> answerEnvelope(String raw) {
        try {
            JsonNode node = OBJECT_MAPPER.readTree(raw);
            return node.isObject() && "answer".equals(node.path("type").asText(""))
                    ? Optional.of(node)
                    : Optional.empty();
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }

    private static String extractText(List<Part<?>> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Part<?> p : parts) {
            if (p instanceof TextPart tp) {
                sb.append(tp.text());
            }
        }
        return sb.toString();
    }

    /**
     * Resolves the outbound {@code userid} from the ingress-captured upstream
     * headers map ({@code RemoteCall#metadata()} under key {@code headers}).
     * Lookup is case-insensitive; the wire name is always lowercase. No
     * fallback to the legacy {@code userId} metadata key (LLD §3.5).
     *
     * @param call the outbound remote call
     * @return the upstream user id, or empty when the source header is absent
     */
    Optional<String> resolveUserId(RemoteCall call) {
        String sourceHeader = properties.getUseridSourceHeader();
        if (sourceHeader == null || sourceHeader.isBlank()) {
            return Optional.empty();
        }
        Map<String, Object> metadata = call.metadata();
        if (metadata == null || !(metadata.get(METADATA_KEY_SOURCE_HEADERS) instanceof Map<?, ?> sourceHeaders)) {
            return Optional.empty();
        }
        String wanted = sourceHeader.trim().toLowerCase(Locale.ROOT);
        for (Map.Entry<?, ?> entry : sourceHeaders.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            if (wanted.equals(String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT))) {
                String value = String.valueOf(entry.getValue()).trim();
                return value.isEmpty() ? Optional.empty() : Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /**
     * Builds the per-call HTTP headers: static {@code token} plus per-call
     * {@code userid} (omitted when absent/blank). Package-private for test access.
     *
     * @param userId the upstream user id (may be {@code null})
     * @return a mutable map of header name to value
     */
    Map<String, String> buildHeaders(String userId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_TOKEN, properties.getToken());
        if (userId != null && !userId.isBlank()) {
            headers.put(HEADER_USER_ID, userId);
        }
        return headers;
    }

    /**
     * Builds an ephemeral {@link AgentCard} for the gateway route: no real card
     * is fetched, protocol binding is fixed to uppercase {@code JSONRPC}, and
     * streaming capability is enabled (LLD §3.3 rule 4).
     *
     * @param agentId    the agent identifier to route to
     * @param jsonRpcUrl the full JSON-RPC URL for the gateway route
     * @return an ephemeral {@link AgentCard}
     */
    AgentCard buildEphemeralCard(String agentId, String jsonRpcUrl) {
        if (ephemeralCardWarnedAgents.add(agentId)) {
            LOGGER.warn("EdpaA2A gateway using ephemeral AgentCard for agentId={} "
                    + "(protocol version pinned to CURRENT; card fetch skipped)", agentId);
        }
        return AgentCard.builder()
                .name(agentId)
                .description("A2A gateway route to " + agentId)
                .version("0.1.0")
                .url(jsonRpcUrl)
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .skills(List.of())
                .defaultInputModes(List.of())
                .defaultOutputModes(List.of())
                .supportedInterfaces(List.of(
                        new AgentInterface(PROTOCOL_BINDING_JSONRPC, jsonRpcUrl, null,
                                AgentInterface.CURRENT_PROTOCOL_VERSION)))
                .build();
    }

    private Client getOrCreateClient(AgentCard card) {
        return withApplicationClassLoader(() -> clientCache.computeIfAbsent(
                card.name(),
                k -> Client.builder(card)
                        .clientConfig(new ClientConfig.Builder().setStreaming(true).build())
                        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig(httpClient))
                        .build()));
    }

    /**
     * Releases cached {@link Client} instances on bean destruction.
     */
    @PreDestroy
    public void shutdown() {
        for (Client client : clientCache.values()) {
            try {
                client.close();
            } catch (IllegalStateException ex) {
                LOGGER.debug("EdpaA2A gateway: error closing cached client", ex);
            }
        }
        clientCache.clear();
    }

    private static boolean completeOnStreamEnd(String agentId, CompletableFuture<RemoteCallOutcome> result,
            Throwable error) {
        if (result.isDone()) {
            return false;
        }
        Throwable failure = error == null
                ? new IllegalStateException(
                        "EdpaA2A gateway call for agentId=" + agentId
                                + " closed the stream before a terminal event", null)
                : error;
        return result.completeExceptionally(failure);
    }

    private static <T> T withApplicationClassLoader(Supplier<T> action) {
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        ClassLoader appCl = EdpaA2aGatewayRemoteAgentCaller.class.getClassLoader();
        if (appCl == null || original == appCl) {
            return action.get();
        }
        try {
            thread.setContextClassLoader(appCl);
            return action.get();
        } finally {
            thread.setContextClassLoader(original);
        }
    }
}
