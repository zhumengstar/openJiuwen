/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory.dreaming;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Public API of the Dreaming Memory Integration module.
 *
 * <p>Translates {@code dreaming/__init__.py}. Holds a registry of
 * {@link DreamingOrchestrator}s keyed by mode ("code" / "agent") and exposes
 * {@link #startDreaming}/{@link #stopDreaming} as the lifecycle entry points.
 *
 * <p>Example (Java):
 * <pre>{@code
 * Dreaming.startDreaming("/path/to/sessions", "/path/to/memory", "agent",
 *         () -> sm.hasActiveTasks()).join();
 * Dreaming.stopDreaming("agent").join();
 * }</pre>
 *
 * @since 0.2.5
 */
public final class Dreaming {

    private static final Logger LOG = LoggerFactory.getLogger(Dreaming.class);

    private static final Map<String, DreamingOrchestrator> ORCHESTRATORS = new ConcurrentHashMap<>();

    private Dreaming() {
    }

    /** Return the running orchestrator for {@code mode}, or null. */
    public static DreamingOrchestrator getDreamingOrchestrator(String mode) {
        if (mode == null || mode.isEmpty()) {
            mode = "agent";
        }
        return ORCHESTRATORS.get(mode);
    }

    /**
     * Start the dreaming service for a mode. Idempotent: a repeat call for the
     * same mode returns the existing instance.
     *
     * @param sessionsDir session history root
     * @param outputDir   dreaming output (memory) directory
     * @param mode        "code" or "agent"
     * @param busyChecker returns true when the system is busy (sweeps are skipped)
     * @return the started orchestrator, or null if dreaming is disabled for this mode
     */
    public static CompletableFuture<DreamingOrchestrator> startDreaming(
            String sessionsDir, String outputDir, String mode, Supplier<Boolean> busyChecker) {
        String effectiveMode = (mode == null || mode.isEmpty()) ? "agent" : mode;
        if (ORCHESTRATORS.containsKey(effectiveMode)) {
            return CompletableFuture.completedFuture(ORCHESTRATORS.get(effectiveMode));
        }

        DreamingConfig cfg = DreamingConfig.load(effectiveMode);
        if (!cfg.isEnabled()) {
            LOG.info("[dreaming] {} mode enabled=false, not started", effectiveMode);
            return CompletableFuture.completedFuture(null);
        }

        final Sweeper sweeper = new Sweeper(sessionsDir, outputDir, effectiveMode);
        sweeper.init();

        final DreamingOrchestrator orch = DreamingOrchestratorHolder.FACTORY.create(
                () -> {
                    sweeper.runSweep();
                    return CompletableFuture.completedFuture(null);
                },
                cfg.getIntervalSeconds(),
                busyChecker,
                "dreaming-" + effectiveMode);

        return orch.start().thenApply(v -> {
            ORCHESTRATORS.put(effectiveMode, orch);
            return orch;
        });
    }

    /** Convenience overload without a busy checker. */
    public static CompletableFuture<DreamingOrchestrator> startDreaming(
            String sessionsDir, String outputDir, String mode) {
        return startDreaming(sessionsDir, outputDir, mode, () -> false);
    }

    /**
     * Stop the dreaming service. Idempotent.
     *
     * @param mode mode to stop, or null to stop all
     */
    public static CompletableFuture<Void> stopDreaming(String mode) {
        if (mode != null) {
            DreamingOrchestrator orch = ORCHESTRATORS.remove(mode);
            if (orch != null) {
                return orch.stop().exceptionally(exc -> {
                    LOG.warn("[dreaming] stop({}) exception: {}", mode, exc.toString());
                    return null;
                });
            }
            return CompletableFuture.completedFuture(null);
        }
        // Stop all
        java.util.List<CompletableFuture<Void>> futures = new java.util.ArrayList<>();
        for (String m : new java.util.ArrayList<>(ORCHESTRATORS.keySet())) {
            DreamingOrchestrator orch = ORCHESTRATORS.remove(m);
            if (orch != null) {
                futures.add(orch.stop().exceptionally(exc -> {
                    LOG.warn("[dreaming] stop({}) exception: {}", m, exc.toString());
                    return null;
                }));
            }
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    public static CompletableFuture<Void> stopDreaming() {
        return stopDreaming(null);
    }

    /**
     * Holder for the {@link DreamingOrchestrator.Factory} — resolves the real
     * orchestrator from agent-core-java when available, otherwise uses a
     * virtual-thread-based default.
     *
     * <p>NOTE (Risk 9): agent-core-java does not yet ship
     * {@code DreamingOrchestrator}. The default below runs a
     * {@link java.util.concurrent.ScheduledExecutorService} so the dreaming
     * pipeline is functional end-to-end. When agent-core-java ships the real
     * class, replace {@link #FACTORY} with a factory that delegates to it.
     */
    private static final class DreamingOrchestratorHolder {
        static final DreamingOrchestrator.Factory FACTORY = DefaultDreamingOrchestrator::new;
    }
}
