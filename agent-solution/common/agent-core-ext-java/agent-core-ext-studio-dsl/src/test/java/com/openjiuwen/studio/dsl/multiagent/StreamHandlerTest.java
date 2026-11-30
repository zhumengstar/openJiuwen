/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L2 §7.4 {@code StreamHandlerTest} — frame pass-through, end-frame termination, timeout error,
 * cancel cleanup.
 *
 * @since 0.1.1
 */
class StreamHandlerTest {
    @Test
    void framesPassThroughInOrder() {
        StreamHandler handler = new StreamHandler();
        handler.onStream("frame-1");
        handler.onStream("frame-2");
        handler.onStream(StreamHandler.STREAM_END_FRAME);

        Iterator<Object> output = handler.streamOutput();
        assertThat(output.next()).isEqualTo("frame-1");
        assertThat(output.next()).isEqualTo("frame-2");
        assertThat(output.hasNext()).isFalse();
        assertThat(handler.isRunning()).isFalse();
    }

    @Test
    void endFrameTerminatesWithoutYielding() {
        StreamHandler handler = new StreamHandler();
        handler.onStream(StreamHandler.STREAM_END_FRAME);
        handler.onStream("after-end");

        Iterator<Object> output = handler.streamOutput();
        assertThat(output.hasNext()).isFalse();
        assertThat(output.hasNext()).isFalse();
    }

    @Test
    void timeoutRaisesStreamFrameTimeout() {
        StreamHandler handler = new StreamHandler(1);
        Iterator<Object> output = handler.streamOutput();

        assertThatThrownBy(output::hasNext)
                .isInstanceOf(BaseError.class)
                .satisfies(e -> assertThat(asBaseError(e).getParams().get("reason_code"))
                        .isEqualTo(MultiAgentReasonCode.STREAM_FRAME_TIMEOUT.name()));
    }

    @Test
    void stopWakesBlockedConsumerAndStopsStream() throws Exception {
        StreamHandler handler = new StreamHandler(60);
        CountDownLatch consumerBlocked = new CountDownLatch(1);
        AtomicReference<Boolean> ended = new AtomicReference<>();
        ExecutorService consumerPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            consumerPool.submit(() -> {
                Iterator<Object> output = handler.streamOutput();
                consumerBlocked.countDown();
                ended.set(output.hasNext());
            });

            assertThat(consumerBlocked.await(5, TimeUnit.SECONDS)).isTrue();
            // Give the consumer a moment to enter the blocking poll, then abort the stream.
            Thread.sleep(100);
            handler.stop();

            consumerPool.shutdown();
            assertThat(consumerPool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            consumerPool.shutdownNow();
        }
        assertThat(ended.get()).isFalse();
        assertThat(handler.isRunning()).isFalse();
    }

    @Test
    void framesDroppedAfterStop() {
        StreamHandler handler = new StreamHandler();
        handler.stop();
        assertThat(handler.isRunning()).isFalse();
        handler.onStream("late");
        Iterator<Object> output = handler.streamOutput();
        assertThat(output.hasNext()).isFalse();
    }

    @Test
    void defaultTimeoutConstantMatchesPython() {
        assertThat(StreamHandler.STREAM_END_FRAME).isEqualTo("end_of_stream_frame");
        assertThat(StreamHandler.DEFAULT_STREAM_FRAME_TIMEOUT).isEqualTo(300);
    }

    @Test
    void listFramesCarriedThrough() {
        StreamHandler handler = new StreamHandler();
        handler.onStream(List.of("a", "b"));
        handler.onStream(StreamHandler.STREAM_END_FRAME);
        Iterator<Object> output = handler.streamOutput();
        assertThat(output.next()).isEqualTo(List.of("a", "b"));
        assertThat(output.hasNext()).isFalse();
    }

    private static BaseError asBaseError(Throwable error) {
        if (error instanceof BaseError baseError) {
            return baseError;
        }
        throw new AssertionError("异常不是 BaseError: " + error);
    }
}
