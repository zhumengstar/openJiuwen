/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Waits for blocking tool work while polling a cancellation flag.
 *
 * <p>Shell commands and orchestration runs block the tool thread until they finish or time out, so a
 * user cancel only takes effect after that and the session stays busy meanwhile. The work runs on a
 * dedicated daemon thread; the caller polls {@code isCancelled} and returns as soon as it flips. The
 * abandoned work keeps running until its own timeout; its result is discarded.</p>
 *
 * @since 0.1.3
 */
public final class CancellableCall {
    private static final System.Logger LOG = System.getLogger(CancellableCall.class.getName());

    /** Unbounded like a cached pool: each blocking call needs its own thread, idle ones exit after 60 s. */
    private static final ExecutorService WORKERS = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = Executors.defaultThreadFactory().newThread(runnable);
                thread.setName("cancellable-tool-call");
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((ignored, failure) ->
                        LOG.log(System.Logger.Level.ERROR, "cancellable tool call thread failed", failure));
                return thread;
            });

    private CancellableCall() {
    }

    /**
     * Runs the work and waits for it unless cancelled.
     *
     * @param work blocking work (must not return null)
     * @param isCancelled cancellation flag, polled on the calling thread
     * @param poll polling interval
     * @param <T> result type
     * @return the result; empty when cancelled first or the waiting thread was interrupted (an interrupt
     *         is a cancel too: the flag is not set again, the caller returns its cancelled result)
     */
    public static <T> Optional<T> await(final Supplier<T> work, final BooleanSupplier isCancelled,
            final Duration poll) {
        Objects.requireNonNull(work, "work");
        CompletableFuture<T> future = CompletableFuture.supplyAsync(work, WORKERS);
        long pollMillis = Math.max(1L, poll.toMillis());
        while (true) {
            try {
                return Optional.of(future.get(pollMillis, TimeUnit.MILLISECONDS));
            } catch (TimeoutException ex) {
                if (isCancelled.getAsBoolean()) {
                    return Optional.empty();
                }
            } catch (InterruptedException ex) {
                // an interrupt is a cancel: answer as cancelled instead of setting the flag again
                return Optional.empty();
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(cause);
            }
        }
    }
}
