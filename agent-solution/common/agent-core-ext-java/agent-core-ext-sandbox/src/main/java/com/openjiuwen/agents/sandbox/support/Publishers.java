/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.support;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.function.Consumer;

/**
 * Small cold {@link Flow.Publisher} helpers. Every subscription replays the source independently.
 *
 * @since 0.1.3
 */
public final class Publishers {
    private Publishers() {
    }

    /**
     * Publishes the items of a future list, or its failure.
     *
     * @param items future items
     * @param <T> item type
     * @return publisher
     */
    public static <T> Flow.Publisher<T> fromFuture(CompletableFuture<List<T>> items) {
        return subscriber -> {
            SubmissionPublisher<T> target = new SubmissionPublisher<>();
            target.subscribe(subscriber);
            items.whenComplete((values, error) -> {
                if (error != null) {
                    target.closeExceptionally(unwrap(error));
                    return;
                }
                values.forEach(target::submit);
                target.close();
            });
        };
    }

    /**
     * Publishes a fixed list of items.
     *
     * @param items items to publish
     * @param <T> item type
     * @return publisher
     */
    public static <T> Flow.Publisher<T> fromList(List<T> items) {
        return fromFuture(CompletableFuture.completedFuture(items));
    }

    /**
     * Publishes only a failure.
     *
     * @param error failure delivered through {@code onError}
     * @param <T> item type
     * @return publisher
     */
    public static <T> Flow.Publisher<T> failed(Throwable error) {
        return fromFuture(CompletableFuture.failedFuture(error));
    }

    /**
     * Runs a producer on the module executor once a subscriber arrives. A producer failure is delivered
     * through {@code onError}; returning normally completes the stream.
     *
     * @param producer producer that emits items and checks for cancellation
     * @param <T> item type
     * @return publisher
     */
    public static <T> Flow.Publisher<T> emit(Consumer<Emitter<T>> producer) {
        return subscriber -> {
            SubmissionPublisher<T> target = new SubmissionPublisher<>();
            target.subscribe(subscriber);
            CompletableFuture.runAsync(() -> producer.accept(new Emitter<>(target)), SandboxExecutors.io())
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            target.closeExceptionally(unwrap(error));
                        } else {
                            target.close();
                        }
                    });
        };
    }

    /**
     * Collects every item of a publisher.
     *
     * @param source publisher to drain
     * @param <T> item type
     * @return future completed with all items, or exceptionally with the stream failure
     */
    public static <T> CompletableFuture<List<T>> collect(Flow.Publisher<T> source) {
        CompletableFuture<List<T>> result = new CompletableFuture<>();
        List<T> items = Collections.synchronizedList(new ArrayList<>());
        source.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(T item) {
                items.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
                result.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                result.complete(List.copyOf(items));
            }
        });
        return result;
    }

    /**
     * Strips {@link CompletionException} wrappers.
     *
     * @param error possibly wrapped failure
     * @return the original failure
     */
    public static Throwable unwrap(Throwable error) {
        Throwable cursor = error;
        while (cursor instanceof CompletionException && cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor;
    }

    /**
     * Push side of {@link #emit(Consumer)}.
     *
     * @param <T> item type
     * @since 0.1.3
     */
    public static final class Emitter<T extends Object> {
        private final SubmissionPublisher<T> target;

        private Emitter(SubmissionPublisher<T> target) {
            this.target = target;
        }

        /**
         * Emits one item, blocking while the subscriber buffer is full.
         *
         * @param item item to emit
         * @return {@code false} when the subscriber has cancelled and production should stop
         */
        public boolean emit(T item) {
            if (isCancelled()) {
                return false;
            }
            target.submit(item);
            return true;
        }

        /**
         * Reports whether the subscriber has cancelled.
         *
         * @return {@code true} when nobody listens any more
         */
        public boolean isCancelled() {
            return target.isClosed() || target.getNumberOfSubscribers() == 0;
        }
    }
}
