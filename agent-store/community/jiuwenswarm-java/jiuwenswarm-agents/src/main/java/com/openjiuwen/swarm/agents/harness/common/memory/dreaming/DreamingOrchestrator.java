/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory.dreaming;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Orchestrates periodic "dreaming" sweeps over session history.
 *
 * <p>Translates {@code openjiuwen.core.memory.dreaming.DreamingOrchestrator} from Python.
 * <p><b>NOTE (Risk 9):</b> agent-core-java does not yet expose this class. This is an
 * interface stub that records the contract ({@code start}, {@code stop},
 * {@code sweep_fn}, {@code interval_seconds}, {@code busy_checker}, {@code name})
 * so the dreaming module can compile and wire up. When agent-core-java ships the
 * real orchestrator, swap this stub for the upstream class.
 *
 * @since 0.2.5
 */
public interface DreamingOrchestrator {

    /**
     * Start the periodic sweep loop.
     *
     * @return a future completed when the orchestrator has started
     */
    CompletableFuture<Void> start();

    /**
     * Stop the periodic sweep loop. Idempotent.
     *
     * @return a future completed when the orchestrator has stopped
     */
    CompletableFuture<Void> stop();

    /**
     * Whether the orchestrator is currently running.
     *
     * @return true if running
     */
    boolean isRunning();

    /**
     * Functional builder used by {@link Dreaming#startDreaming}.
     */
    @FunctionalInterface
    interface Factory {
        DreamingOrchestrator create(
                Supplier<CompletableFuture<Void>> sweepFn,
                double intervalSeconds,
                Supplier<Boolean> busyChecker,
                String name);
    }
}
