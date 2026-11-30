/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.prompt.DefaultIntentPrompt;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.kvcache.AgentHint;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Normalizes only a request-local candidate judgment before the loop commits model output. */
final class IntentSelectionModelBridge extends Model {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Model delegate;

    IntentSelectionModelBridge(Model delegate) {
        super(delegate);
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /** Typed marker stays inside the extension and is replaced before calling the model. */
    static final class SelectionMessage extends SystemMessage {
        private final String confirmationId;

        SelectionMessage(String confirmationId) {
            super(DefaultIntentPrompt.SELECTION_INSTRUCTIONS);
            this.confirmationId = confirmationId;
        }
    }

    private record Request(List<BaseMessage> messages, String confirmationId) {
        static Request prepare(List<BaseMessage> raw) {
            if (raw == null) {
                return new Request(null, null);
            }
            List<BaseMessage> messages = raw;
            List<BaseMessage> prepared = new ArrayList<>();
            String confirmation = null;
            for (BaseMessage message : messages) {
                if (message instanceof SelectionMessage selection) {
                    if (confirmation != null) {
                        throw new IllegalArgumentException("multiple intent selection directives");
                    }
                    confirmation = selection.confirmationId;
                    prepared.add(new SystemMessage(selection.getContentAsString()));
                } else {
                    prepared.add(message);
                }
            }
            if (confirmation == null) {
                return new Request(raw, null);
            }
            return new Request(prepared, confirmation);
        }
    }

    @Override
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
        Request request = Request.prepare(messages);
        CompletionStage<AssistantMessage> response = delegate.invoke(request.messages(), options);
        return request.confirmationId() == null
                ? response
                : response.thenApply(value -> normalize(value, request.confirmationId()));
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
        Request request = Request.prepare(messages);
        Iterator<AssistantMessageChunk> stream = delegate.stream(request.messages(), options);
        if (request.confirmationId() == null) {
            return stream;
        }
        AssistantMessageChunk merged = Mono.fromCallable(() -> {
            AssistantMessageChunk value = AssistantMessageChunk.builder().content("").build();
            try (AutoCloseable resource = stream instanceof AutoCloseable closeable ? closeable : () -> {
            }) {
                while (stream != null && stream.hasNext()) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new CancellationException("intent selection cancelled");
                    }
                    AssistantMessageChunk chunk = stream.next();
                    if (chunk != null) {
                        value = value.merge(chunk);
                    }
                }
            }
            return value;
        }).block();
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("intent selection cancelled");
        }
        return List.of(asChunk(normalize(merged, request.confirmationId()))).iterator();
    }

    @Override
    public Mono<AssistantMessage> invokeAsync(List<BaseMessage> messages, ModelInvokeOptions options) {
        return Mono.defer(() -> {
            Request request = Request.prepare(messages);
            Mono<AssistantMessage> response = delegate.invokeAsync(request.messages(), options);
            return request.confirmationId() == null
                    ? response
                    : response.defaultIfEmpty(new AssistantMessage(""))
                            .map(value -> normalize(value, request.confirmationId()));
        });
    }

    @Override
    public Flux<AssistantMessageChunk> streamAsync(List<BaseMessage> messages, ModelInvokeOptions options) {
        return Flux.defer(() -> {
            Request request = Request.prepare(messages);
            Flux<AssistantMessageChunk> stream = delegate.streamAsync(request.messages(), options);
            return request.confirmationId() == null
                    ? stream
                    : stream.reduce(AssistantMessageChunk.builder().content("").build(), AssistantMessageChunk::merge)
                            .map(value -> asChunk(normalize(value, request.confirmationId()))).flux();
        });
    }

    private static AssistantMessage normalize(AssistantMessage response, String confirmationId) {
        List<ToolCall> calls = response == null || response.getToolCalls() == null
                ? List.of()
                : response.getToolCalls();
        // An explicit stale association is not ordinary model uncertainty, even in a mixed batch.
        for (ToolCall call : calls) {
            validateAssociation(call, confirmationId);
        }
        boolean singleIntent = calls.size() == 1 && calls.get(0) != null
                && IntentRoutingRail.TOOL_NAME.equals(calls.get(0).getName()) && calls.get(0).getId() != null
                && !calls.get(0).getId().isBlank();
        ToolCall call = singleIntent
                ? calls.get(0)
                : ToolCall.builder().id("intent-confirm-" + UUID.randomUUID()).name(IntentRoutingRail.TOOL_NAME)
                        .type("function")
                        .arguments(JSON.createObjectNode()
                                .set("unable", JSON.createObjectNode().put("confirmationId", confirmationId))
                                .toString())
                        .build();
        return AssistantMessage.builder().content("").toolCalls(List.of(call)).finishReason("tool_calls")
                .usageMetadata(response == null ? null : response.getUsageMetadata()).build();
    }

    private static void validateAssociation(ToolCall call, String confirmationId) {
        if (call == null || call.getArguments() == null) {
            return;
        }
        JsonNode arguments;
        try {
            arguments = JSON.readTree(call.getArguments());
        } catch (JsonProcessingException exception) {
            return;
        }
        if (arguments == null) {
            return;
        }
        for (String key : List.of("selection", "unable")) {
            JsonNode value = arguments.path(key).get("confirmationId");
            if (value != null && (!value.isTextual() || !confirmationId.equals(value.textValue()))) {
                throw new IllegalArgumentException("intent selection confirmationId is invalid");
            }
        }
    }

    private static AssistantMessageChunk asChunk(AssistantMessage message) {
        return AssistantMessageChunk.builder().role("assistant").content(message.getContent())
                .toolCalls(message.getToolCalls()).finishReason(message.getFinishReason())
                .usageMetadata(message.getUsageMetadata()).build();
    }

    @Override
    public ModelClientConfig getModelClientConfig() {
        return delegate.getModelClientConfig();
    }

    @Override
    public ModelRequestConfig getModelConfig() {
        return delegate.getModelConfig();
    }

    @Override
    public boolean supportsKvCacheAffinity() {
        return delegate.supportsKvCacheAffinity();
    }

    @Override
    public Map<String, Object> buildKvCacheAffinityInvokeKwargs(String sessionId, String parentSessionId) {
        return delegate.buildKvCacheAffinityInvokeKwargs(sessionId, parentSessionId);
    }

    @Override
    public CompletableFuture<Boolean> evictKvc(String sessionId, String parentSessionId, AgentHint.KvCacheRange range) {
        return delegate.evictKvc(sessionId, parentSessionId, range);
    }

    @Override
    public CompletableFuture<Boolean> offloadKvc(String sessionId, String parentSessionId) {
        return delegate.offloadKvc(sessionId, parentSessionId);
    }

    @Override
    public CompletableFuture<Boolean> prefetchKvc(String sessionId, String parentSessionId) {
        return delegate.prefetchKvc(sessionId, parentSessionId);
    }
}
