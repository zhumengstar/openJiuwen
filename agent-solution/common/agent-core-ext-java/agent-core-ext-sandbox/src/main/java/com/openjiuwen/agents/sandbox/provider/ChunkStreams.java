/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.spi.OutputChunk;
import com.openjiuwen.agents.sandbox.support.Publishers;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Translates connector output chunks into core stream results while honoring downstream cancellation.
 *
 * @since 0.1.3
 */
final class ChunkStreams {
    private ChunkStreams() {
    }

    /**
     * Drains a chunk publisher on the calling thread and emits translated results. Stops and cancels the source
     * as soon as the downstream subscriber cancels.
     *
     * @param source connector chunks
     * @param emitter downstream emitter
     * @param sink result factory
     * @param <T> result type
     */
    static <T> void pump(Flow.Publisher<OutputChunk> source, Publishers.Emitter<T> emitter, Sink<T> sink) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        source.subscribe(new Translator<>(emitter, sink, done));
        done.join();
    }

    /**
     * Factory of stream results.
     *
     * @param <T> result type
     */
    interface Sink<T extends Object> {
        /**
         * Builds a result carrying one piece of output.
         *
         * @param text output text
         * @param type {@code stdout} or {@code stderr}
         * @param chunkIndex index of this output chunk
         * @return result
         */
        T output(String text, String type, int chunkIndex);

        /**
         * Builds the final result of a process that ran to an exit code.
         *
         * @param exitCode process exit code
         * @param chunkIndex index following the last output chunk
         * @return result
         */
        T finish(int exitCode, int chunkIndex);

        /**
         * Builds the final result of a process that could not run or whose stream failed.
         *
         * @param reason failure description
         * @param chunkIndex index following the last output chunk
         * @return result
         */
        T error(String reason, int chunkIndex);
    }

    private static final class Translator<T extends Object> implements Flow.Subscriber<OutputChunk> {
        private final Publishers.Emitter<T> emitter;

        private final Sink<T> sink;

        private final CompletableFuture<Void> done;

        private final AtomicInteger chunkIndex = new AtomicInteger();

        private final AtomicBoolean isTerminated = new AtomicBoolean();

        private volatile Flow.Subscription subscription;

        Translator(Publishers.Emitter<T> emitter, Sink<T> sink, CompletableFuture<Void> done) {
            this.emitter = emitter;
            this.sink = sink;
            this.done = done;
        }

        @Override
        public void onSubscribe(Flow.Subscription newSubscription) {
            subscription = newSubscription;
            newSubscription.request(1);
        }

        @Override
        public void onNext(OutputChunk chunk) {
            Optional<T> item = isTerminated.get() ? Optional.empty() : translate(chunk);
            if (item.isPresent() && !emitter.emit(item.get())) {
                subscription.cancel();
                done.complete(null);
                return;
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable throwable) {
            if (isTerminated.compareAndSet(false, true)) {
                emitter.emit(sink.error(ResultMapper.describe(throwable), chunkIndex.get()));
            }
            done.complete(null);
        }

        @Override
        public void onComplete() {
            if (isTerminated.compareAndSet(false, true)) {
                emitter.emit(sink.error("output stream ended without a completion event", chunkIndex.get()));
            }
            done.complete(null);
        }

        private Optional<T> translate(OutputChunk chunk) {
            switch (chunk.kind()) {
                case STDOUT:
                case RESULT:
                    return output(chunk.text(), "stdout");
                case STDERR:
                    return output(chunk.text(), "stderr");
                case ERROR:
                    isTerminated.set(true);
                    return Optional.of(chunk.exitCode() == null ? sink.error(chunk.text(), chunkIndex.get())
                            : sink.finish(chunk.exitCode(), chunkIndex.get()));
                case COMPLETE:
                    isTerminated.set(true);
                    return Optional.of(sink.finish(chunk.exitCode() == null ? 0 : chunk.exitCode(),
                            chunkIndex.get()));
                default:
                    return Optional.empty();
            }
        }

        private Optional<T> output(String text, String type) {
            return text.isEmpty() ? Optional.empty()
                    : Optional.of(sink.output(text, type, chunkIndex.getAndIncrement()));
        }
    }
}
