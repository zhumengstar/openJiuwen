/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 取消信号只在本轮正常收尾时补发，且不覆盖本轮已经给出的其他结局。
 *
 * @since 0.1.2
 */
class GuardrailCancelSignalTest {
    @Test
    void aStreamThatEndsNormallyGetsTheCancelChunkBeforeCompletion() {
        List<String> events = new ArrayList<>();
        QueryStreamObserver observer = GuardrailCancelSignal.onStream(recording(events));

        observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("payload", "已取消本次任务。")));
        observer.onComplete();

        assertThat(events).containsExactly("chunk", "cancel", "complete");
    }

    @Test
    void aStreamThatSuspendsAgainIsNotCancelled() {
        // 同一轮还有别的待确认调用时，本轮以挂起结束，Task 要等用户继续确认，不能被取消覆盖。
        List<String> events = new ArrayList<>();
        QueryStreamObserver observer = GuardrailCancelSignal.onStream(recording(events));

        observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("message", "confirm")));
        observer.onComplete();

        assertThat(events).containsExactly("interrupt", "complete");
    }

    @Test
    void aStreamThatFailsIsNotCancelled() {
        List<String> events = new ArrayList<>();
        QueryStreamObserver observer = GuardrailCancelSignal.onStream(recording(events));

        observer.onNext(new QueryChunk(QueryChunk.TYPE_ERROR, Map.of("message", "boom")));
        observer.onError(new IllegalStateException("boom"));

        assertThat(events).containsExactly("error", "onError");
    }

    @Test
    void aQueryThatEndsNormallyCarriesTheCancelKeyAndKeepsItsAnswer() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content", "已取消本次任务。");

        QueryResponse response = GuardrailCancelSignal.onQuery(new QueryResponse(result, "conv-1"));

        assertThat(response.getResult()).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsKey("_cancel").containsEntry("content", "已取消本次任务。");
    }

    @Test
    void aQueryThatSuspendsAgainIsNotCancelled() {
        Map<String, Object> result = Map.of("role", "assistant", "_interrupt", Map.of("message", "confirm"));

        QueryResponse response = GuardrailCancelSignal.onQuery(new QueryResponse(result, "conv-2"));

        assertThat(response.getResult()).asInstanceOf(InstanceOfAssertFactories.MAP)
                .doesNotContainKey("_cancel");
    }

    private static QueryStreamObserver recording(List<String> events) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                events.add(chunk.getType());
            }

            @Override
            public void onError(Throwable error) {
                events.add("onError");
            }

            @Override
            public void onComplete() {
                events.add("complete");
            }
        };
    }
}
