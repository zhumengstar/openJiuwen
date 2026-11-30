/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/**
 * Process-wide trajectory runtime of the swarm: settings sync, sink router
 * lifecycle and turn allocation.
 *
 * <p>Mirrors the Python {@code jiuwenswarm.observability.runtime}: one router
 * instance attaches to the Agent Core span processor; repeated syncs are
 * idempotent, and a disabled configuration shuts the runtime down. The server
 * registers the commit listener before serving requests so every persisted
 * batch produces a {@code trace.updated} hint.</p>
 *
 * @since 0.2.5
 */
public final class TrajectoryRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectoryRuntime.class);

    private static volatile TrajectoryRuntime instance;

    private final TrajectorySettings settings;
    private final TrajectorySessionSinkRouter router;
    private final TrajectoryReader reader;

    private TrajectoryRuntime(TrajectorySettings settings, TrajectorySessionSinkRouter router,
                              TrajectoryReader reader) {
        this.settings = settings;
        this.router = router;
        this.reader = reader;
    }

    /**
     * Synchronize the runtime with the given settings.
     *
     * <p>When enabled, this starts (or keeps) the sink router and attaches it
     * to the Agent Core span processor. When disabled, any active runtime is
     * shut down. Callers must have initialized
     * {@code TrajectoryObservability} before enabling this runtime.</p>
     *
     * @param settings trajectory settings parsed from config
     * @return the active runtime, or null when disabled
     */
    public static synchronized TrajectoryRuntime sync(TrajectorySettings settings) {
        TrajectoryRuntime current = instance;
        if (settings == null || !settings.enabled()) {
            if (current != null) {
                current.router.close();
                instance = null;
                LOG.info("Trajectory runtime disabled; sink router closed");
            }
            return null;
        }
        if (current != null && current.settings.equals(settings)) {
            return current;
        }
        if (current != null) {
            current.router.close();
        }
        TrajectorySessionSinkRouter router = new TrajectorySessionSinkRouter(
                settings, TrajectoryPaths.databaseRoot(settings.dbPath()), null);
        router.setCommitListener(TrajectoryCommitHub::dispatch);
        router.attachToCoreProcessor();
        TrajectoryRuntime created = new TrajectoryRuntime(settings, router,
                new TrajectoryReader(TrajectoryPaths.databaseRoot(settings.dbPath())));
        instance = created;
        LOG.info("Trajectory runtime started (dbRoot={})",
                TrajectoryPaths.databaseRoot(settings.dbPath()));
        return created;
    }

    /**
     * The active runtime.
     *
     * @return the runtime, or null when the trajectory pipeline is disabled
     */
    public static TrajectoryRuntime active() {
        return instance;
    }

    /**
     * Whether the trajectory pipeline is enabled in this process.
     *
     * @return true when an enabled runtime is active
     */
    public static boolean isEnabled() {
        TrajectoryRuntime current = instance;
        return current != null;
    }

    /**
     * Register the commit listener fired after every persisted batch.
     *
     * @param listener commit callback, may be null to detach
     */
    public void setCommitListener(Consumer<TrajectoryCommit> listener) {
        router.setCommitListener(listener);
    }

    /**
     * Settings the runtime was started with.
     *
     * @return trajectory settings
     */
    public TrajectorySettings settings() {
        return settings;
    }

    /**
     * The read-side API over the shared databases.
     *
     * @return trajectory reader
     */
    public TrajectoryReader reader() {
        return reader;
    }

    /**
     * Allocate the next turn identity for a session.
     *
     * @param sessionId session id
     * @return turn allocation
     */
    public TrajectoryStore.TurnAllocation nextTurn(String sessionId) {
        return router.storeOf(sessionId).nextTurn();
    }

    /**
     * Clear stored trajectory data of a deleted session.
     *
     * @param sessionId session id
     */
    public void clearSession(String sessionId) {
        router.clearSession(sessionId);
    }

    /**
     * Shut down the runtime and release every sink and store.
     */
    public static synchronized void shutdown() {
        TrajectoryRuntime current = instance;
        instance = null;
        if (current != null) {
            current.router.close();
        }
    }
}
