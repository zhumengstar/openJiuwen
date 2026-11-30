/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Server-side Team KVC affinity gate seam.
 *
 * <p>{@code jiuwenswarm-agents} must not depend on {@code jiuwenswarm-server},
 * so the server composition root installs the enabled-supplier here and
 * {@link TeamKvCacheHooks} reads it. Mirrors Python's server-side
 * {@code is_kv_cache_affinity_enabled()} gate.</p>
 *
 * @since 0.2.5
 */
public final class TeamKvCacheGate {
    private static volatile BooleanSupplier enabledSupplier;
    private static final AtomicBoolean DEFAULT_DISABLED = new AtomicBoolean(false);

    private TeamKvCacheGate() {
    }

    /**
     * Install the server-side gate (composition-root wiring).
     *
     * @param supplier enabled supplier, {@code null} resets to disabled
     */
    public static void setEnabledSupplier(BooleanSupplier supplier) {
        enabledSupplier = supplier;
    }

    /**
     * Whether Team KVC signals may currently be dispatched.
     *
     * @return true when the server gate is installed and enabled
     */
    public static boolean isEnabled() {
        BooleanSupplier supplier = enabledSupplier;
        if (supplier == null) {
            return DEFAULT_DISABLED.get();
        }
        try {
            return supplier.getAsBoolean();
        } catch (RuntimeException exception) {
            return false;
        }
    }
}
