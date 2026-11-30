/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import java.util.concurrent.CompletionStage;

/**
 * Resource owned by an {@link AgentWarmPool} entry.
 *
 * @since 0.2.5
 */
public interface AgentRuntime {
    /** Start the runtime and complete only when initialization has finished. */
    CompletionStage<Void> start();

    /** Probe whether the runtime is safe to publish to a lease holder. */
    boolean isReady();

    /** Cancel work owned by one session/task without affecting other leases. */
    CompletionStage<Void> cancel(String sessionId, String ownerId);

    /** Release all resources. Implementations must tolerate repeated calls. */
    CompletionStage<Void> close();
}
