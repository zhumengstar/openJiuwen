/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/**
 * Process-wide hub for trajectory commit notifications.
 *
 * <p>Decouples the lazily-created {@link TrajectoryRuntime} from server
 * startup wiring: the server registers its WS-hint emitter once at boot, and
 * every runtime created later dispatches commits through the hub.</p>
 *
 * @since 0.2.5
 */
public final class TrajectoryCommitHub {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectoryCommitHub.class);

    private static volatile Consumer<TrajectoryCommit> listener;

    private TrajectoryCommitHub() {
    }

    /**
     * Register the process-wide commit listener.
     *
     * @param registered commit callback, may be null to detach
     */
    public static void setListener(Consumer<TrajectoryCommit> registered) {
        listener = registered;
    }

    /**
     * Dispatch one commit to the registered listener.
     *
     * @param commit the commit notification
     */
    public static void dispatch(TrajectoryCommit commit) {
        Consumer<TrajectoryCommit> registered = listener;
        if (registered == null) {
            return;
        }
        try {
            registered.accept(commit);
        } catch (RuntimeException ex) {
            LOG.warn("Trajectory commit dispatch failed: {}", ex.getMessage());
        }
    }
}
