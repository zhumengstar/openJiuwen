/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.heartbeat;

import java.util.concurrent.CompletableFuture;

/**
 * Heartbeat service contract.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.heartbeat.heartbeat.IHeartbeat(ABC)}.
 *
 * @since 0.2.0
 */
public interface IHeartbeat {

    /**
     * Start the heartbeat loop.
     *
     * @return a future that completes when the loop is started
     * @since 0.2.0
     */
    CompletableFuture<Void> start();

    /**
     * Stop the heartbeat loop.
     *
     * @return a future that completes when the loop is stopped
     * @since 0.2.0
     */
    CompletableFuture<Void> stop();

    /**
     * @return whether the heartbeat loop is currently running
     * @since 0.2.0
     */
    boolean isRunning();
}
