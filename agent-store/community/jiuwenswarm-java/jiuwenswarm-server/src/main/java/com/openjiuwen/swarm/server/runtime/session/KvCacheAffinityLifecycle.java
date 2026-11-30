/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;

/**
 * Session lifecycle hooks for Ascend KV cache affinity.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache_affinity_lifecycle.py}
 * (418 lines). This commit lands only the dependency-free top
 * (constants + result record + factory); the lifecycle functions
 * ({@code run_session_kv_cache_lifecycle}, {@code dispatch_*},
 * {@code cancel_pending_*}, {@code prefetch_session_kv_cache},
 * {@code offload_session_kv_cache}, {@code evict_session_kv_cache})
 * are left for follow-up commits because they touch
 * {@code openjiuwen.core.foundation.kv_cache} which is not yet
 * wired in the Java port.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>{@link KVCacheLifecycleResult} record: migrated.</li>
 *   <li>{@link #result(String)} factory: migrated.</li>
 *   <li>All other functions: {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class KvCacheAffinityLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(KvCacheAffinityLifecycle.class);

    /**
     * Wire-level KV action literal. Mirrors Python's
     * {@code Literal["evict", "offload", "prefetch"]}.
     */
    public static final Set<String> KV_ACTIONS = Set.of("evict", "offload", "prefetch");

    /** Provider name that triggers Ascend affinity handling. */
    public static final String ASCEND_AFFINITY_PROVIDER = "AscendAffinity";

    private KvCacheAffinityLifecycle() {
    }

    /**
     * Build a {@link KVCacheLifecycleResult} with the given status.
     * Mirrors Python's module-level {@code _result} factory.
     */
    public static KVCacheLifecycleResult result(String status) {
        return new KVCacheLifecycleResult(status);
    }

    /**
     * Result of a KV cache lifecycle operation. Mirrors Python's
     * {@code @dataclass(frozen=True) KVCacheLifecycleResult}.
     */
    public record KVCacheLifecycleResult(String status) {

        public boolean isOk() {
            return "ok".equals(status);
        }

        public boolean isFailed() {
            return "failed".equals(status);
        }

        public boolean isScheduled() {
            return "scheduled".equals(status);
        }
    }
}
