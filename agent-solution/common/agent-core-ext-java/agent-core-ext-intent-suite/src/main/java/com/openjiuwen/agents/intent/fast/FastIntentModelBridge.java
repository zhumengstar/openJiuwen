/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.kvcache.AgentHint;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Decorates the original model instance; only a typed request-local directive bypasses it.
 *
 * @since 0.1.1
 */
public final class FastIntentModelBridge extends Model {
    private final Model delegate;

    public FastIntentModelBridge(Model delegate) {
        super(delegate);
        if (delegate instanceof FastIntentModelBridge) {
            throw new IllegalArgumentException("Fast intent bridges must not be nested");
        }
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    public Model delegate() {
        return delegate;
    }

    private static boolean hasDirective(Object messages) {
        return messages instanceof List<?> list && list.stream().anyMatch(FastIntentDirectiveMessage.class::isInstance);
    }

    private static FastIntentDirective consume(Object messages) {
        if (!(messages instanceof List<?> list)) {
            throw new IllegalStateException("FAST_INTENT_INPUT_INVALID");
        }
        List<?> directives = list.stream().filter(FastIntentDirectiveMessage.class::isInstance).toList();
        if (directives.size() != 1) {
            throw new IllegalStateException("FAST_INTENT_DIRECTIVE_CONFLICT");
        }
        if (!(directives.get(0) instanceof FastIntentDirectiveMessage message)) {
            throw new IllegalStateException("FAST_INTENT_INPUT_INVALID");
        }
        try {
            list.remove(message);
        } catch (UnsupportedOperationException exception) {
            throw new IllegalStateException("FAST_INTENT_MESSAGES_NOT_MUTABLE", exception);
        }
        return message.directive();
    }

    @Override
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
        if (!hasDirective(messages)) {
            return delegate.invoke(messages, options);
        }
        try {
            return CompletableFuture.completedFuture(FastIntentToolCallFactory.create(consume(messages)));
        } catch (JsonProcessingException exception) {
            return CompletableFuture.failedFuture(exception);
        }
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
        if (!hasDirective(messages)) {
            return delegate.stream(messages, options);
        }
        AssistantMessage message;
        try {
            message = FastIntentToolCallFactory.create(consume(messages));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("FAST_INTENT_SERIALIZATION_FAILED", exception);
        }
        return List.of(AssistantMessageChunk.builder().role("assistant").content(message.getContent())
                .toolCalls(message.getToolCalls()).metadata(message.getMetadata())
                .finishReason(message.getFinishReason()).build()).iterator();
    }

    @Override
    public Mono<AssistantMessage> invokeAsync(List<BaseMessage> messages, ModelInvokeOptions options) {
        if (!hasDirective(messages)) {
            return delegate.invokeAsync(messages, options);
        }
        try {
            return Mono.just(FastIntentToolCallFactory.create(consume(messages)));
        } catch (JsonProcessingException | IllegalStateException | UnsupportedOperationException exception) {
            return Mono.error(exception);
        }
    }

    @Override
    public Flux<AssistantMessageChunk> streamAsync(List<BaseMessage> messages, ModelInvokeOptions options) {
        if (!hasDirective(messages)) {
            return delegate.streamAsync(messages, options);
        }
        try {
            AssistantMessage message = FastIntentToolCallFactory.create(consume(messages));
            return Flux.just(AssistantMessageChunk.builder().role("assistant").content(message.getContent())
                    .toolCalls(message.getToolCalls()).metadata(message.getMetadata())
                    .finishReason(message.getFinishReason()).build());
        } catch (JsonProcessingException | IllegalStateException | UnsupportedOperationException exception) {
            return Flux.error(exception);
        }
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
