/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.memory.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.memory.MemoryStoreMemoryProvider;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Regression tests for MemoryLifecycleAgentHandler (copied from
 * personal-assistant-deepagent-demo, PR 843).
 *
 * @since 0.1.2
 */
class MemoryLifecycleAgentHandlerTest {
    @Test
    void streamAnswerNestedInPayloadIsWrittenToMemory() {
        RecordingProvider provider = new RecordingProvider();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(
                new StreamingHandler(List.of(chunk("llm_output", Map.of("content", "Assistant ")),
                        chunk("llm_output", Map.of("content", "answer")))),
                provider);

        handler.streamQuery(request(), new NoopObserver());

        assertThat(provider.answer).isEqualTo("Assistant answer");
    }

    @Test
    void finalAnswerReplacesDeltasWithoutDuplicatingText() {
        RecordingProvider provider = new RecordingProvider();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(
                new StreamingHandler(List.of(chunk("llm_output", Map.of("content", "Assistant answer")),
                        chunk("answer", Map.of("output", Map.of("output", "Assistant answer"))))),
                provider);

        handler.streamQuery(request(), new NoopObserver());

        assertThat(provider.answer).isEqualTo("Assistant answer");
    }

    @Test
    void finalAnswerWithoutDeltasIsWrittenToMemory() {
        RecordingProvider provider = new RecordingProvider();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(
                new StreamingHandler(List.of(chunk("answer", Map.of("output", Map.of("output", "Assistant answer"))))),
                provider);

        handler.streamQuery(request(), new NoopObserver());

        assertThat(provider.answer).isEqualTo("Assistant answer");
    }

    @Test
    void flatContentStillWorksAndControlEventsAreNotStoredAsAnswers() {
        RecordingProvider provider = new RecordingProvider();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(new StreamingHandler(
                List.of(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("content", "Assistant answer")),
                        new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("content", "Question")),
                        new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("content", "Failure")))),
                provider);

        handler.streamQuery(request(), new NoopObserver());

        assertThat(provider.answer).isEqualTo("Assistant answer");
    }

    @Test
    void memoryEnrichmentPreservesRequestedModel() {
        RecordingHandler delegate = new RecordingHandler();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(delegate, new RecordingProvider());

        ServeRequest request = request();
        request.setModelName("requested-model");
        handler.query(request);

        assertThat(delegate.modelName).isEqualTo("requested-model");
        assertThat(request.lastUserQuery()).isEqualTo("Hello");
        assertThat(delegate.received.lastUserQuery()).contains("User likes tea", "Hello");
    }

    @Test
    void streamingMemoryEnrichmentPreservesRequestedModel() {
        RecordingHandler delegate = new RecordingHandler();
        MemoryLifecycleAgentHandler handler = new MemoryLifecycleAgentHandler(delegate, new RecordingProvider());
        ServeRequest request = request();
        request.setModelName("requested-model");

        handler.streamQuery(request, new NoopObserver());

        assertThat(delegate.modelName).isEqualTo("requested-model");
        assertThat(request.lastUserQuery()).isEqualTo("Hello");
    }

    private static QueryChunk chunk(String type, Object payload) {
        return new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", type, "index", 0, "payload", payload));
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "Hello")));
        return request;
    }

    private static final class RecordingProvider extends MemoryStoreMemoryProvider {
        private String answer;

        private RecordingProvider() {
            super(null, null);
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public CompletableFuture<String> prefetch(String query, Map<String, Object> scope) {
            return CompletableFuture.completedFuture("User likes tea");
        }

        @Override
        public CompletableFuture<Void> syncTurn(String query, String response, Map<String, Object> scope) {
            answer = response;
            return CompletableFuture.completedFuture(null);
        }
    }

    private static final class RecordingHandler implements AgentHandler {
        private String modelName;
        private ServeRequest received;

        @Override
        public QueryResponse query(ServeRequest request) {
            modelName = request.getModelName();
            received = request;
            return new QueryResponse("ok", request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            modelName = request.getModelName();
            observer.onComplete();
        }
    }

    private static final class StreamingHandler implements AgentHandler {
        private final List<QueryChunk> chunks;

        private StreamingHandler(List<QueryChunk> chunks) {
            this.chunks = chunks;
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse("ok", request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            chunks.forEach(observer::onNext);
            observer.onComplete();
        }
    }

    private static final class NoopObserver implements QueryStreamObserver {
        @Override
        public void onNext(QueryChunk chunk) {
        }

        @Override
        public void onError(Throwable error) {
            throw new AssertionError(error);
        }

        @Override
        public void onComplete() {
        }
    }
}
