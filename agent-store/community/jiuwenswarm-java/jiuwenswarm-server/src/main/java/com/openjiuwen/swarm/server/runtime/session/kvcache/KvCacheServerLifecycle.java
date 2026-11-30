/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Server lifecycle wiring for the KVC application owner.
 *
 * <p>Mirrors the two-phase Python shutdown contract
 * ({@code _suspend_kv_cache} vs {@code owner.close()}): stopping the server
 * suspends all remote KVC management (zero remote I/O, fast and quiet), while
 * final teardown additionally evicts every root under a bounded budget.
 * The active owner is held process-wide.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheServerLifecycle {
    private static final System.Logger LOG = System.getLogger(KvCacheServerLifecycle.class.getName());
    private static final AtomicReference<KvCacheApplicationOwner> OWNER = new AtomicReference<>();

    private KvCacheServerLifecycle() {
    }

    /**
     * Activate the owner from configuration at server start.
     *
     * <p>Fail-open: any activation problem leaves KVC disabled.</p>
     */
    public static void activateFromConfig() {
        try {
            KvCacheApplicationOwner owner = new KvCacheApplicationOwner();
            owner.activateFromConfig();
            OWNER.set(owner);
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING,
                    "KVC activation failed; keep KVC disabled: {0}", exception);
        }
    }

    /**
     * Suspend the owner while the server stops (no remote I/O).
     */
    public static void suspend() {
        KvCacheApplicationOwner owner = OWNER.get();
        if (owner != null) {
            try {
                owner.suspend();
            } catch (RuntimeException exception) {
                LOG.log(System.Logger.Level.WARNING, "KVC suspend failed: {0}", exception);
            }
        }
    }

    /**
     * Final application teardown including runtime root cleanup.
     *
     * @return completion of the teardown
     */
    public static java.util.concurrent.CompletableFuture<Void> close() {
        KvCacheApplicationOwner owner = OWNER.getAndSet(null);
        if (owner == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        try {
            return owner.close();
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING, "KVC close failed: {0}", exception);
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Return the active owner for lifecycle dispatchers.
     *
     * @return owner, or {@code null} when never activated
     */
    public static KvCacheApplicationOwner owner() {
        return OWNER.get();
    }
}
