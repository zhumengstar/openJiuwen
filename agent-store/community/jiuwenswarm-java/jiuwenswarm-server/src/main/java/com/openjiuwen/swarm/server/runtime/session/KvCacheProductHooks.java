/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

/**
 * Product-session hooks for Ascend KV cache affinity.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/session/kv_cache_product_hooks.py}
 * (240 lines). This commit lands only the pure
 * {@link SessionSwitchContext} data class; the async hooks
 * ({@code cancel_pending_tasks}, {@code evict_plan_session},
 * {@code dispatch_session_switch_signals}) depend on
 * {@code jiuwenswarm.server.runtime.session.session_metadata} and
 * {@code .session_history} which are still
 * {@code blocked-by-implementation}.
 *
 * @since 0.2.5
 */
public final class KvCacheProductHooks {

    private KvCacheProductHooks() {
    }

    /**
     * Facts needed by the product owner and its optional KVC hooks.
     * Mirrors Python's {@code SessionSwitchContext(frozen=True)} dataclass.
     */
    public record SessionSwitchContext(boolean targetIsTeam,
                                         boolean previousIsTeam,
                                         String resolvedMode,
                                         boolean affinityEnabled) {
    }
}
