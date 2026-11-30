package com.openjiuwen.swarm.server.e2a;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** A bounded per-request FIFO; different requests may use different sender threads. */
final class OrderedStreamSender {
    private static final int CAPACITY = 256;
    private final Executor executor;
    private final Queue<Runnable> pending = new ArrayDeque<>();
    private boolean running;

    OrderedStreamSender(Executor executor) {
        this.executor = executor == null ? Runnable::run : executor;
    }

    synchronized void execute(Runnable action) {
        if (pending.size() >= CAPACITY) {
            throw new RejectedExecutionException("WebSocket stream consumer is too slow");
        }
        pending.add(action);
        if (!running) {
            running = true;
            try {
                executor.execute(this::drain);
            } catch (RuntimeException failure) {
                running = false;
                pending.clear();
                throw failure;
            }
        }
    }

    private void drain() {
        while (true) {
            Runnable next;
            synchronized (this) {
                next = pending.poll();
                if (next == null) {
                    running = false;
                    return;
                }
            }
            try {
                next.run();
            } catch (RuntimeException failure) {
                synchronized (this) {
                    pending.clear();
                    running = false;
                }
                throw failure;
            }
        }
    }
}
