/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import com.openjiuwen.core.kvcache.KVCacheConfig;
import com.openjiuwen.core.kvcache.KVCacheRuntime;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Application ownership for the process-local Agent-Core KVC runtime.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache/kv_cache_application_runtime.py}:
 * the runtime is created lazily when the affinity switch is on and shared by
 * the whole process. Shutdown runs {@code close()} under a bounded budget;
 * a KVC failure or timeout never becomes a server-stop failure.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheApplicationRuntime {
    private static final System.Logger LOG = System.getLogger(KvCacheApplicationRuntime.class.getName());

    private static final AtomicReference<KVCacheRuntime> RUNTIME = new AtomicReference<>();
    private static final Object CREATE_LOCK = new Object();
    private static volatile ExecutorService actionExecutor;
    private static volatile ScheduledExecutorService timeoutScheduler;

    private KvCacheApplicationRuntime() {
    }

    /**
     * Return the process-shared runtime, creating it lazily when enabled.
     *
     * <p>Mirrors Python's {@code get_kv_cache_runtime}: any failure keeps KVC
     * disabled and returns {@code null} (fail-open).</p>
     *
     * @return the shared runtime, or {@code null} when disabled or broken
     */
    public static KVCacheRuntime getKvCacheRuntime() {
        boolean enabled;
        try {
            enabled = KvCacheModelProvider.isKvCacheAffinityEnabled();
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING,
                    "KVC runtime configuration failed; keep KVC disabled: {0}", exception);
            return null;
        }
        if (!enabled) {
            return null;
        }
        KVCacheRuntime existing = RUNTIME.get();
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        synchronized (CREATE_LOCK) {
            existing = RUNTIME.get();
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            try {
                if (actionExecutor == null) {
                    actionExecutor = Executors.newFixedThreadPool(
                            4, runnable -> {
                                Thread thread = new Thread(runnable, "kvc-action");
                                thread.setDaemon(true);
                                return thread;
                            });
                }
                if (timeoutScheduler == null) {
                    timeoutScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(runnable, "kvc-timeout");
                        thread.setDaemon(true);
                        return thread;
                    });
                }
                KVCacheRuntime created = new KVCacheRuntime(
                        new KVCacheConfig(),
                        KvCacheModelProvider::createDefaultKvCacheModel,
                        actionExecutor, timeoutScheduler);
                RUNTIME.set(created);
                return created;
            } catch (RuntimeException exception) {
                LOG.log(System.Logger.Level.WARNING,
                        "KVC runtime initialization failed; keep KVC disabled: {0}", exception);
                return null;
            }
        }
    }

    /**
     * Close the shared runtime under the terminal cleanup budget.
     *
     * <p>Mirrors Python's {@code close_kv_cache_runtime}: cancellation or
     * failure of this child cleanup is a KVC result and never a request to
     * cancel server stop.</p>
     *
     * @return completion once the runtime is replaced/cleared
     */
    public static java.util.concurrent.CompletableFuture<Void> closeKvCacheRuntime() {
        KVCacheRuntime runtime = RUNTIME.getAndSet(null);
        if (runtime == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        java.util.concurrent.CompletableFuture<Void> shutdown =
                runtime.close().handle((ignored, throwable) -> {
                    if (throwable != null) {
                        LOG.log(System.Logger.Level.WARNING,
                                "KVC runtime shutdown failed; continue server shutdown: {0}", throwable);
                    }
                    return null;
                });
        return orTimeout(shutdown, (long) (KVCacheConfig.KVC_TERMINAL_CLEANUP_TIMEOUT_SECONDS * 1000));
    }

    private static java.util.concurrent.CompletableFuture<Void> orTimeout(
            java.util.concurrent.CompletableFuture<Void> future, long timeoutMillis) {
        return future.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .handle((ignored, throwable) -> {
                    if (throwable instanceof java.util.concurrent.TimeoutException) {
                        LOG.log(System.Logger.Level.WARNING,
                                "KVC runtime shutdown timed out; continue server shutdown");
                        return null;
                    }
                    return null;
                });
    }

    /**
     * Test hook: run one transform against the current runtime reference.
     *
     * @param transform mapping function
     * @param <T> result type
     * @return the transformed value
     */
    static <T> T withRuntimeReference(Function<KVCacheRuntime, T> transform) {
        return transform.apply(RUNTIME.get());
    }
}
