/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests the shared Versatile result normalization directly.
 *
 * @since 2026-10-26
 */
class VersatileQueryResultsTest {
    private static final Logger LOG = LoggerFactory.getLogger(VersatileQueryResultsTest.class);

    @Test
    void resolveUsesAnswerEnvelopeAndKeepsIntentId() {
        Map<String, Object> result = VersatileQueryResults.resolve(request(), List.of(
                new QueryChunk(QueryChunk.TYPE_CHUNK, "thinking"),
                new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "answer", "output", "final", "intent_id", "i1"))),
                LOG, "test query");

        assertThat(result).isEqualTo(Map.of("role", "assistant", "content", "final", "intent_id", "i1"));
    }

    @Test
    void resolveTurnsDelegateInterruptIntoEnrichedInterruptResult() {
        ServeRequest request = request();
        request.setStream(false);
        Map<String, Object> delegate = Map.of("responseContent", "",
                "context", Map.of("_interrupt_kind", "a2a_delegate"));

        Map<String, Object> result = VersatileQueryResults.resolve(request,
                List.of(new QueryChunk(QueryChunk.TYPE_INTERRUPT, delegate)), LOG, "test query");

        assertThat(result.get("content")).isEqualTo("");
        Map<?, ?> interrupt = (Map<?, ?>) result.get("_interrupt");
        assertThat(interrupt.get("message")).isEqualTo(request.lastUserQuery());
        assertThat(interrupt.get("_stream_mode")).isEqualTo("");
    }

    @Test
    void resolvePlainInterruptFallsBackToDefaultMessage() {
        Map<String, Object> result = VersatileQueryResults.resolve(request(),
                List.of(new QueryChunk(QueryChunk.TYPE_INTERRUPT, "not-a-map")), LOG, "test query");

        assertThat(result).isEqualTo(Map.of("role", "assistant", "content", "Remote agent requires input"));
    }

    @Test
    void resolveThrowsOnErrorChunk() {
        assertThatThrownBy(() -> VersatileQueryResults.resolve(request(),
                List.of(new QueryChunk(QueryChunk.TYPE_ERROR, "boom")), LOG, "test query"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
    }

    @Test
    void completeStreamRoutesErrorTerminalToOnError() {
        RecordingObserver observer = new RecordingObserver();

        VersatileQueryResults.completeStream(request(), observer,
                List.of(new QueryChunk(QueryChunk.TYPE_ERROR, "boom")), LOG, "test streamQuery");

        assertThat(observer.isCompleted).isFalse();
        assertThat(observer.error).isInstanceOf(IllegalStateException.class).hasMessage("boom");
    }

    @Test
    void completeStreamCompletesOnEmptyFinalEvents() {
        RecordingObserver observer = new RecordingObserver();

        VersatileQueryResults.completeStream(request(), observer, List.of(), LOG, "test streamQuery");

        assertThat(observer.isCompleted).isTrue();
        assertThat(observer.error).isNull();
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        return request;
    }

    private static final class RecordingObserver implements QueryStreamObserver {
        private final List<QueryChunk> chunks = new ArrayList<>();
        private Throwable error;
        private boolean isCompleted;

        @Override
        public void onNext(QueryChunk chunk) {
            chunks.add(chunk);
        }

        @Override
        public void onError(Throwable error) {
            this.error = error;
        }

        @Override
        public void onComplete() {
            this.isCompleted = true;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    }
}
