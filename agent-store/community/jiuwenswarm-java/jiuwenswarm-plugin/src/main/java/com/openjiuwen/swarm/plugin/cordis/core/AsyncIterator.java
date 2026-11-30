package com.openjiuwen.swarm.plugin.cordis.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * TS {@code async function*} / {@code for await...of} on JDK 17 (no virtual
 * threads — SKILL §4.3.1). Producer pushes {@link Result} items onto a
 * queue; consumer pulls via {@link #next()} returning a {@link CompletableFuture}
 * that completes when the next item is available.
 *
 * <p><b>Mid-iteration cancellation (the critical §4.3.1 case):</b> an
 * {@code aborted} future threads through every {@code await} the producer
 * does — call {@link #abort(Throwable)} to short-circuit the producer.
 */
public final class AsyncIterator<T> {

    /**
     * Sentinel marking end-of-iteration.
     */
    private static final Object END = new Object();
    private final LinkedBlockingQueue<Object> pending = new LinkedBlockingQueue<>();
    private final CompletableFuture<Void> aborted = new CompletableFuture<>();
    private CompletableFuture<Result<T>> pendingNext;
    /**
     * Pull-model stop flag (TS: the consumer stops calling next(), which
     * freezes the producer at its current yield). {@link #close()} sets it;
     * a producer hooking {@link #onPull(Runnable)} checks {@link #isClosed()}
     * to stop scheduling further steps.
     */
    private volatile boolean closed;
    private volatile boolean doneSignaled;
    private volatile Runnable pullListener;

    /**
     * Push a value to the consumer; returns immediately.
     */
    public void yield(T value) {
        pending.offer(value);
        drainIfWaiting();
    }

    /**
     * Signal end of iteration.
     */
    public void done() {
        doneSignaled = true;
        pending.offer(END);
        drainIfWaiting();
    }

    /**
     * Abort the producer (mid-iteration cancellation).
     */
    public void abort(Throwable reason) {
        aborted.completeExceptionally(reason);
        if (pendingNext != null) {
            // unblock a pending next() — it'll see aborted
            pending.offer(END);
            drainIfWaiting();
        }
    }

    public CompletableFuture<Void> aborted() {
        return aborted;
    }

    /**
     * Freeze the producer (TS: the consumer stops pulling). Idempotent.
     */
    public void close() {
        closed = true;
        // Wake nothing: a pending next() stays pending and is completed by the
        // producer's final yield or by the drain's stop check — mirroring the TS
        // pull model where the consumer's loop exits via its epoch check.
        drainIfWaiting();
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Register a hook invoked every time the consumer requests another value.
     */
    public void onPull(Runnable listener) {
        this.pullListener = listener;
    }

    /**
     * Consumer pull: returns a future completing with the next {@link Result}.
     */
    public CompletableFuture<Result<T>> next() {
        // Drain pending values first, even if aborted — they were already
        // produced and should still be consumed before the abort surfaces.
        Object head = pending.poll();
        if (head != null) {
            firePull();
            return CompletableFuture.completedFuture(toResult(head));
        }
        if (doneSignaled || aborted.isDone() || closed) {
            return CompletableFuture.completedFuture(new Result<>(true, null));
        }
        pendingNext = new CompletableFuture<>();
        firePull();
        return pendingNext;
    }

    private void firePull() {
        Runnable listener = pullListener;
        if (listener != null) listener.run();
    }

    @SuppressWarnings("unchecked")
    private Result<T> toResult(Object head) {
        if (head == END) return new Result<>(true, null);
        if (head instanceof Throwable err) {
            // already-completed aborted path: treat as done
            return new Result<>(true, null);
        }
        return new Result<>(false, (T) head);
    }

    private void drainIfWaiting() {
        if (pendingNext == null) return;
        Object head = pending.poll();
        if (head == null) return;
        CompletableFuture<Result<T>> w = pendingNext;
        pendingNext = null;
        if (aborted.isDone() && head == END) {
            w.complete(new Result<>(true, null));
        } else {
            w.complete(toResult(head));
        }
    }

    /**
     * TS {@code IteratorResult<T>} — {@code done} + {@code value}.
     */
    public record Result<T>(boolean done, T value) {
    }
}
