/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

/**
 * Process-wide holder of the {@link SessionKvCacheTaskGuard} singleton.
 *
 * <p>Mirrors Python's {@code get_session_kv_cache_task_guard} module state.</p>
 *
 * @since 0.2.5
 */
public final class KvCacheTaskGuards {
    private static final SessionKvCacheTaskGuard GUARD = new SessionKvCacheTaskGuard();

    private KvCacheTaskGuards() {
    }

    /**
     * Return the process-wide guard.
     *
     * @return guard singleton
     */
    public static SessionKvCacheTaskGuard get() {
        return GUARD;
    }
}
