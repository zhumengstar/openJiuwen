/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

/** Callback contract for lossless adapter streaming. */
public interface AgentAdapterStreamObserver {
    /** Receive one ordered non-terminal or terminal chunk. */
    void onNext(AgentResponseChunk chunk);

    /** Receive one terminal failure when execution cannot be represented as a normal chunk. */
    void onError(AgentAdapterException error);

    /** Receive completion after the unique terminal chunk. */
    void onComplete();

    /** Return whether the downstream consumer has cancelled or disconnected. */
    default boolean isCancelled() {
        return false;
    }
}
