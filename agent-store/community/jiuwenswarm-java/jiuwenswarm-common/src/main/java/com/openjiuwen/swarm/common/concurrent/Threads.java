/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.concurrent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/** Named daemon thread helpers shared by runtime modules, implemented with Java 17-era APIs. */
public final class Threads {
    private Threads() { }

    public static ThreadFactory daemonFactory(String prefix) {
        String normalized = prefix == null || prefix.isBlank() ? "jiuwenswarm-" : prefix;
        AtomicLong sequence = new AtomicLong();
        return task -> {
            Thread thread = new Thread(task, normalized + sequence.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    public static ExecutorService newCachedDaemonExecutor(String prefix) {
        return Executors.newCachedThreadPool(daemonFactory(prefix));
    }

    /**
     * Bounded daemon-thread pool. Used by components that need a fixed number of
     * background workers (e.g. WS outbound send fan-out) without unbounded growth.
     *
     * @param prefix thread-name prefix; the worker index is appended for traceability
     * @param size   pool size; must be positive
     * @return a new fixed-size daemon {@link ExecutorService}
     */
    public static ExecutorService newFixedDaemonExecutor(String prefix, int size) {
        if (size <= 0) {
            throw new IllegalArgumentException("size must be positive, got " + size);
        }
        return Executors.newFixedThreadPool(size, daemonFactory(prefix));
    }

    public static Thread startDaemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
